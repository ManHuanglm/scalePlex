//! Tauri v2 命令层：把 `scaleplex-service` 暴露给前端（React）。
//!
//! 所有命令返回 `Result<T, String>`，前端以 `invoke` 调用，错误直接显示在界面。

use scaleplex_core::{PluItem, ScaleBrand, ScaleDevice, ScaleStatus, TradeRecord};
use scaleplex_db::dao::{LogEntry, SnapshotMeta};
use scaleplex_service::capture::{CaptureHandleInfo, CapturedFrame};
use scaleplex_service::{AppService, DetectedDevice, DeviceDownloadResult, FirmwareProgress, FlashOutcome, UploadResult};
use serde::Serialize;
use tauri::{Emitter, State};

pub struct AppState {
    pub svc: AppService,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct AppInfo {
    name: &'static str,
    version: &'static str,
    data_dir: String,
    migrated_brands: Vec<String>,
}

// ---- 基础信息 ----

#[tauri::command]
fn app_info(state: State<'_, AppState>) -> AppInfo {
    AppInfo {
        name: "ScalePlex",
        version: env!("CARGO_PKG_VERSION"),
        data_dir: state.svc.data_dir().display().to_string(),
        migrated_brands: scaleplex_drivers::supported_brands()
            .into_iter()
            .map(|b| b.id().to_string())
            .collect(),
    }
}

#[tauri::command]
fn supported_brands() -> Vec<serde_json::Value> {
    ScaleBrand::ALL
        .iter()
        .map(|b| {
            serde_json::json!({
                "id": b.id(),
                "name": b.display_name(),
                "defaultPort": b.default_port(),
                "models": b.models(),
                "driverReady": scaleplex_drivers::driver_for(*b).is_some(),
            })
        })
        .collect()
}

// ---- 设备 ----

#[tauri::command]
fn list_devices(state: State<'_, AppState>) -> Result<Vec<ScaleDevice>, String> {
    state.svc.list_devices()
}

#[tauri::command]
fn save_device(state: State<'_, AppState>, device: ScaleDevice) -> Result<ScaleDevice, String> {
    state.svc.save_device(&device)
}

#[tauri::command]
fn delete_device(state: State<'_, AppState>, id: i64) -> Result<(), String> {
    state.svc.delete_device(id)
}

#[tauri::command]
async fn check_device(state: State<'_, AppState>, id: i64) -> Result<ScaleStatus, String> {
    state.svc.check_device(id).await
}

// ---- PLU ----

#[tauri::command]
fn list_plus(state: State<'_, AppState>) -> Result<Vec<PluItem>, String> {
    state.svc.list_plus()
}

#[tauri::command]
fn save_plu(state: State<'_, AppState>, plu: PluItem) -> Result<i64, String> {
    state.svc.save_plu(&plu)
}

#[tauri::command]
fn delete_plu(state: State<'_, AppState>, plu_no: i32) -> Result<(), String> {
    state.svc.delete_plu(plu_no)
}

// ---- 业务操作 ----

#[tauri::command]
async fn download_plus(
    state: State<'_, AppState>,
    device_ids: Vec<i64>,
    plu_nos: Option<Vec<i32>>,
) -> Result<Vec<DeviceDownloadResult>, String> {
    state
        .svc
        .download_plus(&device_ids, plu_nos.as_deref())
        .await
}

#[tauri::command]
async fn upload_plu(state: State<'_, AppState>, device_id: i64) -> Result<UploadResult, String> {
    state.svc.upload_plu(device_id).await
}

#[tauri::command]
async fn sync_time(state: State<'_, AppState>, device_id: i64) -> Result<(), String> {
    state.svc.sync_time(device_id).await
}

#[tauri::command]
async fn read_trades(state: State<'_, AppState>, device_id: i64) -> Result<Vec<TradeRecord>, String> {
    state.svc.read_trades(device_id).await
}

#[tauri::command]
fn list_trades(
    state: State<'_, AppState>,
    device_id: Option<i64>,
    limit: Option<u32>,
) -> Result<Vec<TradeRecord>, String> {
    state.svc.list_trades(device_id, limit.unwrap_or(500) as usize)
}

// ---- 运维 ----

#[tauri::command]
fn list_logs(state: State<'_, AppState>, limit: Option<u32>) -> Result<Vec<LogEntry>, String> {
    state.svc.list_logs(limit.unwrap_or(200) as usize)
}

#[tauri::command]
fn list_snapshots(state: State<'_, AppState>, device_id: Option<i64>) -> Result<Vec<SnapshotMeta>, String> {
    state.svc.list_snapshots(device_id)
}

#[tauri::command]
fn save_snapshot(state: State<'_, AppState>, device_id: i64, reason: String, plus: Vec<PluItem>) -> Result<i64, String> {
    state.svc.save_snapshot(device_id, &reason, &plus)
}


// ---- 固件刷写 ----

#[tauri::command]
async fn flash_mettler_udp(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
    ip: String,
    port: u16,
    file_path: String,
) -> Result<FlashOutcome, String> {
    let app2 = app.clone();
    state
        .svc
        .flash_mettler_udp(&ip, port, &file_path, move |p: FirmwareProgress| {
            let _ = app2.emit("flash-progress", &p);
        })
        .await
}

#[tauri::command]
async fn flash_mettler_arts(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
    ip: String,
    port: u16,
    file_path: String,
    verify_version: bool,
) -> Result<FlashOutcome, String> {
    let app2 = app.clone();
    state
        .svc
        .flash_mettler_arts(&ip, port, &file_path, verify_version, move |p: FirmwareProgress| {
            let _ = app2.emit("flash-progress", &p);
        })
        .await
}

#[tauri::command]
async fn mettler_arts_modules(
    state: State<'_, AppState>,
    ip: String,
    port: u16,
) -> Result<scaleplex_drivers::mettler::arts::Modules, String> {
    state.svc.mettler_arts_modules(&ip, port).await
}

#[tauri::command]
async fn mettler_udp_probe(
    state: State<'_, AppState>,
    ip: String,
    port: u16,
) -> Result<String, String> {
    state.svc.mettler_udp_probe(&ip, port).await
}

#[tauri::command]
fn digi_firmware_groups(state: State<'_, AppState>, root: String) -> Vec<String> {
    state.svc.digi_firmware_groups(&root)
}

#[tauri::command]
fn digi_firmware_packages(
    state: State<'_, AppState>,
    root: String,
) -> Vec<scaleplex_drivers::digi::firmware::FirmwarePackage> {
    state.svc.digi_firmware_packages(&root)
}

#[tauri::command]
fn digi_firmware_package(
    state: State<'_, AppState>,
    path: String,
) -> Result<scaleplex_drivers::digi::firmware::FirmwarePackage, String> {
    state.svc.digi_firmware_package(&path)
}

#[tauri::command]
async fn digi_firmware_probe(
    state: State<'_, AppState>,
    ip: String,
    model: String,
) -> Result<String, String> {
    state.svc.digi_firmware_probe(&ip, &model).await
}

#[tauri::command]
async fn flash_digi(
    app: tauri::AppHandle,
    state: State<'_, AppState>,
    ip: String,
    model: String,
    package: scaleplex_drivers::digi::firmware::FirmwarePackage,
    skip_boot: bool,
    allow_hey: bool,
) -> Result<FlashOutcome, String> {
    let app2 = app.clone();
    state
        .svc
        .flash_digi(&ip, &model, package, skip_boot, allow_hey, move |p: FirmwareProgress| {
            let _ = app2.emit("flash-progress", &p);
        })
        .await
}

// ---- 快照 / 导入导出 ----

#[tauri::command]
fn restore_snapshot(state: State<'_, AppState>, id: i64) -> Result<usize, String> {
    state.svc.restore_snapshot(id)
}

#[tauri::command]
fn snapshot_items(state: State<'_, AppState>, id: i64) -> Result<Vec<PluItem>, String> {
    state.svc.snapshot_items(id)
}

#[tauri::command]
fn export_plus_csv(state: State<'_, AppState>) -> Result<String, String> {
    state.svc.export_plus_csv()
}

#[tauri::command]
fn import_plus_csv(state: State<'_, AppState>, text: String) -> Result<serde_json::Value, String> {
    let (ok, errors) = state.svc.import_plus_csv(&text)?;
    Ok(serde_json::json!({ "ok": ok, "errors": errors }))
}

#[tauri::command]
fn save_export_file(
    state: State<'_, AppState>,
    file_name: String,
    content: String,
) -> Result<String, String> {
    state.svc.save_export_file(&file_name, &content)
}


// ---- 品牌自动识别 / 网段扫描 ----

#[tauri::command]
async fn detect_device(
    state: State<'_, AppState>,
    ip: String,
) -> Result<Option<DetectedDevice>, String> {
    Ok(state.svc.detect_device(&ip).await)
}

#[tauri::command]
async fn scan_network(
    state: State<'_, AppState>,
    prefix: String,
    start: u32,
    end: u32,
) -> Result<Vec<DetectedDevice>, String> {
    Ok(state.svc.scan_network(&prefix, start, end).await)
}

// ---- 抓包调试 ----

#[tauri::command]
async fn capture_start_udp(
    state: State<'_, AppState>,
    port: u16,
) -> Result<CaptureHandleInfo, String> {
    state.svc.capture_start_udp(port).await
}

#[tauri::command]
async fn capture_start_relay(
    state: State<'_, AppState>,
    local_port: u16,
    target_ip: String,
    target_port: u16,
) -> Result<CaptureHandleInfo, String> {
    state
        .svc
        .capture_start_relay(local_port, target_ip, target_port)
        .await
}

#[tauri::command]
fn capture_stop(state: State<'_, AppState>, id: i64) -> bool {
    state.svc.capture_stop(id)
}

#[tauri::command]
fn capture_active(state: State<'_, AppState>) -> Vec<CaptureHandleInfo> {
    state.svc.capture_active()
}

#[tauri::command]
fn capture_frames(state: State<'_, AppState>, since_id: i64) -> Vec<CapturedFrame> {
    state.svc.capture_frames(since_id)
}

#[tauri::command]
fn capture_clear(state: State<'_, AppState>) {
    state.svc.capture_clear();
}


#[tauri::command]
fn list_label_templates(
    state: State<'_, AppState>,
) -> Result<Vec<scaleplex_core::LabelTemplate>, String> {
    state.svc.list_labels()
}

#[tauri::command]
fn save_label_template(
    state: State<'_, AppState>,
    template: scaleplex_core::LabelTemplate,
) -> Result<i64, String> {
    state.svc.save_label(&template)
}

#[tauri::command]
fn delete_label_template(state: State<'_, AppState>, id: i64) -> Result<(), String> {
    state.svc.delete_label(id)
}

/// 数据目录：Windows 固定 `%LOCALAPPDATA%\ScalePlex`（便于现场找到与备份），
/// 非 Windows 退回 Tauri 的 `app_data_dir` / 当前目录。
fn resolve_data_dir() -> std::path::PathBuf {
    if let Some(local) = std::env::var_os("LOCALAPPDATA") {
        return std::path::PathBuf::from(local).join("ScalePlex");
    }
    if let Some(home) = std::env::var_os("HOME") {
        return std::path::PathBuf::from(home).join(".scaleplex");
    }
    std::path::PathBuf::from("data")
}

pub fn run() {
    let dir = resolve_data_dir();
    std::fs::create_dir_all(&dir).ok();
    let db = dir.join("scaleplex.db");
    // 启动诊断（写到临时目录，现场排查用；也打印到 stderr）
    let boot_note = format!("data_dir={}\ndb={}\n", dir.display(), db.display());
    eprintln!("[ScalePlex] {boot_note}");
    let _ = std::fs::write(std::env::temp_dir().join("scaleplex-tauri-boot.log"), &boot_note);

    // 释放全部品牌内置工具链（mettler/digi/aclas/cas/rongta/bailunsi → <data_dir>/tools/<brand>）
    scaleplex_drivers::tools::deploy_all(&dir);
    let tools_root = dir.join("tools");
    eprintln!("[ScalePlex] tools dir = {}", tools_root.display());

    let svc = match AppService::new(&db) {
        Ok(s) => s,
        Err(e) => {
            let msg = format!("初始化数据库失败（{}）: {e}", db.display());
            eprintln!("[ScalePlex] {msg}");
            let _ = std::fs::write(
                std::env::temp_dir().join("scaleplex-tauri-boot.log"),
                format!("{boot_note}ERROR: {msg}\n"),
            );
            panic!("{msg}");
        }
    };

    tauri::Builder::default()
        .manage(AppState { svc })
        .invoke_handler(tauri::generate_handler![
            app_info,
            supported_brands,
            list_devices,
            save_device,
            delete_device,
            check_device,
            list_plus,
            save_plu,
            delete_plu,
            download_plus,
            upload_plu,
            sync_time,
            read_trades,
            list_trades,
            list_logs,
            list_snapshots,
            save_snapshot,
            flash_mettler_udp,
            flash_mettler_arts,
            mettler_arts_modules,
            mettler_udp_probe,
            digi_firmware_groups,
            digi_firmware_packages,
            digi_firmware_package,
            digi_firmware_probe,
            flash_digi,
            restore_snapshot,
            snapshot_items,
            export_plus_csv,
            import_plus_csv,
            save_export_file,
            detect_device,
            scan_network,
            capture_start_udp,
            capture_start_relay,
            capture_stop,
            capture_active,
            capture_frames,
            capture_clear,
            list_label_templates,
            save_label_template,
            delete_label_template,
        ])
        .run(tauri::generate_context!())
        .expect("error while running ScalePlex");
}
