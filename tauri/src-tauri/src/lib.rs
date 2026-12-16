//! Tauri v2 命令层：把 `scaleplex-service` 暴露给前端（React）。
//!
//! 所有命令返回 `Result<T, String>`，前端以 `invoke` 调用，错误直接显示在界面。

use scaleplex_core::{PluItem, ScaleBrand, ScaleDevice, ScaleStatus, TradeRecord};
use scaleplex_db::dao::{LogEntry, SnapshotMeta};
use scaleplex_service::{AppService, DeviceDownloadResult, UploadResult};
use serde::Serialize;
use tauri::State;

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

    // 释放内置托利多工具链（MTScaleAPI.dll 等 → <data_dir>/tools/mettler）
    let tools_dir = scaleplex_drivers::mettler::bridge::deploy_tools(&dir);
    eprintln!("[ScalePlex] mettler tools dir = {}", tools_dir.display());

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
        ])
        .run(tauri::generate_context!())
        .expect("error while running ScalePlex");
}
