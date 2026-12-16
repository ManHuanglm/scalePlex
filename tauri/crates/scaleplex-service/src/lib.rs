//! 业务服务层（对应旧 Kotlin `service` 模块的 `ScaleService` / `PluService` 核心路径）。
//!
//! 目前覆盖：设备 CRUD、PLU CRUD、在线检测、批量下发（下发后顺带校时 + 审计）、
//! PLU 回收、流水回收（整批替换入库）、校时、审计日志。

pub mod capture;

use rusqlite::Connection;
use scaleplex_core::{
    display_to_minor, BatchError, BatchResult, PluItem, ScaleBrand, ScaleDevice, ScaleStatus, TradeRecord,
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
    capture: std::sync::Arc<capture::CaptureManager>,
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

/// 固件刷写进度（经 Tauri 事件 `flash-progress` 推给前端）。
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FirmwareProgress {
    /// `mettler_udp` / `bplus_arts` / `digi_ftp`
    pub kind: String,
    pub percent: i32,
    pub seq: i32,
    pub total: i32,
    pub file: String,
    pub sent: u64,
    pub size: u64,
    pub stage: String,
}

/// 一次固件刷写的结果汇总。
#[derive(Debug, Clone, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FlashOutcome {
    pub ok: bool,
    pub error: String,
    pub elapsed_ms: u64,
    pub frames: i32,
    pub bytes: u64,
    pub version: String,
    pub image_version: String,
    pub written: i32,
    pub failed: i32,
}

fn split_csv_line(line: &str) -> Vec<String> {
    let mut cols = Vec::new();
    let mut sb = String::new();
    let mut in_quotes = false;
    let chars: Vec<char> = line.chars().collect();
    let mut i = 0;
    while i < chars.len() {
        let ch = chars[i];
        if in_quotes && ch == '"' && i + 1 < chars.len() && chars[i + 1] == '"' {
            sb.push('"');
            i += 1;
        } else if ch == '"' {
            in_quotes = !in_quotes;
        } else if ch == ',' && !in_quotes {
            cols.push(std::mem::take(&mut sb));
        } else {
            sb.push(ch);
        }
        i += 1;
    }
    cols.push(sb);
    cols
}

