//! 容大 Rongta RLS1000 条码秤驱动（真机校准 2026-11-26 @192.168.0.96）。
//!
//! 移植自 Kotlin `RongtaUdpDriver`：
//! - **PLU 下载**：UDP 5001 单向，帧固定 257B `[类型:1][编号:2 LE][数据:254]`，每帧重发 8 次：
//!   开场 `0E 01 00 34 12 00` + BCD 时间戳 → 配置 `0E 04 00 04 04 04 04` → `0B` 数据帧（每帧 4 条 PLU）
//!   → `01` 名称帧（每 PLU 一帧）→ 结束 `0E 02 00 34 12 00`。
//! - **在线探测**：发 PLU 槽位请求帧 `0E 03 00 {slot LE} 80`，等 `0E 03` 回包（两次无应答判离线）。
//! - **校时**：只发开场帧 ×8（含 BCD 时间），秤回 0x02 ACK；**绝不补发结束帧 0E 02**
//!   （空会话提交会清空秤端 PLU 表）。
//! - **回收 PLU**：官方 `rtslabelscale.dll` 桥接 `RongtaPluBridge.exe`（工具目录），输出 NDJSON。
//! - 删除 / 流水 / 标签：未标定，明确返回不支持。

use async_trait::async_trait;
use scaleplex_core::{BatchResult, PluItem, ScaleBrand, ScaleDevice, ScaleStatus, TradeRecord};
use std::time::Duration;
use tokio::net::UdpSocket;

use crate::tools;
use crate::{DriverError, ScaleDriver};

const FRAME_SIZE: usize = 257;
const SLOT_SIZE: usize = 64;
const NAME_SIZE: usize = 36;
const PLUS_PER_FRAME: usize = 4;
const FRAME_GAP_MS: u64 = 5;
const ACK_TIMEOUT_MS: u64 = 300;
const ACK_BYTE: u8 = 0x02;
const PROBE_SLOT: i32 = 1;
const PROBE_ATTEMPTS: usize = 2;
const PROBE_ACK_TIMEOUT_MS: u64 = 1500;
const UPLOAD_TIMEOUT_MS: u64 = 180_000;
const BRIDGE_EXE: &str = "RongtaPluBridge.exe";

// ---------------------------------------------------------------------------
// 帧编码
// ---------------------------------------------------------------------------

fn bcd_byte(v: i32) -> u8 {
    let v = v.rem_euclid(100);
    (((v / 10) << 4) | (v % 10)) as u8
}

fn dept_code(main_group: i32) -> i32 {
    if (1..=99).contains(&main_group) {
        main_group
    } else {
        1
    }
}

fn barcode_byte(ean: &str) -> u8 {
    let digits: String = ean.chars().filter(|c| c.is_ascii_digit()).take(9).collect();
    digits.parse::<u32>().map(|v| (v & 0xFF) as u8).unwrap_or(0)
}

fn write_gbk_name(f: &mut [u8], off: usize, name: &str) {
    let bytes = encoding_rs::GBK.encode(name).0;
    let n = bytes.len().min(NAME_SIZE);
    for i in 0..NAME_SIZE {
        f[off + i] = if i < n { bytes[i] } else { b' ' };
    }
}

fn write_bcd_price(f: &mut [u8], off: usize, minor: i64) {
    let clamped = minor.clamp(0, 99_999_999);
    let digits = format!("{clamped:08}");
    let d = digits.as_bytes();
    for i in 0..4 {
        let hi = (d[i * 2] - b'0') << 4;
        let lo = d[i * 2 + 1] - b'0';
        f[off + i] = hi | lo;
    }
}

/// 会话开场帧（`0E 01 00 34 12 00` + 0x00 + BCD 时间戳 6 字节）。
pub fn session_frame(now: chrono::NaiveDateTime) -> Vec<u8> {
    use chrono::{Datelike, Timelike};
    let mut f = vec![0u8; FRAME_SIZE];
    f[0] = 0x0E;
    f[1] = 0x01;
    f[2] = 0x00;
    f[3] = 0x34;
    f[4] = 0x12;
    f[5] = 0x00;
    f[6] = 0x00;
    let bcd = [
        now.year() % 100,
        now.month() as i32,
        now.day() as i32,
        now.hour() as i32,
        now.minute() as i32,
        now.second() as i32,
    ];
    for (i, v) in bcd.iter().enumerate() {
        f[7 + i] = bcd_byte(*v);
    }
    f
}

