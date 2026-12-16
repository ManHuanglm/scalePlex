//! 佰伦斯 / 佰仕特 BLS 条码秤驱动（TLB150A 等，真机标定 2026-12-01 @192.168.0.75）。
//!
//! 移植自 Kotlin `BailunsiDriver` / `BlsProtocol`：
//! - **在线探测**：UDP 5002 发 275B 开场帧，等 19B ACK（只读，毫秒级）；
//! - **PLU 下发**：官方 `MUABLS.exe` SDK 桥接（临时工作目录：`BLSConfig.ini` +
//!   `BLSPLUFile/PLUData.txt` + `hk.txt`），轮询 ini `[RESULT]`；
//! - SDK 运行时独占本机 UDP 5002，同一时刻只允许一个下发会话（互斥锁）；
//! - 官方 SDK 只提供下发，回收/校时/流水明确返回不支持（supports_upload=false）。

use async_trait::async_trait;
use scaleplex_core::{BatchResult, PluItem, ScaleBrand, ScaleDevice, ScaleStatus, TradeRecord};
use std::path::Path;
use std::sync::OnceLock;
use std::time::{Duration, Instant};
use tokio::net::UdpSocket;
use tokio::sync::Mutex;

use crate::tools;
use crate::{DriverError, ScaleDriver};

pub const DEFAULT_PORT: u16 = 5002;
pub const HANDSHAKE_SIZE: usize = 275;
pub const ACK_SIZE: usize = 19;
const PENDING_MESSAGE: &str = "PENDING";
const SDK_EXE: &str = "MUABLS.exe";
const SDK_TIMEOUT_MS: u64 = 90_000;
const POLL_MS: u64 = 250;

/// 全局互斥：SDK 独占本机 UDP 5002。
fn sdk_lock() -> &'static Mutex<()> {
    static LOCK: OnceLock<Mutex<()>> = OnceLock::new();
    LOCK.get_or_init(|| Mutex::new(()))
}

/// 会话开场帧（真机抓包原样，273..274 为固定 CRC16 `71 18`）。
pub fn handshake_frame() -> Vec<u8> {
    let mut f = vec![0u8; HANDSHAKE_SIZE];
    f[0] = 0x03;
    f[6] = 0x0A;
    f[7] = 0x90;
    f[8] = 0xA1;
    f[13] = 0x01;
    f[14] = 0x02;
    f[15] = 0x3E;
    f[16] = 0x04;
    f[18] = 0x10;
    f[19] = 0x01;
    f[273] = 0x71;
    f[274] = 0x18;
    f
}

/// 校验秤端 19B 应答：`03 … 0A 90 A1 …`，[13]/[14] 为 0。
pub fn is_ack(bytes: &[u8]) -> bool {
    bytes.len() >= 16
        && bytes[0] == 0x03
        && bytes[6] == 0x0A
        && bytes[7] == 0x90
        && bytes[8] == 0xA1
        && bytes[13] == 0x00
        && bytes[14] == 0x00
}

/// 只读在线探测（随机本地端口，不占用 5002）。
pub async fn probe(ip: &str, port: u16, timeout_ms: u64) -> bool {
    let frame = handshake_frame();
    let Ok(sock) = UdpSocket::bind("0.0.0.0:0").await else {
        return false;
    };
    if sock.connect((ip, port)).await.is_err() {
        return false;
    }
    let mut buf = vec![0u8; 256];
    for _ in 0..2 {
        if sock.send(&frame).await.is_err() {
            continue;
        }
        match tokio::time::timeout(Duration::from_millis(timeout_ms), sock.recv(&mut buf)).await {
            Ok(Ok(n)) if is_ack(&buf[..n]) => return true,
            _ => continue,
        }
    }
    false
}

/// SDK 配置文件（结果 Message 先用哨兵值）。
pub fn config_ini(ip: &str, pending: &str) -> Vec<u8> {
    let text = format!(
        "[SETTING]\r\nIPAddress={ip}\r\n[RESULT]\r\nResult =1\r\nMessage={pending}\r\n"
    );
    encoding_rs::GBK.encode(&text).0.into_owned()
}

/// 解析 SDK 写回的 `[RESULT]`：返回 (是否完成, 是否成功, 消息)。
pub fn parse_result(ini: &[u8]) -> (bool, bool, String) {
    let text = encoding_rs::GBK.decode(ini).0;
    let field = |key: &str| -> Option<String> {
        text.lines().find_map(|line| {
            let (k, v) = line.split_once('=')?;
            if k.trim().eq_ignore_ascii_case(key) {
                Some(v.trim().to_string())
            } else {
                None
            }
        })
    };
    let message = field("Message").unwrap_or_default();
    if message == PENDING_MESSAGE || message.is_empty() {
        return (false, false, message);
    }
    let result: i32 = field("Result").and_then(|v| v.parse().ok()).unwrap_or(1);
    (true, result == 0, message)
}