impl AppService {
    pub fn new(db_path: &Path) -> Result<Self, String> {
        let conn = scaleplex_db::open(db_path)?;
        Ok(AppService {
            conn: Mutex::new(conn),
            data_dir: db_path.parent().map(|p| p.to_path_buf()).unwrap_or_default(),
            capture: std::sync::Arc::new(capture::CaptureManager::new()),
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

    // ---- 固件刷写（托利多 UDP 5001 / bPlus ARTS 3001 / 寺冈 FTP） ----

    /// 托利多 UDP 更新模式在线探测（seq0 身份帧 → `06`）。
    pub async fn mettler_udp_probe(&self, ip: &str, port: u16) -> Result<String, String> {
        scaleplex_drivers::mettler::flasher::probe(ip, port, 800).await
    }

    /// 托利多 bCom / RL00：UDP 5001 分块刷写（.dat 二进制固件）。
    pub async fn flash_mettler_udp<F: FnMut(FirmwareProgress) + Send>(
        &self,
        ip: &str,
        port: u16,
        file_path: &str,
        mut on_progress: F,
    ) -> Result<FlashOutcome, String> {
        let path = Path::new(file_path);
        let bytes = std::fs::read(path).map_err(|e| format!("读取固件失败：{e}"))?;
        let size = bytes.len() as u64;
        let mut cb = move |p: scaleplex_drivers::mettler::flasher::Progress| {
            on_progress(FirmwareProgress {
                kind: "mettler_udp".into(),
                percent: p.percent(),
                seq: p.seq,
                total: p.total,
                file: String::new(),
                sent: 0,
                size,
                stage: p.phase,
            });
        };
        let r = scaleplex_drivers::mettler::flasher::flash(
            ip,
            &bytes,
            port,
            scaleplex_drivers::mettler::flasher::ACK_TIMEOUT_STEPS,
            scaleplex_drivers::mettler::flasher::FIRST_FRAME_TIMEOUT_STEPS,
            &mut cb,
        )
        .await;
        self.audit(
            "firmware.mettler_udp",
            None,
            &format!(
                "ip={ip} file={} size={size} frames={} elapsed={:.1}s ok={} {}",
                path.file_name().and_then(|s| s.to_str()).unwrap_or(""),
                r.frames,
                r.elapsed_ms as f64 / 1000.0,
                r.ok,
                r.error
            ),
            r.ok,
        );
        Ok(FlashOutcome {
            ok: r.ok,
            error: r.error,
            elapsed_ms: r.elapsed_ms,
            frames: r.frames,
            bytes: size,
            ..Default::default()
        })
    }

    /// 托利多 bPlus：ARTS 3001 整包刷写（zip 或 .mot：配置 → 固件 → 国家配置 → 镜像版本）。
    pub async fn flash_mettler_arts<F: FnMut(FirmwareProgress) + Send>(
        &self,
        ip: &str,
        port: u16,
        file_path: &str,
        verify_version: bool,
        mut on_progress: F,
    ) -> Result<FlashOutcome, String> {
        let path = std::path::PathBuf::from(file_path);
        let name = path
            .file_name()
            .map(|s| s.to_string_lossy().to_string())
            .unwrap_or_default();
        let mut cb = move |p: scaleplex_drivers::mettler::arts::Progress| {
            on_progress(FirmwareProgress {
                kind: "bplus_arts".into(),
                percent: p.percent,
                seq: 0,
                total: 0,
                file: name.clone(),
                sent: 0,
                size: 0,
                stage: p.phase,
            });
        };
        let r = scaleplex_drivers::mettler::arts::flash(ip, &path, port, &mut cb, verify_version, 9000).await;
        self.audit(
            "firmware.bplus",
            None,
            &format!(
                "ip={ip} file={} size={} elapsed={:.1}s ok={} version={} image={} {}",
                path.file_name().and_then(|s| s.to_str()).unwrap_or(""),
                r.bytes,
                r.elapsed_ms as f64 / 1000.0,
                r.ok,
                r.version,
                r.image_version,
                r.error
            ),
            r.ok,
        );
        Ok(FlashOutcome {
            ok: r.ok,
            error: r.error,
            elapsed_ms: r.elapsed_ms,
            frames: 0,
            bytes: r.bytes,
            version: r.version,
            image_version: r.image_version,
            ..Default::default()
        })
    }

    /// bPlus：ARTS `ReadAll ModuleInformation`（当前固件版本 / 镜像版本 / 国家 / 序列号）。
    pub async fn mettler_arts_modules(
        &self,
        ip: &str,
        port: u16,
    ) -> Result<scaleplex_drivers::mettler::arts::Modules, String> {
        scaleplex_drivers::mettler::arts::read_modules(ip, port, 4000).await
    }

    // ---- 寺冈固件（目录扫描 / 升级模式探测 / FTP 刷写） ----

    /// 寺冈固件目录扫描入口：返回可作为扫描根的目录（含固件子目录）。
    pub fn digi_firmware_groups(&self, root: &str) -> Vec<String> {
        scaleplex_drivers::digi::firmware::firmware_groups(Path::new(root.trim()))
            .iter()
            .map(|p| p.display().to_string())
            .collect()
    }

    /// 扫描目录下的全部寺冈升级包（目录 + zip），按完整度/机型/版本排序。
    pub fn digi_firmware_packages(&self, root: &str) -> Vec<scaleplex_drivers::digi::firmware::FirmwarePackage> {
        scaleplex_drivers::digi::firmware::scan_packages(Path::new(root.trim()), 5)
    }

    /// 解析单个寺冈固件文件（zip 整包或单文件）。
    pub fn digi_firmware_package(&self, path: &str) -> Result<scaleplex_drivers::digi::firmware::FirmwarePackage, String> {
        let p = Path::new(path.trim());
        if !p.is_file() {
            return Err(format!("文件不存在：{}", p.display()));
        }
        if p.extension().map(|e| e.eq_ignore_ascii_case("zip")).unwrap_or(false) {
            return scaleplex_drivers::digi::firmware::parse_zip_package(p)
                .ok_or_else(|| format!("zip 内没有可识别的寺冈固件：{}", p.display()));
        }
        let f = scaleplex_drivers::digi::firmware::parse_firmware_file(p)
            .ok_or_else(|| format!("不是可识别的寺冈固件文件：{}", p.display()))?;
        let name = p.file_stem().map(|s| s.to_string_lossy().to_string()).unwrap_or_default();
        Ok(scaleplex_drivers::digi::firmware::build_package(&name, &p.display().to_string(), vec![f]))
    }

    /// 寺冈升级模式 FTP 连通自检（只登录，不写数据）。
    pub async fn digi_firmware_probe(&self, ip: &str, model: &str) -> Result<String, String> {
        let m = if model.trim().is_empty() { None } else { Some(model) };
        scaleplex_drivers::digi::firmware::probe(ip, m).await
    }

    /// 寺冈 FTP 刷写一个升级包（.hey/.hex 主程序转换需 allow_hey=true）。
    pub async fn flash_digi<F: FnMut(FirmwareProgress) + Send>(
        &self,
        ip: &str,
        model: &str,
        package: scaleplex_drivers::digi::firmware::FirmwarePackage,
        skip_boot: bool,
        allow_hey: bool,
        mut on_progress: F,
    ) -> Result<FlashOutcome, String> {
        let pkg_name = package.name.clone();
        let mut cb = move |p: scaleplex_drivers::digi::firmware::Progress| {
            let percent = if p.stage == "done" {
                100
            } else if p.total > 0 {
                ((p.sent * 100 / p.total) as i32).min(99)
            } else {
                0
            };
            on_progress(FirmwareProgress {
                kind: "digi_ftp".into(),
                percent,
                seq: 0,
                total: 0,
                file: p.file,
                sent: p.sent,
                size: p.total,
                stage: p.stage,
            });
        };
        let r = scaleplex_drivers::digi::firmware::flash(ip, model, &package, skip_boot, allow_hey, &mut cb).await;
        self.audit(
            "firmware.digi",
            None,
            &format!(
                "ip={ip} model={model} package={pkg_name} written={} failed={} ok={} {}",
                r.written, r.failed, r.ok, r.error
            ),
            r.ok,
        );
        Ok(FlashOutcome {
            ok: r.ok,
            error: r.error,
            elapsed_ms: 0,
            frames: 0,
            bytes: 0,
            version: String::new(),
            image_version: String::new(),
            written: r.written,
            failed: r.failed,
        })
    }

    // ---- 快照回滚 / PLU CSV 导入导出 ----

    /// 读取某个快照里的 PLU 列表。
    pub fn snapshot_items(&self, snapshot_id: i64) -> Result<Vec<PluItem>, String> {
        self.db(|c| dao::get_snapshot_items(c, snapshot_id))
    }

    /// 把某个快照里的 PLU 全部写回本地库（覆盖同号商品）。
    pub fn restore_snapshot(&self, snapshot_id: i64) -> Result<usize, String> {
        let items = self.db(|c| dao::get_snapshot_items(c, snapshot_id))?;
        if items.is_empty() {
            return Err("快照为空或不存在".into());
        }
        let now = now_ms();
        let n = self.db(|c| {
            let mut count = 0usize;
            for p in &items {
                dao::upsert_plu(c, p, now)?;
                count += 1;
            }
            Ok(count)
        })?;
        self.audit(
            "plu.restore_snapshot",
            None,
            &format!("snapshot={snapshot_id} count={n}"),
            true,
        );
        Ok(n)
    }

    /// 导出全部 PLU 为 CSV 文本（UTF-8 带 BOM，Excel 可直接打开）。
    pub fn export_plus_csv(&self) -> Result<String, String> {
        let plus = self.list_plus()?;
        let show = |minor: i64| scaleplex_core::minor_to_display(minor, 2);
        let esc = |v: &str| -> String {
            if v.contains(',') || v.contains('"') || v.contains('\n') {
                format!("\"{}\"", v.replace('"', "\"\""))
            } else {
                v.to_string()
            }
        };
        let mut out = String::from("\u{FEFF}pluNo,name,nameEn,weightFlag,unit,mainGroup,unitPriceYuan,costYuan,tare,usedByDate,shelfLifeUnit,eanCode,label1Format,label2Format,placeNo,taxRateNo,commodity,ingredient,specialMsg\r\n");
        for p in &plus {
            let commodity = p.commodity_lines.iter().map(|l| l.text.as_str()).collect::<Vec<_>>().join("|");
            let ingredient = p.ingredient_lines.iter().map(|l| l.text.as_str()).collect::<Vec<_>>().join("|");
            let special = p.special_msg_lines.iter().map(|l| l.text.as_str()).collect::<Vec<_>>().join("|");
            let row = [
                p.plu_no.to_string(),
                esc(&p.name),
                esc(&p.name_en),
                p.weight_flag.to_string(),
                p.unit.to_string(),
                p.main_group.to_string(),
                show(p.unit_price),
                show(p.cost),
                p.tare.to_string(),
                p.used_by_date.to_string(),
                p.shelf_life_unit.to_string(),
                esc(&p.ean_code),
                p.label1_format.to_string(),
                p.label2_format.to_string(),
                p.place_no.to_string(),
                p.tax_rate_no.to_string(),
                esc(&commodity),
                esc(&ingredient),
                esc(&special),
            ]
            .join(",");
            out.push_str(&row);
            out.push_str("\r\n");
        }
        Ok(out)
    }

    /// 从 CSV 文本导入 PLU（按 pluNo 覆盖/新增）；返回 (成功条数, 错误列表)。
    pub fn import_plus_csv(&self, text: &str) -> Result<(usize, Vec<String>), String> {
        let mut ok = 0usize;
        let mut errors: Vec<String> = Vec::new();
        let mut first = true;
        for (idx, raw) in text.lines().enumerate() {
            let line = raw.trim_start_matches('\u{FEFF}').trim_end_matches('\r');
            if line.trim().is_empty() {
                continue;
            }
            let cols = split_csv_line(line);
            if first {
                first = false;
                if cols.first().map(|c| c.trim().eq_ignore_ascii_case("pluNo")).unwrap_or(false) {
                    continue;
                }
            }
            if cols.len() < 4 {
                errors.push(format!("第 {} 行列数不足", idx + 1));
                continue;
            }
            let get = |i: usize| cols.get(i).map(|s| s.trim().to_string()).unwrap_or_default();
            let num = |i: usize| -> i32 { get(i).parse().unwrap_or(0) };
            let plu_no: i32 = match get(0).parse() {
                Ok(v) if v > 0 => v,
                _ => {
                    errors.push(format!("第 {} 行 pluNo 非法：{}", idx + 1, get(0)));
                    continue;
                }
            };
            let split_lines = |s: &str| -> Vec<scaleplex_core::PluTextLine> {
                s.split('|')
                    .map(|t| t.trim())
                    .filter(|t| !t.is_empty())
                    .map(|t| scaleplex_core::PluTextLine { font_no: 0, text: t.to_string() })
                    .collect()
            };
            let p = PluItem {
                plu_no,
                name: get(1),
                name_en: get(2),
                weight_flag: num(3),
                unit: num(4),
                main_group: if num(5) == 0 { 997 } else { num(5) },
                unit_price: display_to_minor(&get(6), 2),
                cost: display_to_minor(&get(7), 2),
                tare: num(8),
                used_by_date: num(9),
                shelf_life_unit: num(10),
                ean_code: get(11),
                label1_format: num(12),
                label2_format: num(13),
                place_no: num(14),
                tax_rate_no: num(15),
                commodity_lines: split_lines(&get(16)),
                ingredient_lines: split_lines(&get(17)),
                special_msg_lines: split_lines(&get(18)),
                ..Default::default()
            };
            match self.save_plu(&p) {
                Ok(_) => ok += 1,
                Err(e) => errors.push(format!("第 {} 行（PLU {plu_no}）：{e}", idx + 1)),
            }
        }
        self.audit(
            "plu.import_csv",
            None,
            &format!("ok={ok} errors={}", errors.len()),
            errors.is_empty(),
        );
        Ok((ok, errors))
    }

    /// 把文本内容写到 `<data_dir>/exports/<file_name>`，返回完整路径。
    pub fn save_export_file(&self, file_name: &str, content: &str) -> Result<String, String> {
        let safe: String = file_name
            .chars()
            .map(|c| if c.is_ascii_alphanumeric() || c == '.' || c == '-' || c == '_' { c } else { '_' })
            .collect();
        let safe = if safe.is_empty() { "export.txt".to_string() } else { safe };
        let dir = self.data_dir.join("exports");
        std::fs::create_dir_all(&dir).map_err(|e| format!("创建导出目录失败：{e}"))?;
        let path = dir.join(safe);
        std::fs::write(&path, content.as_bytes()).map_err(|e| format!("写入失败：{e}"))?;
        Ok(path.display().to_string())
    }

    // ---- 抓包调试 ----

    pub async fn capture_start_udp(&self, port: u16) -> Result<capture::CaptureHandleInfo, String> {
        let r = self.capture.start_udp_listener(port).await;
        self.audit("capture.start_udp", None, &format!("port={port} {:?}", r.as_ref().map(|h| h.id)), r.is_ok());
        r
    }

    pub async fn capture_start_relay(
        &self,
        local_port: u16,
        target_ip: String,
        target_port: u16,
    ) -> Result<capture::CaptureHandleInfo, String> {
        let r = self
            .capture
            .start_tcp_relay(local_port, target_ip.clone(), target_port)
            .await;
        self.audit(
            "capture.start_relay",
            None,
            &format!("local={local_port} target={target_ip}:{target_port} {:?}", r.as_ref().map(|h| h.id)),
            r.is_ok(),
        );
        r
    }

    pub fn capture_stop(&self, id: i64) -> bool {
        self.capture.stop(id)
    }

    pub fn capture_active(&self) -> Vec<capture::CaptureHandleInfo> {
        self.capture.active_list()
    }

    pub fn capture_frames(&self, since_id: i64) -> Vec<capture::CapturedFrame> {
        self.capture.frames_since(since_id)
    }

    pub fn capture_clear(&self) {
        self.capture.clear();
    }

    // ---- 自动识别品牌 / 网段扫描 ----

    pub async fn detect_device(&self, ip: &str) -> Option<DetectedDevice> {
        let r = detect_brand_at(ip).await;
        self.audit(
            "device.detect",
            None,
            &format!(
                "ip={ip} -> {}",
                r.as_ref()
                    .map(|d| format!("{:?}/{} ({})", d.brand, d.model, d.detail))
                    .unwrap_or_else(|| "未识别".into())
            ),
            r.is_some(),
        );
        r
    }

    /// 网段扫描：`prefix` 如 `192.168.0`，`start..=end` 尾段范围。并发 16，只返回命中的。
    pub async fn scan_network(&self, prefix: &str, start: u32, end: u32) -> Vec<DetectedDevice> {
        let prefix = prefix.trim().trim_end_matches('.');
        let start = start.clamp(1, 254);
        let end = end.clamp(1, 254);
        let mut ips: Vec<String> = Vec::new();
        if start <= end {
            for i in start..=end {
                ips.push(format!("{prefix}.{i}"));
            }
        }
        let mut found: Vec<DetectedDevice> = Vec::new();
        for chunk in ips.chunks(16) {
            let mut set = tokio::task::JoinSet::new();
            for ip in chunk {
                let ip = ip.clone();
                set.spawn(async move { detect_brand_at(&ip).await });
            }
            while let Some(res) = set.join_next().await {
                if let Ok(Some(d)) = res {
                    found.push(d);
                }
            }
        }
        found.sort_by(|a, b| a.ip.cmp(&b.ip));
        self.audit(
            "device.scan",
            None,
            &format!("range={prefix}.{start}-{end} found={}", found.len()),
            true,
        );
        found
    }

    // ---- 标签模板 ----

    pub fn list_labels(&self) -> Result<Vec<scaleplex_core::LabelTemplate>, String> {
        self.db(dao::list_labels)
    }

    pub fn save_label(&self, t: &scaleplex_core::LabelTemplate) -> Result<i64, String> {
        if t.name.trim().is_empty() {
            return Err("模板名称不能为空".into());
        }
        let id = self.db(|c| dao::save_label(c, t))?;
        self.audit("label.save", None, &format!("id={id} name={} elements={}", t.name, t.elements.len()), true);
        Ok(id)
    }

    pub fn delete_label(&self, id: i64) -> Result<(), String> {
        let r = self.db(|c| dao::delete_label(c, id));
        self.audit("label.delete", None, &format!("id={id}"), r.is_ok());
        r
    }
}

/// 自动识别结果（可直接填入设备编辑框）。
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DetectedDevice {
    pub ip: String,
    pub brand: ScaleBrand,
    pub model: String,
    pub comm_type: scaleplex_core::CommType,
    pub port: u16,
    pub detail: String,
}

async fn tcp_open(ip: &str, port: u16) -> bool {
    tokio::time::timeout(
        std::time::Duration::from_millis(800),
        tokio::net::TcpStream::connect((ip, port)),
    )
    .await
    .map(|r| r.is_ok())
    .unwrap_or(false)
}

fn detected(
    ip: &str,
    brand: ScaleBrand,
    model: &str,
    comm: scaleplex_core::CommType,
    port: u16,
    detail: &str,
) -> DetectedDevice {
    DetectedDevice {
        ip: ip.to_string(),
        brand,
        model: model.to_string(),
        comm_type: comm,
        port,
        detail: detail.to_string(),
    }
}

/// 按指纹/协议握手自动识别某 IP 上的秤（顺序对齐旧 `ScaleAutoDetector`，从轻到重）。
pub async fn detect_brand_at(ip: &str) -> Option<DetectedDevice> {
    use scaleplex_core::CommType;
    let ip = ip.trim();
    let last: u32 = ip.rsplit('.').next()?.parse().ok()?;

    // 1 寺冈 ETP 族（SM-120）：FTP 21 可登录
    if tcp_open(ip, 21).await
        && scaleplex_drivers::digi::etp_ftp::check_online(ip, 21).await
    {
        return Some(detected(ip, ScaleBrand::Digi, "SM-120", CommType::Tcp, 21, "FTP 21 可登录（ETP 族）"));
    }
    // 2 寺冈 b 族：端口 = 2000 + IP 尾段可连
    let b_port = (2000 + last) as u16;
    if tcp_open(ip, b_port).await {
        return Some(detected(
            ip,
            ScaleBrand::Digi,
            "SM-110N",
            CommType::Tcp,
            b_port,
            &format!("b 族端口 {b_port} 可连（SMScaleAPI）"),
        ));
    }
    // 3 佰伦斯 BLS：UDP 5002 握手（必须在大华 4001 之前：BLS 秤也开 4001）
    if scaleplex_drivers::bailunsi::probe(ip, 5002, 700).await {
        return Some(detected(ip, ScaleBrand::Bailunsi, "TLB150A", CommType::Udp, 5002, "BLS 握手帧 19B ACK"));
    }
    // 4 友声：TCP 33581 TXT 握手
    if tcp_open(ip, 33581).await {
        if let Ok(s) = scaleplex_drivers::yousheng::YsSession::open(ip, 33581).await {
            let model = s.info.model.clone();
            drop(s);
            return Some(detected(
                ip,
                ScaleBrand::Yousheng,
                if model.is_empty() { "" } else { &model },
                CommType::Tcp,
                33581,
                "TXT UPL INF 握手成功",
            ));
        }
    }
    // 5 大华：TCP 4001
    if tcp_open(ip, 4001).await {
        return Some(detected(ip, ScaleBrand::Dahua, "", CommType::Tcp, 4001, "TCP 4001 可连（TMA_07）"));
    }
    // 6 托利多：3001 应用层探测
    if tcp_open(ip, 3001).await {
        let p = scaleplex_drivers::mettler::probe::probe(ip, 800, 600).await;
        if p.alive {
            return Some(detected(ip, ScaleBrand::MettlerToledo, "bCom", CommType::Tcp, 3001, &p.detail));
        }
    }
    // 7 顶尖：AclasSDK 探测（已释放工具链时）
    if tcp_open(ip, 5002).await {
        if let Some(drv) = scaleplex_drivers::driver_for(ScaleBrand::Dingtop) {
            let mut dev = scaleplex_core::ScaleDevice {
                ip: ip.to_string(),
                brand: ScaleBrand::Dingtop,
                port: 5002,
                ..Default::default()
            };
            dev.comm_type = CommType::Tcp;
            if let Ok(Ok(st)) = tokio::time::timeout(
                std::time::Duration::from_millis(12_000),
                drv.status(&dev),
            )
            .await
            {
                if st.online {
                    return Some(detected(ip, ScaleBrand::Dingtop, &st.model, CommType::Tcp, 5002, "AclasSDK GetDevicesInfo"));
                }
            }
        }
    }
    // 8 凯士：TCP 20304
    if tcp_open(ip, 20304).await {
        return Some(detected(ip, ScaleBrand::Cas, "CL5200", CommType::Tcp, 20304, "TCP 20304 端口指纹"));
    }
    // 9 容大：TCP 9100/25/110/143 端口组指纹
    for p in [9100u16, 25, 110, 143] {
        if tcp_open(ip, p).await {
            return Some(detected(ip, ScaleBrand::Rongta, "RLS1000", CommType::Udp, 5001, &format!("TCP {p} 端口指纹（容大）")));
        }
    }
    // 10 辉宏：UDP 1111 状态帧
    if let Some(drv) = scaleplex_drivers::driver_for(ScaleBrand::Hihong) {
        let mut dev = scaleplex_core::ScaleDevice {
            ip: ip.to_string(),
            brand: ScaleBrand::Hihong,
            port: 1111,
            ..Default::default()
        };
        dev.comm_type = CommType::Udp;
        if let Ok(Ok(st)) = tokio::time::timeout(
            std::time::Duration::from_millis(4_000),
            drv.status(&dev),
        )
        .await
        {
            if st.online {
                return Some(detected(ip, ScaleBrand::Hihong, "", CommType::Udp, 1111, "UDP 1111 状态帧 ACK"));
            }
        }
    }
    // 11 寺冈 8442 族：TWS.exe RDR（工具链已释放时）
    if scaleplex_drivers::digi::tools_bridge::is_configured()
        && scaleplex_drivers::digi::tools_bridge::check_online(ip, 1).await
    {
        return Some(detected(ip, ScaleBrand::Digi, "SM-100", CommType::Tcp, 1, "TWS RDR 25 探测"));
    }
    None
}


#[cfg(test)]
mod tests {
    use super::*;

    fn temp_service(tag: &str) -> (AppService, PathBuf) {
        let dir = std::env::temp_dir().join(format!(
            "scaleplex-svc-{tag}-{}-{}",
            std::process::id(),
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or(0)
        ));
        std::fs::create_dir_all(&dir).unwrap();
        let svc = AppService::new(&dir.join("scaleplex.db")).unwrap();
        (svc, dir)
    }

    #[test]
    fn csv_export_import_and_snapshot_restore() {
        let (svc, dir) = temp_service("csv");
        svc.save_plu(&PluItem {
            plu_no: 7,
            name: "苹果,红富士".into(),
            name_en: "apple".into(),
            unit_price: 1990,
            cost: 1200,
            main_group: 3,
            ean_code: "6901".into(),
            used_by_date: 5,
            commodity_lines: vec![scaleplex_core::PluTextLine { font_no: 15, text: "鲜甜".into() }],
            ..Default::default()
        })
        .unwrap();
        let csv = svc.export_plus_csv().unwrap();
        assert!(csv.contains("pluNo,name"), "应含表头");
        assert!(csv.contains("\"苹果,红富士\""), "含逗号品名应被引号包裹：{csv}");
        assert!(csv.contains("19.90"), "价格显示为元：{csv}");

        // 保存快照后改库，再恢复
        let items = svc.list_plus().unwrap();
        let snap = svc.save_snapshot(1, "test", &items).unwrap();
        svc.save_plu(&PluItem { plu_no: 7, name: "改名".into(), ..Default::default() }).unwrap();
        let n = svc.restore_snapshot(snap).unwrap();
        assert_eq!(1, n);
        let back = svc.list_plus().unwrap();
        assert_eq!("苹果,红富士", back[0].name);
        assert_eq!(1990, back[0].unit_price);

        // 清空后做 CSV 导入往返
        svc.delete_plu(7).unwrap();
        let (ok, errs) = svc.import_plus_csv(&csv).unwrap();
        assert_eq!(1, ok, "{errs:?}");
        assert!(errs.is_empty());
        let p = &svc.list_plus().unwrap()[0];
        assert_eq!(7, p.plu_no);
        assert_eq!("苹果,红富士", p.name);
        assert_eq!(1990, p.unit_price);
        assert_eq!(1200, p.cost);
        assert_eq!(3, p.main_group);
        assert_eq!("鲜甜", p.commodity_lines[0].text);

        // 非法行不致命
        let (ok2, errs2) = svc
            .import_plus_csv("pluNo,name\nabc,bad\n8,香蕉,,0,0,1,5.00,0,0,0,0,6902,0,0,0,0,,,\n")
            .unwrap();
        assert_eq!(1, ok2);
        assert_eq!(1, errs2.len());

        let path = svc.save_export_file("../a/b.csv", "x").unwrap();
        assert!(path.contains("exports"), "{path}");
        let _ = std::fs::remove_dir_all(&dir);
    }
}