/// 配置帧：`0E 04 00 04 04 04 04`。
pub fn config_frame() -> Vec<u8> {
    let mut f = vec![0u8; FRAME_SIZE];
    f[0] = 0x0E;
    f[1] = 0x04;
    f[2] = 0x00;
    f[3] = 0x04;
    f[4] = 0x04;
    f[5] = 0x04;
    f[6] = 0x04;
    f
}

/// 结束帧：`0E 02 00 34 12 00`。
pub fn end_frame() -> Vec<u8> {
    let mut f = vec![0u8; FRAME_SIZE];
    f[0] = 0x0E;
    f[1] = 0x02;
    f[2] = 0x00;
    f[3] = 0x34;
    f[4] = 0x12;
    f[5] = 0x00;
    f
}

/// `01` 名称帧：`[01][PLU 号 LE][品名 GBK 36B 空格填充]`。
pub fn plu_name_frame(plu: &PluItem) -> Vec<u8> {
    let mut f = vec![0u8; FRAME_SIZE];
    f[0] = 0x01;
    f[1] = (plu.plu_no & 0xFF) as u8;
    f[2] = ((plu.plu_no >> 8) & 0xFF) as u8;
    write_gbk_name(&mut f, 3, plu.display_name());
    f
}

/// `0B` 数据帧：4 条 64B 子记录（布局见 Kotlin 注释）。
pub fn plu_data_frame(chunk: &[PluItem]) -> Vec<u8> {
    let mut f = vec![0u8; FRAME_SIZE];
    f[0] = 0x0B;
    for (k, plu) in chunk.iter().take(PLUS_PER_FRAME).enumerate() {
        let base = 1 + k * SLOT_SIZE;
        write_gbk_name(&mut f, base + 2, plu.display_name());
        let no = plu.plu_no;
        f[base + 38] = ((no >> 16) & 0xFF) as u8;
        f[base + 39] = ((no >> 8) & 0xFF) as u8;
        f[base + 40] = (no & 0xFF) as u8;
        f[base + 43] = bcd_byte(dept_code(plu.main_group));
        f[base + 44] = barcode_byte(&plu.ean_code);
        write_bcd_price(&mut f, base + 45, plu.unit_price);
        f[base + 49] = 0x04;
        f[base + 50] = plu.effective_shelf_life_days().clamp(0, 255) as u8;
        f[base + 57] = 0x05;
    }
    f
}

/// PLU 槽位请求帧（探测 / 回收单槽读）：`0E 03 00 {slot LE} 80`。
pub fn slot_request_frame(slot: i32) -> Vec<u8> {
    let mut f = vec![0u8; FRAME_SIZE];
    f[0] = 0x0E;
    f[1] = 0x03;
    f[2] = 0x00;
    f[3] = (slot & 0xFF) as u8;
    f[4] = ((slot >> 8) & 0xFF) as u8;
    f[5] = 0x80;
    f
}

/// 解析桥接输出的单行 PLU JSON → PluItem。
pub fn parse_plu_json(line: &str) -> Option<PluItem> {
    if !line.contains("\"LFCode\"") {
        return None;
    }
    fn num(line: &str, key: &str) -> Option<i64> {
        let pat = format!("\"{key}\"");
        let mut idx = line.find(&pat)? + pat.len();
        let rest = &line[idx..];
        let colon = rest.find(':')? + 1;
        let rest = rest[colon..].trim_start();
        let end = rest
            .find(|c: char| !c.is_ascii_digit() && c != '-')
            .unwrap_or(rest.len());
        rest[..end].parse::<i64>().ok()
    }
    fn s(line: &str, key: &str) -> Option<String> {
        let pat = format!("\"{key}\"");
        let idx = line.find(&pat)? + pat.len();
        let rest = &line[idx..];
        let q = rest.find('"')? + 1;
        let rest = &rest[q..];
        let end = rest.find('"')?;
        Some(rest[..end].to_string())
    }
    let plu_no = num(line, "LFCode")? as i32;
    let bar = num(line, "BarCode").unwrap_or(0);
    Some(PluItem {
        plu_no,
        name: s(line, "PluName").unwrap_or_default(),
        weight_flag: 0,
        main_group: num(line, "Deptment").unwrap_or(0) as i32,
        unit_price: num(line, "UnitPrice").unwrap_or(0),
        used_by_date: num(line, "ShlefTime").unwrap_or(0) as i32,
        ean_code: if bar > 0 { bar.to_string() } else { String::new() },
        ..Default::default()
    })
}

// ---------------------------------------------------------------------------
// 驱动
// ---------------------------------------------------------------------------

pub struct RongtaDriver;

