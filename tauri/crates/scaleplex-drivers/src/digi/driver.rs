//! 寺冈 DIGI SM 系列驱动（移植自 Kotlin `DigiSmDriver`）：
//! 8442 族（TWS+SMScale.dll）/ ETP 族（FTP CSV）/ b 族（SMScaleAPI.dll LabelPLU 5284B）。

use async_trait::async_trait;
use scaleplex_core::{BatchError, BatchResult, PluItem, ScaleBrand, ScaleDevice, ScaleStatus, TradeRecord};
use std::collections::HashSet;
use std::time::Duration;

use super::csv::{etp_csv, plu_csv};
use super::etp_ftp;
use super::model::{family_from_model, DigiModelFamily};
use super::plu_codec;
use super::plu_file;
use super::receipt;
use super::sm5100::{self, Mode};
use super::tools_bridge;
use crate::{DriverError, ScaleDriver};

/// ETP 族（SM-120）写操作统一提示。
const ETP_WRITE_UNSUPPORTED: &str =
    "寺冈 ETP 族（SM-120）下发/删除/时间同步暂未接入：plu0uall.csv 写入字段规范待校准，当前支持商品回收";

fn temp_file(prefix: &str, suffix: &str) -> std::path::PathBuf {
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    std::env::temp_dir().join(format!("{prefix}-{}-{nanos}{suffix}", std::process::id()))
}

/// b 族一次回读的结果；`complete = false` 表示桥接中途崩溃，只有部分槽位被遍历。
#[derive(Debug, Clone)]
pub struct Sm5100Readback {
    pub items: Vec<PluItem>,
    pub complete: bool,
    pub detail: String,
}

impl Sm5100Readback {
    fn landed_nos(&self) -> HashSet<i32> {
        self.items.iter().map(|p| p.plu_no).collect()
    }
}

/// 解析 UP 落盘的 LabelPLU 记录流（按 PLU 号去重；0 号记录已由脚本单独读）。
pub fn parse_up_records(bytes: &[u8], record_count: i32) -> Vec<PluItem> {
    let n = (record_count.max(0) as usize).min(bytes.len() / plu_codec::STRUCT_SIZE);
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    for i in 0..n {
        let off = i * plu_codec::STRUCT_SIZE;
        if let Some(p) = plu_codec::parse(&bytes[off..off + plu_codec::STRUCT_SIZE]) {
            if seen.insert(p.plu_no) {
                out.push(p);
            }
        }
    }
    out
}

/// 依据回读结果生成 b 族下发结果（纯函数）。
pub fn classify_download_5100(
    device_id: i64,
    list: &[PluItem],
    read: Option<&Sm5100Readback>,
) -> BatchResult {
    let landed: HashSet<i32> = read.map(|r| r.landed_nos()).unwrap_or_default();
    let landed_count = list.iter().filter(|p| landed.contains(&p.plu_no)).count();
    let missing: Vec<&PluItem> = list.iter().filter(|p| !landed.contains(&p.plu_no)).collect();
    if missing.is_empty() {
        return BatchResult {
            total: list.len(),
            success: list.len(),
            failed: 0,
            errors: Vec::new(),
        };
    }
    let verified = read.map(|r| r.complete || !landed.is_empty()).unwrap_or(false);
    let hint = if !verified {
        let detail = read
            .map(|r| r.detail.clone())
            .filter(|d| !d.trim().is_empty())
            .unwrap_or_else(|| "SMScaleAPI 桥接无结果".into());
        format!(
            "回读通道异常（{detail}）：无法确认 PLU 是否落秤，请用「回收」核对或稍后重试，勿重复下发以免覆盖秤端队列"
        )
    } else if read.map(|r| !r.complete).unwrap_or(false) {
        format!(
            "回读在第 {} 条后中断（SMScaleAPI 桥接崩溃）：已确认 {}/{} 条落秤，以下 PLU 未落秤，请在秤端系统设置中增大 PLU 文件记录数后重试",
            landed.len(),
            landed_count,
            list.len()
        )
    } else {
        format!(
            "落秤校验未通过：秤端仅确认 {}/{} 条（PLU 文件记录数不足或写入排队），请在秤端系统设置中增大 PLU 文件记录数后重试",
            landed_count,
            list.len()
        )
    };
    BatchResult {
        total: list.len(),
        success: landed_count,
        failed: missing.len(),
        errors: missing
            .iter()
            .take(20)
            .map(|p| BatchError {
                device_id,
                plu_no: Some(p.plu_no),
                message: hint.clone(),
            })
            .collect(),
    }
}

