//! 托利多（Mettler Toledo）驱动：基于 MTScaleAPI.dll 无服务直连（对齐 Kotlin `MettlerToledoDriver`）。
//!
//! 支持：在线检测（ARTS/端口探测）、商品下发（Delete + Update [+ Preset]）、回读校验、
//! 商品回收（ReadAll，失败退化为按 PLU 分块 Read）、时间同步（DeviceTime Update）。
//! 流水回收依赖 MTScaleKey 服务（ReceiveTrade 推送 → TCP 2305），直连模式不支持。

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::OnceLock;
use std::time::Duration;

use async_trait::async_trait;
use scaleplex_core::{BatchError, BatchResult, PluItem, ScaleBrand, ScaleDevice, ScaleStatus, TradeRecord};

use super::{probe, xml};
use crate::{DriverError, ScaleDriver};

/// MTScaleAPI 任务互斥（多台秤并发调用 DLL 会互相冲突）。
static TASK_LOCK: OnceLock<tokio::sync::Mutex<()>> = OnceLock::new();

fn task_lock() -> &'static tokio::sync::Mutex<()> {
    TASK_LOCK.get_or_init(|| tokio::sync::Mutex::new(()))
}

const TASK_TIMEOUT_MS: u64 = 180_000;

pub struct MettlerToledoDriver;

fn port_of(device: &ScaleDevice) -> u16 {
    if device.port == 0 || (device.port == 1111) {
        3001
    } else {
        device.port
    }
}

fn device_list(device: &ScaleDevice) -> String {
    let devs = [xml::DeviceRef {
        id: device.id,
        ip: device.ip.trim(),
        port: port_of(device),
        model: &device.model,
    }];
    xml::build_device_list_xml(&devs, &[(device.id, "Commands.xml")], 2)
}

/// 在结果目录里找回收数据 XML：优先 TaskResult 的 `<DataFile>`，否则扫描含 `<Item>` 的 xml。
fn locate_data_xml(out_dir: &Path, result_text: &str) -> Option<String> {
    if let Some(name) = xml::first_command_data_file(result_text) {
        if name.ends_with(".xml") {
            if let Ok(t) = std::fs::read_to_string(out_dir.join(&name)) {
                if !t.trim().is_empty() {
                    return Some(t);
                }
            }
        }
    }
    let rd = std::fs::read_dir(out_dir).ok()?;
    for e in rd.flatten() {
        let p = e.path();
        let name = p.file_name().and_then(|n| n.to_str()).unwrap_or("");
        if name == "TaskResult.xml" || !name.ends_with(".xml") {
            continue;
        }
        if let Ok(t) = std::fs::read_to_string(&p) {
            if t.contains("<Item>") {
                return Some(t);
            }
        }
    }
    None
}

impl MettlerToledoDriver {
    /// 写任务文件 → 调 DLL 执行 → 解析 TaskResult。返回按设备结果的映射与结果文件路径。
    async fn execute_files(
        files: Vec<(String, String)>,
    ) -> Result<(HashMap<i64, xml::MtScaleResult>, PathBuf), DriverError> {
        let _guard = task_lock().lock().await;
        let task_id = files
            .iter()
            .find(|(n, _)| n == "Task.xml")
            .and_then(|(_, c)| xml::tag_text(c, "TaskID"))
            .unwrap_or_else(xml::new_task_id);
        let task_dir = std::env::temp_dir().join(format!("scaleplex-mt{task_id}"));
        std::fs::create_dir_all(&task_dir).map_err(|e| DriverError::Io(e.to_string()))?;
        for (name, content) in &files {
            std::fs::write(task_dir.join(name), content.as_bytes())
                .map_err(|e| DriverError::Io(format!("写 {name} 失败: {e}")))?;
        }
        let dir = task_dir.clone();
        let tid = task_id.clone();
        let res = tokio::task::spawn_blocking(move || super::bridge::execute_task(&dir, &tid, TASK_TIMEOUT_MS))
            .await
            .map_err(|e| DriverError::Io(format!("bridge 线程异常: {e}")))?
            .map_err(DriverError::Protocol)?;
        let text = std::fs::read_to_string(&res).map_err(|e| DriverError::Io(e.to_string()))?;
        Ok((xml::parse_task_result_xml(&text), res))
    }