impl RongtaDriver {
    async fn is_udp_alive(&self, device: &ScaleDevice) -> bool {
        let frame = slot_request_frame(PROBE_SLOT);
        let addr = format!("{}:{}", device.ip, device.effective_port());
        let Ok(sock) = UdpSocket::bind("0.0.0.0:0").await else {
            return false;
        };
        if sock.connect(&addr).await.is_err() {
            return false;
        }
        let mut buf = vec![0u8; 512];
        for _ in 0..PROBE_ATTEMPTS {
            if sock.send(&frame).await.is_err() {
                continue;
            }
            match tokio::time::timeout(
                Duration::from_millis(PROBE_ACK_TIMEOUT_MS),
                sock.recv(&mut buf),
            )
            .await
            {
                Ok(Ok(n)) if n >= 2 && buf[0] == 0x0E && buf[1] == 0x03 => return true,
                _ => continue,
            }
        }
        false
    }
}

#[async_trait]
impl ScaleDriver for RongtaDriver {
    fn brand(&self) -> ScaleBrand {
        ScaleBrand::Rongta
    }

    async fn status(&self, device: &ScaleDevice) -> Result<ScaleStatus, DriverError> {
        let online = self.is_udp_alive(device).await;
        Ok(ScaleStatus {
            online,
            model: if device.model.is_empty() {
                "RLS1000".into()
            } else {
                device.model.clone()
            },
            channel: if online {
                format!("UDP:{}", device.effective_port())
            } else {
                String::new()
            },
            channel_detail: "UDP 状态帧应答".into(),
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
        let addr = format!("{}:{}", device.ip, device.effective_port());
        let sock = UdpSocket::bind("0.0.0.0:0")
            .await
            .map_err(|e| DriverError::Connect(format!("UDP 绑定失败：{e}")))?;
        let _ = sock.set_broadcast(true);
        sock.connect(&addr)
            .await
            .map_err(|e| DriverError::Connect(format!("UDP 连接 {addr} 失败：{e}")))?;

        let send8 = |frame: Vec<u8>| {
            let sock = &sock;
            async move {
                for _ in 0..8 {
                    sock.send(&frame)
                        .await
                        .map_err(|e| DriverError::Io(e.to_string()))?;
                    tokio::time::sleep(Duration::from_millis(FRAME_GAP_MS)).await;
                }
                Ok::<(), DriverError>(())
            }
        };

        send8(session_frame(chrono::Local::now().naive_local())).await?;
        send8(config_frame()).await?;
        for chunk in plus.chunks(PLUS_PER_FRAME) {
            send8(plu_data_frame(chunk)).await?;
        }
        for plu in plus {
            send8(plu_name_frame(plu)).await?;
        }
        send8(end_frame()).await?;

        Ok(BatchResult {
            total: plus.len(),
            success: plus.len(),
            failed: 0,
            errors: Vec::new(),
        })
    }

    async fn upload_plu(&self, device: &ScaleDevice) -> Result<Vec<PluItem>, DriverError> {
        let dir = tools::tools_dir("rongta").ok_or_else(|| {
            DriverError::Unsupported(
                "容大工具目录未找到（需 rtslabelscale.dll + SYSTEM.CFG + RongtaPluBridge.exe）".into(),
            )
        })?;
        let exe = dir.join(BRIDGE_EXE);
        if !exe.is_file() {
            return Err(DriverError::Unsupported(format!(
                "容大回收桥接缺失：{}",
                exe.display()
            )));
        }
        let out = std::env::temp_dir().join(format!(
            "scaleplex-rongta-plu-{}.ndjson",
            std::process::id()
        ));
        let _ = std::fs::remove_file(&out);
        let mut child = std::process::Command::new(&exe)
            .arg(&device.ip)
            .arg(&out)
            .current_dir(&dir)
            .stdout(std::process::Stdio::piped())
            .stderr(std::process::Stdio::null())
            .spawn()
            .map_err(|e| DriverError::Io(format!("启动容大桥接失败：{e}")))?;
        let deadline = std::time::Instant::now() + Duration::from_millis(UPLOAD_TIMEOUT_MS);
        let status = loop {
            match child.try_wait() {
                Ok(Some(s)) => break s,
                Ok(None) => {
                    if std::time::Instant::now() >= deadline {
                        let _ = child.kill();
                        return Err(DriverError::Timeout(format!(
                            "容大回收超时（{UPLOAD_TIMEOUT_MS}ms）"
                        )));
                    }
                    tokio::time::sleep(Duration::from_millis(100)).await;
                }
                Err(e) => return Err(DriverError::Io(e.to_string())),
            }
        };
        let code = status.code().unwrap_or(-1);
        if code < 0 {
            return Err(DriverError::Protocol(format!("容大回收失败 (exit={code})")));
        }
        let text = std::fs::read_to_string(&out).unwrap_or_default();
        let _ = std::fs::remove_file(&out);
        Ok(text.lines().filter_map(parse_plu_json).collect())
    }

    async fn read_trade_log(&self, _device: &ScaleDevice) -> Result<Vec<TradeRecord>, DriverError> {
        Err(DriverError::Unsupported("容大流水回收协议待抓包标定".into()))
    }

    async fn sync_time(&self, device: &ScaleDevice) -> Result<(), DriverError> {
        let frame = session_frame(chrono::Local::now().naive_local());
        let addr = format!("{}:{}", device.ip, device.effective_port());
        let sock = UdpSocket::bind("0.0.0.0:0")
            .await
            .map_err(|e| DriverError::Connect(format!("UDP 绑定失败：{e}")))?;
        let _ = sock.set_broadcast(true);
        sock.connect(&addr)
            .await
            .map_err(|e| DriverError::Connect(format!("UDP 连接 {addr} 失败：{e}")))?;
        let mut acked = 0;
        let mut buf = [0u8; 16];
        for _ in 0..8 {
            sock.send(&frame)
                .await
                .map_err(|e| DriverError::Io(e.to_string()))?;
            if let Ok(Ok(n)) =
                tokio::time::timeout(Duration::from_millis(ACK_TIMEOUT_MS), sock.recv(&mut buf))
                    .await
            {
                if n > 0 && buf[0] == ACK_BYTE {
                    acked += 1;
                }
            }
            tokio::time::sleep(Duration::from_millis(FRAME_GAP_MS)).await;
        }
        if acked == 0 {
            return Err(DriverError::Timeout(
                "容大秤端未确认校时帧（未收到 0x02 ACK）".into(),
            ));
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn frame_layouts() {
        let f = session_frame(
            chrono::NaiveDate::from_ymd_opt(2026, 12, 16)
                .unwrap()
                .and_hms_opt(9, 38, 58)
                .unwrap(),
        );
        assert_eq!(FRAME_SIZE, f.len());
        assert_eq!(&[0x0E, 0x01, 0x00, 0x34, 0x12, 0x00, 0x00], &f[..7]);
        assert_eq!(0x26, f[7]); // 年 26
        assert_eq!(0x12, f[8]); // 月 12
        assert_eq!(0x16, f[9]); // 日 16
        assert_eq!(0x09, f[10]);
        assert_eq!(0x38, f[11]);
        assert_eq!(0x58, f[12]);

        assert_eq!(&[0x0E, 0x04, 0x00, 0x04, 0x04, 0x04, 0x04], &config_frame()[..7]);
        assert_eq!(&[0x0E, 0x02, 0x00, 0x34, 0x12, 0x00], &end_frame()[..6]);
        let slot = slot_request_frame(1);
        assert_eq!(&[0x0E, 0x03, 0x00, 0x01, 0x00, 0x80], &slot[..6]);
    }

    #[test]
    fn data_frame_layout() {
        let plu = PluItem {
            plu_no: 1,
            name: "苹果".into(),
            weight_flag: 0,
            main_group: 2,
            unit_price: 2080,
            used_by_date: 5,
            ean_code: "690123456".into(),
            ..Default::default()
        };
        let f = plu_data_frame(std::slice::from_ref(&plu));
        assert_eq!(0x0B, f[0]);
        let base = 1;
        assert_eq!(0x02, f[base + 43]); // 部门 BCD
        assert_eq!(690123456u32 & 0xFF, f[base + 44] as u32); // 条码低字节
        // 20.80 元 = 2080 分 → "00002080" → 00 00 20 80
        assert_eq!(&[0x00, 0x00, 0x20, 0x80], &f[base + 45..base + 49]);
        assert_eq!(0x04, f[base + 49]);
        assert_eq!(5, f[base + 50]);
        assert_eq!(0x05, f[base + 57]);
    }

    #[test]
    fn parses_bridge_json() {
        let line = r#"{"LFCode": 12, "PluName": "鲜肉", "UnitPrice": 2680, "Deptment": 3, "ShlefTime": 7, "BarCode": 69012345}"#;
        let p = parse_plu_json(line).unwrap();
        assert_eq!(12, p.plu_no);
        assert_eq!("鲜肉", p.name);
        assert_eq!(2680, p.unit_price);
        assert_eq!(3, p.main_group);
        assert_eq!(7, p.used_by_date);
        assert_eq!("69012345", p.ean_code);
    }
}