pub struct DigiDriver;

impl DigiDriver {
    fn family(device: &ScaleDevice) -> DigiModelFamily {
        family_from_model(&device.model)
    }

    /// b 族 PLU 批量下发：组装 LabelPLU 流 → 桥接逐条 SendLPlu → 回读校验。
    async fn download_plu_5100(&self, device: &ScaleDevice, list: &[PluItem]) -> BatchResult {
        let stream = temp_file("scaleplex-sm5100-down", ".bin");
        let mut bytes = Vec::with_capacity(list.len() * plu_codec::STRUCT_SIZE);
        for p in list {
            bytes.extend_from_slice(&plu_codec::encode(p));
        }
        if let Err(e) = std::fs::write(&stream, &bytes) {
            return BatchResult {
                total: list.len(),
                success: 0,
                failed: list.len(),
                errors: vec![BatchError {
                    device_id: device.id,
                    plu_no: None,
                    message: format!("写临时 PLU 流失败：{e}"),
                }],
            };
        }
        let r = sm5100::execute(&device.ip, Mode::Down, Some(stream.clone()), 0, 300_000).await;
        let _ = std::fs::remove_file(&stream);
        let r = match r {
            Ok(r) => r,
            Err(e) => {
                return BatchResult {
                    total: list.len(),
                    success: 0,
                    failed: list.len(),
                    errors: vec![BatchError {
                        device_id: device.id,
                        plu_no: None,
                        message: format!("b 族下发失败: {e}"),
                    }],
                };
            }
        };
        if !r.connected {
            return BatchResult {
                total: list.len(),
                success: 0,
                failed: list.len(),
                errors: vec![BatchError {
                    device_id: device.id,
                    plu_no: None,
                    message: format!("b 族连接失败（{}）", device.ip),
                }],
            };
        }
        if !r.ok {
            return BatchResult {
                total: list.len(),
                success: 0,
                failed: list.len(),
                errors: vec![BatchError {
                    device_id: device.id,
                    plu_no: None,
                    message: format!("b 族下发失败: {}", r.detail),
                }],
            };
        }
        tokio::time::sleep(Duration::from_millis(300)).await;
        let read = self.upload_5100(device).await.ok();
        classify_download_5100(device.id, list, read.as_ref())
    }

    /// b 族回读：`RDPluFAsLabel` 逐条（0 号 → 1..N）。
    async fn upload_5100(&self, device: &ScaleDevice) -> Result<Sm5100Readback, DriverError> {
        let out_file = temp_file("scaleplex-sm5100-up", ".bin");
        let r = sm5100::execute(&device.ip, Mode::Up, Some(out_file.clone()), 0, 300_000).await;
        let res = match r {
            Ok(r) => {
                if !r.connected {
                    Err(DriverError::Connect("b 族连接失败".into()))
                } else {
                    let complete = !r.detail.starts_with(sm5100::UP_PARTIAL_PREFIX);
                    let bytes = std::fs::read(&out_file).unwrap_or_default();
                    if bytes.is_empty() || r.record_count <= 0 {
                        Ok(Sm5100Readback {
                            items: Vec::new(),
                            complete,
                            detail: r.detail,
                        })
                    } else {
                        let items = parse_up_records(&bytes, r.record_count);
                        if !r.plus_nos.is_empty() {
                            eprintln!(
                                "[digi b] 回收 {}：{} 条，秤端返回 PLU 号 {}",
                                device.ip,
                                items.len(),
                                r.plus_nos
                            );
                        }
                        Ok(Sm5100Readback {
                            items,
                            complete,
                            detail: r.detail,
                        })
                    }
                }
            }
            Err(e) => Err(e),
        };
        let _ = std::fs::remove_file(&out_file);
        res
    }

    /// b 族流水读取：`ReadReceiptDetail` 从记录号 1 顺序读。
    async fn read_trade_log_5100(&self, device: &ScaleDevice) -> Result<Vec<TradeRecord>, DriverError> {
        let out_file = temp_file("scaleplex-sm5100-receipt", ".bin");
        let r = sm5100::execute(&device.ip, Mode::Receipt, Some(out_file.clone()), 0, 300_000).await;
        let res = match r {
            Ok(r) if !r.connected => Err(DriverError::Connect(format!("b 族连接失败（{}）", device.ip))),
            Ok(_) => {
                let bytes = std::fs::read(&out_file).unwrap_or_default();
                if bytes.is_empty() {
                    Ok(Vec::new())
                } else {
                    Ok(receipt::parse_detail_all(&bytes, device.id))
                }
            }
            Err(e) => Err(e),
        };
        let _ = std::fs::remove_file(&out_file);
        res
    }
}