fn fmt_price(price_minor: i64) -> String {
    let yuan = price_minor as f64 / 100.0;
    if yuan.fract() == 0.0 {
        format!("{yuan:.0}")
    } else {
        let s = format!("{yuan:.2}");
        s.trim_end_matches('0').trim_end_matches('.').to_string()
    }
}

fn fmt_tare(tare_grams: i32) -> String {
    let kg = tare_grams as f64 / 1000.0;
    if kg.fract() == 0.0 {
        format!("{kg:.0}")
    } else {
        format!("{kg}")
    }
}

/// 生成官方 SDK 的 `PLUData.txt`（ANSI/GBK、CRLF、10 列 TAB 分隔）。
///
/// 列：`PLU号 货号 部门号 品名 单价(元/kg) 条码编号 保质天数 标签号 称重方式 皮重(kg)`。
pub fn encode_plu_file(list: &[PluItem]) -> Vec<u8> {
    let mut sb = String::new();
    for plu in list {
        let code_digits: String = plu.ean_code.chars().filter(|c| c.is_ascii_digit()).collect();
        let code = if code_digits.is_empty() {
            plu.plu_no.to_string()
        } else {
            code_digits.chars().take(16).collect()
        };
        let dept = if (0..=99).contains(&plu.main_group) {
            plu.main_group
        } else {
            2
        };
        let price = fmt_price(plu.unit_price);
        let barcode_type = if (1..=50).contains(&plu.barcode_format) {
            plu.barcode_format
        } else {
            22
        };
        let shelf_days = plu.effective_shelf_life_days().clamp(0, 999);
        let label_no = 1;
        let mode = if plu.weight_flag == 1 { 1 } else { 0 };
        let tare_kg = fmt_tare(plu.tare);
        let name: String = plu
            .display_name()
            .chars()
            .map(|c| if c == '\t' || c == '\r' || c == '\n' { ' ' } else { c })
            .collect();
        sb.push_str(&format!(
            "{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\t{}\r\n",
            plu.plu_no, code, dept, name, price, barcode_type, shelf_days, label_no, mode, tare_kg
        ));
    }
    encoding_rs::GBK.encode(&sb).0.into_owned()
}

pub struct BailunsiDriver;

impl BailunsiDriver {
    async fn run_sdk(&self, device: &ScaleDevice, sdk_dir: &Path, list: &[PluItem]) -> Result<(), DriverError> {
        let work = std::env::temp_dir().join(format!(
            "scaleplex-bls-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or(0)
        ));
        let _ = std::fs::remove_dir_all(&work);
        std::fs::create_dir_all(&work).map_err(|e| DriverError::Io(e.to_string()))?;
        let cleanup = |work: &Path| {
            let _ = std::fs::remove_dir_all(work);
        };

        let exe = work.join(SDK_EXE);
        std::fs::copy(sdk_dir.join(SDK_EXE), &exe).map_err(|e| {
            cleanup(&work);
            DriverError::Io(format!("复制 MUABLS.exe 失败：{e}"))
        })?;
        let plu_dir = work.join("BLSPLUFile");
        std::fs::create_dir_all(&plu_dir).ok();
        std::fs::write(plu_dir.join("PLUData.txt"), encode_plu_file(list))
            .map_err(|e| DriverError::Io(e.to_string()))?;
        std::fs::write(plu_dir.join("hk.txt"), b"")
            .map_err(|e| DriverError::Io(e.to_string()))?;
        let ini_path = work.join("BLSConfig.ini");
        std::fs::write(&ini_path, config_ini(&device.ip, PENDING_MESSAGE))
            .map_err(|e| DriverError::Io(e.to_string()))?;

        let mut child = std::process::Command::new(&exe)
            .current_dir(&work)
            .stdout(std::process::Stdio::piped())
            .stderr(std::process::Stdio::null())
            .spawn()
            .map_err(|e| DriverError::Io(format!("启动 MUABLS.exe 失败：{e}")))?;

        let deadline = Instant::now() + Duration::from_millis(SDK_TIMEOUT_MS);
        let mut finished = false;
        let mut success = false;
        let mut message = String::new();
        while Instant::now() < deadline {
            let bytes = std::fs::read(&ini_path).unwrap_or_default();
            let (done, ok, msg) = parse_result(&bytes);
            if done {
                finished = true;
                success = ok;
                message = msg;
                break;
            }
            match child.try_wait() {
                Ok(Some(_)) => {
                    tokio::time::sleep(Duration::from_millis(150)).await;
                    let bytes = std::fs::read(&ini_path).unwrap_or_default();
                    let (done, ok, msg) = parse_result(&bytes);
                    finished = done;
                    success = ok;
                    message = msg;
                    break;
                }
                Ok(None) => tokio::time::sleep(Duration::from_millis(POLL_MS)).await,
                Err(_) => break,
            }
        }
        if child.try_wait().ok().flatten().is_none() {
            let _ = child.kill();
        }
        cleanup(&work);
        if !finished {
            return Err(DriverError::Timeout(format!(
                "佰伦斯 SDK 下发超时或无结果（{SDK_TIMEOUT_MS}ms）"
            )));
        }
        if !success {
            return Err(DriverError::Protocol(format!("佰伦斯下发失败: {message}")));
        }
        Ok(())
    }
}