    /// ReadAll 一次取全部商品。
    async fn read_all_items(&self, device: &ScaleDevice) -> Result<Vec<PluItem>, DriverError> {
        let task_id = xml::new_task_id();
        let files = vec![
            ("DeviceList.xml".into(), device_list(device)),
            (
                "Commands.xml".into(),
                xml::build_commands_xml(&[xml::MtCommand::new(xml::CMD_ITEM, "ReadAll", None)]),
            ),
            (
                "Task.xml".into(),
                xml::build_task_xml(&task_id, xml::TASK_TYPE_DOWNLOAD, "DeviceList.xml"),
            ),
        ];
        let (results, result_path) = Self::execute_files(files).await?;
        let r = xml::result_for_device(&results, device.id, 1);
        if r.failed > 0 {
            let msg = r.errors.first().map(|e| e.message.clone()).unwrap_or_default();
            return Err(DriverError::Protocol(format!("回收 PLU 失败: {msg}")));
        }
        let result_text = std::fs::read_to_string(&result_path).unwrap_or_default();
        let out_dir = result_path.parent().map(Path::to_path_buf).unwrap_or_default();
        let data = locate_data_xml(&out_dir, &result_text)
            .ok_or_else(|| DriverError::Protocol("回收结果缺少数据文件".into()))?;
        Ok(xml::parse_item_data_xml(&data))
    }

    /// 读指定 PLU 区间（一次任务多条 Item Read）。
    async fn read_items(&self, device: &ScaleDevice, start: i32, end: i32) -> Result<Vec<PluItem>, DriverError> {
        let task_id = xml::new_task_id();
        let files = vec![
            ("DeviceList.xml".into(), device_list(device)),
            (
                "Commands.xml".into(),
                xml::build_commands_xml(&[xml::MtCommand::new(
                    xml::CMD_ITEM,
                    "Read",
                    Some("Data_Item.xml"),
                )]),
            ),
            ("Data_Item.xml".into(), xml::build_read_data_xml(start..=end)),
            (
                "Task.xml".into(),
                xml::build_task_xml(&task_id, xml::TASK_TYPE_DOWNLOAD, "DeviceList.xml"),
            ),
        ];
        let (_results, result_path) = Self::execute_files(files).await?;
        let out_dir = result_path.parent().map(Path::to_path_buf).unwrap_or_default();
        let out = std::fs::read_to_string(out_dir.join("Data_Item.xml"))
            .ok()
            .filter(|t| t.contains("<Item>"))
            .or_else(|| locate_data_xml(&out_dir, ""));
        Ok(out.map(|t| xml::parse_item_data_xml(&t)).unwrap_or_default())
    }

    /// ReadAll 不可用时的分块 Read：默认扫 1..500（每块 60 个号），可用环境变量调大。
    async fn read_items_by_range(&self, device: &ScaleDevice) -> Vec<PluItem> {
        let max = std::env::var("SCALEPLEX_MT_PLU_SCAN_MAX")
            .ok()
            .and_then(|s| s.parse::<i32>().ok())
            .unwrap_or(500)
            .clamp(1, 9999);
        let chunk = 60;
        let mut found = Vec::new();
        let mut start = 1;
        while start <= max {
            let end = (start + chunk - 1).min(max);
            if let Ok(v) = self.read_items(device, start, end).await {
                found.extend(v);
            }
            start += chunk;
        }
        found
    }

    /// 回读校验：ReadAll 取回全量后比对 PLU 是否存在且单价一致；新建 PLU 价格延迟可见 → 轮询 3 次。
    async fn verify_landed(&self, device: &ScaleDevice, plus: &[PluItem]) -> Vec<i32> {
        let expect: HashMap<i32, i64> = plus.iter().map(|p| (p.plu_no, p.unit_price)).collect();
        if expect.is_empty() {
            return vec![];
        }
        let mut missing = self.diff_landed(device, &expect).await;
        let mut attempt = 0;
        while !missing.is_empty() && attempt < 3 {
            attempt += 1;
            tokio::time::sleep(Duration::from_millis(2000)).await;
            let pending: HashMap<i32, i64> = expect
                .iter()
                .filter(|(no, _)| missing.contains(no))
                .map(|(k, v)| (*k, *v))
                .collect();
            missing = self.diff_landed(device, &pending).await;
        }
        missing
    }