#[async_trait]
impl ScaleDriver for DigiDriver {
    fn brand(&self) -> ScaleBrand {
        ScaleBrand::Digi
    }

    async fn status(&self, device: &ScaleDevice) -> Result<ScaleStatus, DriverError> {
        let port = device.effective_port();
        match Self::family(device) {
            DigiModelFamily::FamilyEtp => {
                let online = etp_ftp::check_online(&device.ip, etp_ftp::DEFAULT_FTP_PORT).await;
                Ok(ScaleStatus {
                    online,
                    model: if device.model.is_empty() { "DIGI SM-120".into() } else { device.model.clone() },
                    channel: if online { "FTP:21".into() } else { String::new() },
                    channel_detail: "FTP admin 登录探测（ETP 族）".into(),
                    version: String::new(),
                })
            }
            DigiModelFamily::FamilyB => {
                let r = sm5100::probe_tcp(&device.ip, 1500, 400).await;
                let p = sm5100::port_of(&device.ip).unwrap_or(0);
                Ok(ScaleStatus {
                    online: r.connected,
                    model: if device.model.is_empty() { "DIGI SM5100".into() } else { device.model.clone() },
                    channel: format!("TCP:{p}"),
                    channel_detail: r.detail,
                    version: String::new(),
                })
            }
            _ => {
                let online = tools_bridge::check_online(&device.ip, port).await;
                Ok(ScaleStatus {
                    online,
                    model: if device.model.is_empty() { "DIGI SM".into() } else { device.model.clone() },
                    channel: if online { "TWS".into() } else { String::new() },
                    channel_detail: "TWS RDR 25 探测".into(),
                    version: String::new(),
                })
            }
        }
    }

    async fn download_batch(
        &self,
        device: &ScaleDevice,
        plus: &[PluItem],
    ) -> Result<BatchResult, DriverError> {
        if plus.is_empty() {
            return Ok(BatchResult::default());
        }
        match Self::family(device) {
            DigiModelFamily::FamilyEtp => Err(DriverError::Unsupported(ETP_WRITE_UNSUPPORTED.into())),
            DigiModelFamily::FamilyB => Ok(self.download_plu_5100(device, plus).await),
            _ => {
                let lines = plu_csv::write_plus(plus, 2, true);
                let csv_file = temp_file("scaleplex-digi-plu", ".csv");
                std::fs::write(&csv_file, lines.join("\r\n"))
                    .map_err(|e| DriverError::Io(e.to_string()))?;
                let r = tools_bridge::download_plu_via_dll(&csv_file, &[device.ip.clone()], 180_000).await;
                let _ = std::fs::remove_file(&csv_file);
                let codes = r?;
                match codes.get(&device.ip) {
                    None => Ok(BatchResult {
                        total: plus.len(),
                        success: 0,
                        failed: plus.len(),
                        errors: vec![BatchError {
                            device_id: device.id,
                            plu_no: None,
                            message: format!("下发结果中缺少本秤（IP {}）", device.ip),
                        }],
                    }),
                    Some(&0) => Ok(BatchResult {
                        total: plus.len(),
                        success: plus.len(),
                        failed: 0,
                        errors: Vec::new(),
                    }),
                    Some(&code) => Ok(BatchResult {
                        total: plus.len(),
                        success: 0,
                        failed: plus.len(),
                        errors: vec![BatchError {
                            device_id: device.id,
                            plu_no: None,
                            message: format!("{} ({code})", tools_bridge::describe_result(code)),
                        }],
                    }),
                }
            }
        }
    }

