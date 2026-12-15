//! 业务服务层（对应旧 Kotlin `service` 模块的 `ScaleService` / `PluService` 核心路径）。
//!
//! 目前覆盖：设备 CRUD、PLU CRUD、在线检测、批量下发（下发后顺带校时 + 审计）、
//! PLU 回收、流水回收（整批替换入库）、校时、审计日志。

use rusqlite::Connection;
use scaleplex_core::{
    BatchError, BatchResult, PluItem, ScaleBrand, ScaleDevice, ScaleStatus, TradeRecord,
};
use scaleplex_db::dao;
use scaleplex_drivers::{driver_for, ScaleDriver};
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

pub fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

pub struct AppService {
    conn: Mutex<Connection>,
    data_dir: PathBuf,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeviceDownloadResult {
    pub device_id: i64,
    pub device_name: String,
    pub result: BatchResult,
    /// `ok` / `skip` / `error` / `unsupported`（与旧审计里的 clock= 一致）
    pub clock: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub error: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UploadResult {
    pub device_id: i64,
    pub items: Vec<PluItem>,
}

impl AppService {
    pub fn new(db_path: &Path) -> Result<Self, String> {
        let conn = scaleplex_db::open(db_path)?;
        Ok(AppService {
            conn: Mutex::new(conn),
            data_dir: db_path.parent().map(|p| p.to_path_buf()).unwrap_or_default(),
        })
    }

    pub fn data_dir(&self) -> &Path {
        &self.data_dir
    }

    fn db<T>(&self, f: impl FnOnce(&Connection) -> Result<T, String>) -> Result<T, String> {
        let guard = self.conn.lock().map_err(|_| "数据库锁异常".to_string())?;
        f(&guard)
    }

    fn audit(&self, action: &str, device_id: Option<i64>, detail: &str, success: bool) {
        let _ = self.db(|c| dao::add_log(c, action, device_id, detail, success, now_ms()));
    }

    // ---- 设备 ----

    pub fn list_devices(&self) -> Result<Vec<ScaleDevice>, String> {
        self.db(dao::list_devices)
    }

    /// 新增（id=0）或更新设备；返回保存后的记录。
    pub fn save_device(&self, d: &ScaleDevice) -> Result<ScaleDevice, String> {
        if d.name.trim().is_empty() {
            return Err("设备名称不能为空".into());
        }
        if d.comm_type != scaleplex_core::CommType::Serial && d.ip.trim().is_empty() {
            return Err("请输入秤的 IP 地址".into());
        }
        let id = self.db(|c| {
            if d.id <= 0 {
                dao::insert_device(c, d)
            } else {
                dao::update_device(c, d)?;
                Ok(d.id)
            }
        })?;
        let mut saved = d.clone();
        saved.id = id;
        if saved.port == 0 {
            saved.port = saved.brand.default_port();
        }
        Ok(saved)
    }

    pub fn delete_device(&self, id: i64) -> Result<(), String> {
        self.db(|c| dao::delete_device(c, id))
    }

    // ---- PLU ----

    pub fn list_plus(&self) -> Result<Vec<PluItem>, String> {
        self.db(dao::list_plus)
    }

    pub fn save_plu(&self, p: &PluItem) -> Result<i64, String> {
        if p.plu_no <= 0 {
            return Err("PLU 号必须大于 0".into());
        }
        self.db(|c| dao::upsert_plu(c, p, now_ms()))
    }

    pub fn delete_plu(&self, plu_no: i32) -> Result<(), String> {
        self.db(|c| dao::delete_plu(c, plu_no))
    }

    // ---- 业务（异步、网络 IO） ----

    fn require_driver(&self, brand: ScaleBrand) -> Result<std::sync::Arc<dyn ScaleDriver>, String> {
        driver_for(brand).ok_or_else(|| {
            format!(
                "{} 的驱动尚未迁移到 Tauri/Rust 版（当前已迁移：大华 DAHUA）",
                brand.display_name()
            )
        })
    }

    async fn find_device(&self, device_id: i64) -> Result<ScaleDevice, String> {
        self.db(|c| dao::get_device(c, device_id))?
            .ok_or_else(|| format!("设备不存在: {device_id}"))
    }

    pub async fn check_device(&self, device_id: i64) -> Result<ScaleStatus, String> {
        let device = self.find_device(device_id).await?;
        let driver = self.require_driver(device.brand)?;
        let r = driver.status(&device).await;
        self.audit(
            "device.probe",
            Some(device_id),
            &format!(
                "online={} channel={} {}",
                r.as_ref().map(|s| s.online).unwrap_or(false),
                r.as_ref().map(|s| s.channel.as_str()).unwrap_or("-"),
                r.as_ref().err().map(|e| e.to_string()).unwrap_or_default()
            ),
            r.is_ok(),
        );
        r.map_err(|e| e.to_string())
    }

    /// 批量下发 PLU 到指定设备（逐台；每台成功后顺带校时，校时失败不影响下发结果）。
    pub async fn download_plus(
        &self,
        device_ids: &[i64],
        plu_nos: Option<&[i32]>,
    ) -> Result<Vec<DeviceDownloadResult>, String> {
        let plus: Vec<PluItem> = self.db(|c| match plu_nos {
            Some(nos) if !nos.is_empty() => dao::get_plus_by_nos(c, nos),
            _ => dao::list_plus(c),
        })?;
        if plus.is_empty() {
            return Err("没有可下发的 PLU".into());
        }

        let mut out = Vec::new();
        for &device_id in device_ids {
            let device = match self.find_device(device_id).await {
                Ok(d) => d,
                Err(e) => {
                    out.push(DeviceDownloadResult {
                        device_id,
                        device_name: String::new(),
                        result: BatchResult {
                            total: plus.len(),
                            success: 0,
                            failed: plus.len(),
                            errors: vec![BatchError {
                                device_id,
                                plu_no: None,
                                message: e.clone(),
                            }],
                        },
                        clock: "skip".into(),
                        error: Some(e),
                    });
                    continue;
                }
            };

            let Some(driver) = driver_for(device.brand) else {
                let msg = format!(
                    "{} 的驱动尚未迁移到 Tauri/Rust 版（当前已迁移：大华 DAHUA）",
                    device.brand.display_name()
                );
                self.audit("plu.download", Some(device_id), &msg, false);
                out.push(DeviceDownloadResult {
                    device_id,
                    device_name: device.name.clone(),
                    result: BatchResult {
                        total: plus.len(),
                        success: 0,
                        failed: plus.len(),
                        errors: vec![BatchError {
                            device_id,
                            plu_no: None,
                            message: msg.clone(),
                        }],
                    },
                    clock: "unsupported".into(),
                    error: Some(msg),
                });
                continue;
            };

            let result = match driver.download_batch(&device, &plus).await {
                Ok(r) => r,
                Err(e) => BatchResult {
                    total: plus.len(),
                    success: 0,
                    failed: plus.len(),
                    errors: vec![BatchError {
                        device_id,
                        plu_no: None,
                        message: e.to_string(),
                    }],
                },
            };

            // 下发成功 → 顺带把秤内时钟校准到本机；失败只记录，不影响下发结果
            let clock = match driver.sync_time(&device).await {
                Ok(()) => "ok".to_string(),
                Err(e) => {
                    let msg = e.to_string();
                    if msg.contains("不支持") || msg.contains("Unsupported") {
                        "skip".to_string()
                    } else {
                        "error".to_string()
                    }
                }
            };

            self.audit(
                "plu.download",
                Some(device_id),
                &format!(
                    "total={} success={} failed={} clock={}",
                    result.total, result.success, result.failed, clock
                ),
                result.failed == 0,
            );

            out.push(DeviceDownloadResult {
                device_id,
                device_name: device.name.clone(),
                result,
                clock,
                error: None,
            });
        }
        Ok(out)
    }

    /// 回收秤内 PLU（不自动写库；由前端决定覆盖/增量或直接展示）。
    pub async fn upload_plu(&self, device_id: i64) -> Result<UploadResult, String> {
        let device = self.find_device(device_id).await?;
        let driver = self.require_driver(device.brand)?;
        let items = driver.upload_plu(&device).await.map_err(|e| e.to_string())?;
        self.audit(
            "plu.upload",
            Some(device_id),
            &format!(
                "count={} plu={}",
                items.len(),
                items
                    .iter()
                    .map(|p| p.plu_no.to_string())
                    .collect::<Vec<_>>()
                    .join(",")
            ),
            true,
        );
        Ok(UploadResult { device_id, items })
    }

    pub async fn sync_time(&self, device_id: i64) -> Result<(), String> {
        let device = self.find_device(device_id).await?;
        let driver = self.require_driver(device.brand)?;
        let r = driver.sync_time(&device).await.map_err(|e| e.to_string());
        self.audit("time.sync", Some(device_id), &format!("{:?}", r), r.is_ok());
        r
    }

    /// 读取秤内交易流水并**整批替换**入库，返回入库后的列表。
    pub async fn read_trades(&self, device_id: i64) -> Result<Vec<TradeRecord>, String> {
        let device = self.find_device(device_id).await?;
        let driver = self.require_driver(device.brand)?;
        let records = driver
            .read_trade_log(&device)
            .await
            .map_err(|e| e.to_string())?;
        self.db(|c| dao::replace_device_trades(c, device_id, &records))?;
        self.audit(
            "trade.read",
            Some(device_id),
            &format!("count={}", records.len()),
            true,
        );
        self.db(|c| dao::list_trades(c, Some(device_id), 1000))
    }

    pub fn list_trades(&self, device_id: Option<i64>, limit: usize) -> Result<Vec<TradeRecord>, String> {
        self.db(|c| dao::list_trades(c, device_id, limit))
    }

    pub fn list_logs(&self, limit: usize) -> Result<Vec<dao::LogEntry>, String> {
        self.db(|c| dao::list_logs(c, limit))
    }

    pub fn list_snapshots(&self, device_id: Option<i64>) -> Result<Vec<dao::SnapshotMeta>, String> {
        self.db(|c| dao::list_snapshots(c, device_id, 100))
    }

    pub fn save_snapshot(&self, device_id: i64, reason: &str, plus: &[PluItem]) -> Result<i64, String> {
        self.db(|c| dao::save_snapshot(c, device_id, reason, plus, now_ms()))
    }
}