#[async_trait]
impl ScaleDriver for BailunsiDriver {
    fn brand(&self) -> ScaleBrand {
        ScaleBrand::Bailunsi
    }

    fn supports_upload(&self) -> bool {
        false
    }

    async fn status(&self, device: &ScaleDevice) -> Result<ScaleStatus, DriverError> {
        let port = device.effective_port();
        let online = probe(&device.ip, port, 1500).await;
        Ok(ScaleStatus {
            online,
            model: if device.model.is_empty() {
                "TLB150A".into()
            } else {
                device.model.clone()
            },
            channel: if online { format!("UDP:{port}") } else { String::new() },
            channel_detail: if online {
                "BLS 握手帧 19B ACK（真机标定）".into()
            } else {
                format!("UDP {port} 无应答（秤离线或未开启 BLS 服务）")
            },
            version: String::new(),
        })
    }

    async fn download_batch(
        &self,
        device: &ScaleDevice,
        plus: &[PluItem],
    ) -> Result<BatchResult, DriverError> {
        if plus.is_empty() {
            return Ok(BatchResult::default());
        }
        let sdk = tools::tools_dir("bailunsi").filter(|d| d.join(SDK_EXE).is_file())
            .ok_or_else(|| {
                DriverError::Unsupported(
                    "佰伦斯工具目录未找到（需 MUABLS.exe）".into(),
                )
            })?;
        let _guard = sdk_lock().lock().await;
        self.run_sdk(device, &sdk, plus).await?;
        Ok(BatchResult {
            total: plus.len(),
            success: plus.len(),
            failed: 0,
            errors: Vec::new(),
        })
    }

    async fn upload_plu(&self, _device: &ScaleDevice) -> Result<Vec<PluItem>, DriverError> {
        Err(DriverError::Unsupported(
            "佰伦斯官方 SDK 不支持 PLU 回收（仅下发）".into(),
        ))
    }

    async fn read_trade_log(&self, _device: &ScaleDevice) -> Result<Vec<TradeRecord>, DriverError> {
        Err(DriverError::Unsupported(
            "佰伦斯官方 SDK 不支持流水回收".into(),
        ))
    }

    async fn sync_time(&self, _device: &ScaleDevice) -> Result<(), DriverError> {
        Err(DriverError::Unsupported(
            "佰伦斯官方 SDK 不支持远程校时（请在秤端设置）".into(),
        ))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn handshake_layout() {
        let f = handshake_frame();
        assert_eq!(HANDSHAKE_SIZE, f.len());
        assert_eq!(0x03, f[0]);
        assert_eq!(0x0A, f[6]);
        assert_eq!(0x90, f[7]);
        assert_eq!(0xA1, f[8]);
        assert_eq!(0x3E, f[15]);
        assert_eq!(0x71, f[273]);
        assert_eq!(0x18, f[274]);
    }

    #[test]
    fn ack_check() {
        let mut ack = vec![0u8; ACK_SIZE];
        ack[0] = 0x03;
        ack[6] = 0x0A;
        ack[7] = 0x90;
        ack[8] = 0xA1;
        assert!(is_ack(&ack));
        ack[13] = 1;
        assert!(!is_ack(&ack));
    }

    #[test]
    fn plu_file_columns() {
        let items = vec![PluItem {
            plu_no: 3,
            name: "苹果".into(),
            ean_code: "690123".into(),
            main_group: 5,
            unit_price: 2080,
            weight_flag: 0,
            barcode_format: 0,
            used_by_date: 7,
            tare: 500,
            ..Default::default()
        }];
        let bytes = encode_plu_file(&items);
        let text = encoding_rs::GBK.decode(&bytes).0.into_owned();
        assert_eq!(
            "3\t690123\t5\t苹果\t20.8\t22\t7\t1\t0\t0.5\r\n",
            text
        );
    }

    #[test]
    fn result_parse() {
        let (d, ok, _) = parse_result(&config_ini("1.2.3.4", PENDING_MESSAGE));
        assert!(!d && !ok);
        let done = "[SETTING]\r\nIPAddress=1.2.3.4\r\n[RESULT]\r\nResult =0\r\nMessage=OK\r\n";
        let (d, ok, msg) = parse_result(done.as_bytes());
        assert!(d && ok);
        assert_eq!("OK", msg);
    }
}