    async fn upload_plu(&self, device: &ScaleDevice) -> Result<Vec<PluItem>, DriverError> {
        match Self::family(device) {
            DigiModelFamily::FamilyEtp => {
                let csv = etp_ftp::download_plu_csv(&device.ip, etp_ftp::DEFAULT_FTP_PORT)
                    .await
                    .ok_or_else(|| DriverError::Connect(format!("plu0uall.csv 回收失败（FTP {}:21）", device.ip)))?;
                Ok(etp_csv::parse(&csv))
            }
            DigiModelFamily::FamilyB => Ok(self.upload_5100(device).await?.items),
            _ => {
                let port = device.effective_port();
                let (codes, dat, no_records) = tools_bridge::read_plu_file(&device.ip, port).await?;
                if codes.is_empty() {
                    return Err(DriverError::Protocol("回收 PLU 失败：无结果".into()));
                }
                if !codes.contains(&0) && !codes.contains(&-3) {
                    let desc: Vec<String> = codes
                        .iter()
                        .map(|&c| format!("{} ({c})", tools_bridge::describe_result(c)))
                        .collect();
                    return Err(DriverError::Protocol(format!("回收 PLU 失败: {}", desc.join(","))));
                }
                if no_records || dat.is_none() {
                    return Ok(Vec::new());
                }
                let path = dat.unwrap();
                let text = crate::proc::decode_console(&std::fs::read(&path).unwrap_or_default());
                let lines: Vec<String> = text.lines().map(|s| s.to_string()).collect();
                Ok(plu_file::parse_lines(&lines))
            }
        }
    }

    async fn read_trade_log(&self, device: &ScaleDevice) -> Result<Vec<TradeRecord>, DriverError> {
        match Self::family(device) {
            DigiModelFamily::FamilyEtp => {
                Err(DriverError::Unsupported("寺冈 ETP 族（SM-120）流水回收暂未接入".into()))
            }
            DigiModelFamily::FamilyB => self.read_trade_log_5100(device).await,
            _ => tools_bridge::read_receipt_detail(&device.ip, device.effective_port(), device.id).await,
        }
    }

    async fn sync_time(&self, device: &ScaleDevice) -> Result<(), DriverError> {
        match Self::family(device) {
            DigiModelFamily::FamilyEtp => Err(DriverError::Unsupported(ETP_WRITE_UNSUPPORTED.into())),
            DigiModelFamily::FamilyB => {
                let r = sm5100::execute(&device.ip, Mode::Time, None, 0, 120_000).await?;
                if !r.ok {
                    return Err(DriverError::Protocol("b 族时间同步失败".into()));
                }
                Ok(())
            }
            _ => Err(DriverError::Unsupported(
                "寺冈 8442 族时间同步暂未接入（TWS 命令行无对应文件号）".into(),
            )),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn item(plu_no: i32) -> PluItem {
        PluItem { plu_no, name: format!("item{plu_no}"), ..Default::default() }
    }

    #[test]
    fn classify_all_landed() {
        let list = vec![item(1), item(2)];
        let read = Sm5100Readback { items: list.clone(), complete: true, detail: "up".into() };
        let r = classify_download_5100(9, &list, Some(&read));
        assert_eq!(2, r.success);
        assert_eq!(0, r.failed);
        assert!(r.errors.is_empty());
    }

    #[test]
    fn classify_partial_crash_counts_landed() {
        let list = vec![item(1), item(2), item(3), item(4)];
        let read = Sm5100Readback {
            items: vec![item(1), item(2)],
            complete: false,
            detail: "up-partial(bridge crashed after 2 records)".into(),
        };
        let r = classify_download_5100(9, &list, Some(&read));
        assert_eq!(2, r.success);
        assert_eq!(2, r.failed);
        assert_eq!(2, r.errors.len());
        assert!(r.errors[0].message.contains("回读在第 2 条后中断"), "{}", r.errors[0].message);
        assert!(r.errors[0].message.contains("2/4"));
    }

    #[test]
    fn classify_channel_error_is_not_verified() {
        let list = vec![item(1)];
        let r = classify_download_5100(9, &list, None);
        assert_eq!(0, r.success);
        assert_eq!(1, r.failed);
        assert!(r.errors[0].message.contains("回读通道异常"), "{}", r.errors[0].message);
    }

    #[test]
    fn classify_complete_but_missing_hints_capacity() {
        let list = vec![item(1), item(2), item(3)];
        let read = Sm5100Readback { items: vec![item(1)], complete: true, detail: "up".into() };
        let r = classify_download_5100(9, &list, Some(&read));
        assert_eq!(1, r.success);
        assert_eq!(2, r.failed);
        assert!(r.errors[0].message.contains("PLU 文件记录数"), "{}", r.errors[0].message);
    }

    #[test]
    fn parse_up_records_dedupes() {
        let mut bytes = plu_codec::encode(&item(1));
        bytes.extend_from_slice(&plu_codec::encode(&item(2)));
        bytes.extend_from_slice(&plu_codec::encode(&item(2)));
        let items = parse_up_records(&bytes, 3);
        assert_eq!(vec![1, 2], items.iter().map(|p| p.plu_no).collect::<Vec<_>>());
    }
}