    async fn diff_landed(&self, device: &ScaleDevice, expect: &HashMap<i32, i64>) -> Vec<i32> {
        if expect.is_empty() {
            return vec![];
        }
        let mut all = self.read_all_items(device).await.unwrap_or_default();
        if all.is_empty() {
            // ReadAll 失败退化为分块 Read（与 Kotlin verifyLanded → diffLanded 的回退一致）
            all = self.read_items_by_range(device).await;
        }
        let found: HashMap<i32, i64> = all.into_iter().map(|p| (p.plu_no, p.unit_price)).collect();
        let mut out: Vec<i32> = expect
            .iter()
            .filter(|(no, price)| match found.get(no) {
                None => true,
                Some(actual) => **price > 0 && actual != *price,
            })
            .map(|(no, _)| *no)
            .collect();
        out.sort();
        out
    }
}

#[async_trait]
impl ScaleDriver for MettlerToledoDriver {
    fn brand(&self) -> ScaleBrand {
        ScaleBrand::MettlerToledo
    }

    async fn status(&self, device: &ScaleDevice) -> Result<ScaleStatus, DriverError> {
        let ct = if device.connect_timeout > 0 { device.connect_timeout as u64 } else { 3000 };
        let rt = if device.read_timeout > 0 { device.read_timeout as u64 } else { 2000 };
        let p = probe::probe(&device.ip, ct, rt).await;
        Ok(ScaleStatus {
            online: p.alive,
            model: if device.model.trim().is_empty() {
                "Mettler Toledo".into()
            } else {
                device.model.clone()
            },
            channel: p.protocol.to_string(),
            channel_detail: p.detail,
            version: String::new(),
        })
    }

    async fn download_batch(
        &self,
        device: &ScaleDevice,
        plus: &[PluItem],
    ) -> Result<BatchResult, DriverError> {
        let task_id = xml::new_task_id();
        let mut files: Vec<(String, String)> = Vec::new();
        files.push(("Data_Item.xml".into(), xml::build_item_data_xml(plus, 2, "zho", "CNY")));
        files.push(("Data_Delete.xml".into(), xml::build_delete_data_xml(plus)));
        let mut commands = vec![
            // 先 Delete 再 Update：覆盖已有 PLU 的正确写法（ClearData 绝不能置 true，
            // 它会清空整张 PLU 表 —— 2026-11-30 真机误清 976 条事故）
            xml::MtCommand::new(xml::CMD_ITEM, "Delete", Some("Data_Delete.xml")),
            xml::MtCommand::new(xml::CMD_ITEM, "Update", Some("Data_Item.xml")),
        ];
        if plus.iter().any(|p| p.hot_key > 0) {
            files.push(("Data_Preset.xml".into(), xml::build_preset_data_xml(plus)));
            commands.push(xml::MtCommand::new(xml::CMD_PRESET, "Update", Some("Data_Preset.xml")));
        }
        files.push(("Commands.xml".into(), xml::build_commands_xml(&commands)));
        files.push(("DeviceList.xml".into(), device_list(device)));
        files.push((
            "Task.xml".into(),
            xml::build_task_xml(&task_id, xml::TASK_TYPE_DOWNLOAD, "DeviceList.xml"),
        ));

        let (results, _) = Self::execute_files(files).await?;
        let base = xml::result_for_device(&results, device.id, plus.len());
        if base.failed > 0 {
            return Ok(base);
        }
        // 任务返回 Succeeded 只代表秤收到：真机新建 PLU 的价格要 1~2s 才可见，必须回读确认
        let missing = self.verify_landed(device, plus).await;
        if missing.is_empty() {
            Ok(base)
        } else {
            Ok(BatchResult {
                total: plus.len(),
                success: plus.len().saturating_sub(missing.len()),
                failed: missing.len(),
                errors: missing
                    .iter()
                    .take(20)
                    .map(|no| BatchError {
                        device_id: device.id,
                        plu_no: Some(*no),
                        message: "下发后回读未命中（秤端未落盘）".into(),
                    })
                    .collect(),
            })
        }
    }

    async fn upload_plu(&self, device: &ScaleDevice) -> Result<Vec<PluItem>, DriverError> {
        let all = self.read_all_items(device).await.unwrap_or_default();
        if !all.is_empty() {
            return Ok(all);
        }
        Ok(self.read_items_by_range(device).await)
    }

    async fn read_trade_log(&self, _device: &ScaleDevice) -> Result<Vec<TradeRecord>, DriverError> {
        Err(DriverError::Unsupported(
            "托利多流水为秤端主动推送（ReceiveTrade → TCP 2305），需 MTScaleKey 服务与数据库配置；\
             直连模式不支持（商品下发/回收/删除/校时可用）"
                .into(),
        ))
    }

    async fn sync_time(&self, device: &ScaleDevice) -> Result<(), DriverError> {
        let task_id = xml::new_task_id();
        let files = vec![
            ("DeviceList.xml".into(), device_list(device)),
            (
                "Commands.xml".into(),
                xml::build_commands_xml(&[xml::MtCommand::new(
                    xml::CMD_DEVICE_TIME,
                    "Update",
                    Some("Data_Time.xml"),
                )]),
            ),
            ("Data_Time.xml".into(), xml::build_device_time_data_xml(chrono::Local::now())),
            (
                "Task.xml".into(),
                xml::build_task_xml(&task_id, xml::TASK_TYPE_DOWNLOAD, "DeviceList.xml"),
            ),
        ];
        let (results, _) = Self::execute_files(files).await?;
        let r = xml::result_for_device(&results, device.id, 1);
        if r.failed > 0 {
            let msg = r.errors.first().map(|e| e.message.clone()).unwrap_or_default();
            return Err(DriverError::Protocol(format!("时间同步失败: {msg}")));
        }
        Ok(())
    }
}

/// 读秤实时时钟（DeviceTime Read；真机 .231 bComS 校准）。给 UI「读时间」/测试用。
pub async fn read_time(device: &ScaleDevice) -> Result<chrono::NaiveDateTime, DriverError> {
    let task_id = xml::new_task_id();
    let files = vec![
        ("DeviceList.xml".into(), device_list(device)),
        (
            "Commands.xml".into(),
            xml::build_commands_xml(&[xml::MtCommand::new(xml::CMD_DEVICE_TIME, "Read", None)]),
        ),
        (
            "Task.xml".into(),
            xml::build_task_xml(&task_id, xml::TASK_TYPE_DOWNLOAD, "DeviceList.xml"),
        ),
    ];
    let (_results, result_path) = MettlerToledoDriver::execute_files(files).await?;
    let result_text = std::fs::read_to_string(&result_path).unwrap_or_default();
    let out_dir = result_path.parent().map(Path::to_path_buf).unwrap_or_default();
    let data_name = xml::first_command_data_file(&result_text)
        .ok_or_else(|| DriverError::Protocol("DeviceTime 读取无数据文件（命令未执行成功）".into()))?;
    let data_xml = std::fs::read_to_string(out_dir.join(&data_name))
        .map_err(|e| DriverError::Io(format!("读 {data_name} 失败: {e}")))?;
    xml::parse_device_time(&data_xml)
        .ok_or_else(|| DriverError::Protocol(format!("DeviceTime 数据解析失败: {}", data_xml.chars().take(200).collect::<String>())))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn locate_data_xml_prefers_datafile_then_scans() {
        let dir = std::env::temp_dir().join(format!("mt-locate-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        std::fs::write(dir.join("TaskResult.xml"), "<TaskResult/>").unwrap();
        std::fs::write(dir.join("GUID.xml"), "<Data><Item><PLU>1</PLU></Item></Data>").unwrap();
        let found = locate_data_xml(&dir, "<MTTaskResult><ScaleResult><CommandResult><DataFile>GUID.xml</DataFile></CommandResult></ScaleResult></MTTaskResult>");
        assert!(found.unwrap().contains("<PLU>1</PLU>"));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn port_normalization() {
        let d = ScaleDevice { brand: ScaleBrand::MettlerToledo, port: 1111, ..Default::default() };
        assert_eq!(3001, port_of(&d));
        let d2 = ScaleDevice { brand: ScaleBrand::MettlerToledo, port: 3001, ..Default::default() };
        assert_eq!(3001, port_of(&d2));
    }
}
