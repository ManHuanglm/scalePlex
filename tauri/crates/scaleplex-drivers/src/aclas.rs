//! 顶尖 Aclas（DINGTOP）驱动 —— 基于官方 `AclasSDK.dll` 桥接（移植自 Kotlin
//! `AclasDriver` / `AclasBridge` / `AclasTxtCodec`）。
//!
//! - PLU 下发：UTF-16 文本（59 列）→ `AclasSDK_Sync_ExecTaskA(…, ProcType=0, DataType=PLU)`；
//! - PLU 回收：`ProcType=1(UP)` → SDK 写回同格式文本 → 解析；
//! - 清空 PLU：`ProcType=3(Del) + "*"`；
//! - 在线探测：`AclasSDK_GetDevicesInfo`（同时拿到 Port/ProtocolType/设备名/固件版本）。
//!
//! DLL 为 32 位原生（Delphi），64 位进程无法加载 → 用 SysWOW64 的 32 位 PowerShell +
//! 内嵌 C# P/Invoke，工作目录 = 工具目录（`AclasSDK.dll` / `AclasSDK.ini`）。
//! 流水回收/校时/标签：官方 Demo 无对应 DataType，明确返回不支持。

use async_trait::async_trait;
use scaleplex_core::{
    BatchError, BatchResult, PluItem, PluTextLine, ScaleBrand, ScaleDevice, ScaleStatus, TradeRecord,
};
use std::path::PathBuf;
use std::process::Command;
use std::sync::OnceLock;

use crate::proc::run_capture;
use crate::tools;
use crate::{DriverError, ScaleDriver};

pub const DLL_NAME: &str = "AclasSDK.dll";
pub const PROC_DOWN: u32 = 0;
pub const PROC_UP: u32 = 1;
pub const PROC_DEL: u32 = 3;
pub const PROC_LIST: u32 = 4;
pub const DATA_PLU: u32 = 0;

fn bridge_lock() -> &'static tokio::sync::Mutex<()> {
    static LOCK: OnceLock<tokio::sync::Mutex<()>> = OnceLock::new();
    LOCK.get_or_init(|| tokio::sync::Mutex::new(()))
}

fn tools_dir() -> Option<PathBuf> {
    tools::tools_dir("aclas").filter(|d| d.join(DLL_NAME).is_file())
}

/// 一次任务执行结果。
#[derive(Debug, Clone, Default)]
pub struct TaskResult {
    pub online: bool,
    pub ret: i32,
    pub last_error: i32,
    pub port: i32,
    pub protocol_type: i32,
    pub device_name: String,
    pub firmware: String,
}

impl TaskResult {
    pub fn ok(&self) -> bool {
        self.online && self.ret == 0 && self.last_error == 0
    }
    pub fn describe(&self) -> String {
        if !self.online {
            "秤不在线或网络不通".into()
        } else if self.ret == 0 && self.last_error == 0 {
            "成功".into()
        } else {
            format!("任务失败 (ret={}, lastError={})", self.ret, self.last_error)
        }
    }
}

fn json_int(json: &str, key: &str) -> i32 {
    let pat = format!("\"{key}\":");
    let Some(i) = json.find(&pat) else {
        return 0;
    };
    let rest = &json[i + pat.len()..];
    let end = rest
        .find(|c: char| !c.is_ascii_digit() && c != '-')
        .unwrap_or(rest.len());
    rest[..end].parse().unwrap_or(0)
}

fn json_str(json: &str, key: &str) -> String {
    let pat = format!("\"{key}\":\"");
    let Some(i) = json.find(&pat) else {
        return String::new();
    };
    let rest = &json[i + pat.len()..];
    match rest.find('"') {
        Some(e) => rest[..e].to_string(),
        None => String::new(),
    }
}

pub fn parse_result(json: &str) -> TaskResult {
    TaskResult {
        online: json.contains("\"online\":true"),
        ret: json_int(json, "ret"),
        last_error: json_int(json, "lastError"),
        port: json_int(json, "port"),
        protocol_type: json_int(json, "protocol"),
        device_name: json_str(json, "name"),
        firmware: json_str(json, "firmware"),
    }
}

fn esc_single(s: &str) -> String {
    s.replace('\'', "''")
}

/// 生成桥接脚本（内嵌 C# struct + P/Invoke，输出单行 JSON）。
fn build_task_script(tools: &str, ip: &str, proc_type: u32, data_type: u32, file: &str, dll: &str) -> String {
    let tpl = r#"$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath '__TOOLS__'
Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;
public static class AclasApi {
    [StructLayout(LayoutKind.Sequential, Pack = 1)]
    public struct TASSDKDeviceInfo {
        public UInt32 ProtocolType;
        public UInt32 Addr;
        public UInt32 Port;
        [MarshalAs(UnmanagedType.ByValArray, SizeConst = 16)] public byte[] Name;
        public UInt32 ID;
        public UInt32 Version;
        public Byte Country;
        public Byte DepartmentID;
        public Byte KeyType;
        public UInt64 PrinterDot;
        public Int64 PrnStartDate;
        public UInt32 LabelPage;
        public UInt32 PrinterNo;
        public UInt16 PLUStorage;
        public UInt16 HotKeyCount;
        public UInt16 NutritionStorage;
        public UInt16 DiscountStorage;
        public UInt16 Note1Storage;
        public UInt16 Note2Storage;
        public UInt16 Note3Storage;
        public UInt16 Note4Storage;
        [MarshalAs(UnmanagedType.ByValArray, SizeConst = 12)] public byte[] FirmwareVersion;
        public Byte DefaultProtocol;
        public Byte LFCodeLen;
        [MarshalAs(UnmanagedType.ByValArray, SizeConst = 4)] public byte[] DeviceId;
        [MarshalAs(UnmanagedType.ByValArray, SizeConst = 4)] public byte[] StockId;
        [MarshalAs(UnmanagedType.ByValArray, SizeConst = 155)] public byte[] Adjunct;
    }
    [DllImport(@"__DLL__", CharSet = CharSet.Ansi)]
    public static extern bool AclasSDK_Initialize(IntPtr Adjunct);
    [DllImport(@"__DLL__")]
    public static extern void AclasSDK_Finalize();
    [DllImport(@"__DLL__", CharSet = CharSet.Ansi)]
    public static extern bool AclasSDK_GetDevicesInfo(UInt32 Addr, UInt32 Port, UInt32 ProtocolType, ref TASSDKDeviceInfo info);
    [DllImport(@"__DLL__", CharSet = CharSet.Ansi)]
    public static extern int AclasSDK_Sync_ExecTaskA(string host, UInt32 port, UInt32 protocol, UInt32 procType, UInt32 dataType, string file);
    [DllImport(@"__DLL__")]
    public static extern int AclasSDK_GetLastTaskError();
}
"@
function IpToDword([string]$s) {
    $p = $s.Split('.')
    if ($p.Length -ne 4) { return [uint32]0 }
    return ([uint32]$p[0] -shl 24) + ([uint32]$p[1] -shl 16) + ([uint32]$p[2] -shl 8) + [uint32]$p[3]
}
[void][AclasApi]::AclasSDK_Initialize([IntPtr]::Zero)
try {
    $info = New-Object AclasApi+TASSDKDeviceInfo
    $addr = IpToDword '__IP__'
    $online = [AclasApi]::AclasSDK_GetDevicesInfo($addr, 0, 0, [ref]$info)
    if (-not $online) {
        Write-Output '{"online":false}'
        exit 0
    }
    $name = [System.Text.Encoding]::ASCII.GetString($info.Name).Trim([char]0).Trim()
    $fw = [System.Text.Encoding]::ASCII.GetString($info.FirmwareVersion).Trim([char]0).Trim()
    $ret = [AclasApi]::AclasSDK_Sync_ExecTaskA('__IP__', $info.Port, $info.ProtocolType, __PROC__, __DATA__, '__FILE__')
    $err = [AclasApi]::AclasSDK_GetLastTaskError()
    Write-Output ('{{"online":true,"ret":{0},"lastError":{1},"port":{2},"protocol":{3},"name":"{4}","firmware":"{5}"}}' -f $ret, $err, $info.Port, $info.ProtocolType, $name, $fw)
} finally {
    [AclasApi]::AclasSDK_Finalize()
}
exit 0
"#;
    tpl.replace("__TOOLS__", &esc_single(tools))
        .replace("__IP__", &esc_single(ip))
        .replace("__PROC__", &proc_type.to_string())
        .replace("__DATA__", &data_type.to_string())
        .replace("__FILE__", &esc_single(file))
        .replace("__DLL__", dll)
}

fn powershell32() -> PathBuf {
    let wow = PathBuf::from(r"C:\Windows\SysWOW64\WindowsPowerShell\v1.0\powershell.exe");
    if wow.is_file() {
        wow
    } else {
        PathBuf::from(r"C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe")
    }
}

fn exec_task_blocking(
    ip: &str,
    proc_type: u32,
    data_type: u32,
    file: &str,
    timeout_ms: u64,
) -> Result<TaskResult, String> {
    let tools = tools_dir().ok_or_else(|| "顶尖工具目录未配置（需 AclasSDK.dll）".to_string())?;
    let dll = tools.join(DLL_NAME).display().to_string();
    let ps1 = std::env::temp_dir().join(format!(
        "scaleplex-aclas-task-{}.ps1",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0)
    ));
    let script = build_task_script(&tools.display().to_string(), ip, proc_type, data_type, file, &dll);
    std::fs::write(&ps1, script.as_bytes()).map_err(|e| format!("写桥接脚本失败：{e}"))?;
    let mut cmd = Command::new(powershell32());
    cmd.args(["-NoProfile", "-ExecutionPolicy", "Bypass", "-File"])
        .arg(&ps1)
        .current_dir(&tools);
    let r = run_capture(cmd, timeout_ms);
    let _ = std::fs::remove_file(&ps1);
    let (code, output) = r?;
    if code != 0 {
        return Err(format!("AclasSDK 调用失败 (exit={code}): {}", output.chars().take(300).collect::<String>()));
    }
    let json = output
        .lines()
        .map(|l| l.trim())
        .find(|l| l.starts_with('{'))
        .ok_or_else(|| format!("AclasSDK 桥接无结果: {}", output.chars().take(200).collect::<String>()))?;
    Ok(parse_result(json))
}

// ---------------------------------------------------------------------------
// AclasTxtCodec（59 列 UTF-16 文本）
// ---------------------------------------------------------------------------

/// 官方 Demo 表头（59 列）。
pub const HEADER: &[&str] = &[
    "ID", "ItemCode", "DepartmentID", "GroupID", "Name1", "Name2", "Name3",
    "Price", "UnitID", "BarcodeType1", "BarcodeType2", "Label1ID", "Label2ID",
    "ProducedDate", "FreshnessDate", "ValidDate",
    "PackageType", "PackageWeight", "PackagePrice", "PackageRange", "PackageDays", "PackageHours",
    "Text1ID", "Text2ID", "Text3ID", "Text4ID", "Text5ID", "Text6ID", "Text7ID", "Text8ID",
    "DiscountID", "DiscountRate", "HalfDiscount", "QuarterDiscount",
    "TareID", "TareValue", "IceID", "ICEValue", "OriginID", "TraceabilityID",
    "LimitPrice", "Tax1", "Tax2", "Tax3", "Tax4", "Flag1", "Flag2", "Flag3",
    "ProducedDateRule", "FreshnessDateFrom", "ValidDateFrom", "PackageDateFrom",
    "SpeedCode", "Position1", "SalesCategory",
    "DiscountBeginTime", "DiscountEndTime", "DiscountPrice", "DiscountFlag",
];

pub const ZERO_DATE: &str = "1899/12/30";
const FLAG1_DEFAULT: i32 = 60;
const FLAG2_DEFAULT: i32 = 240;

/// PluUnit（0 kg / 1 g / 2 lb / 3 斤 / 4 PCS）→ Aclas UnitID（kg=4/g=1/lb=6/500g=7/PCS=10）。
pub fn unit_id(unit: i32) -> i32 {
    match unit {
        1 => 1,
        2 => 6,
        3 => 7,
        4 => 10,
        _ => 4,
    }
}

pub fn aclas_to_unit(id: i32) -> i32 {
    match id {
        4 => 0,
        1 => 1,
        6 => 2,
        7 => 3,
        other if other >= 9 => 4,
        _ => 0,
    }
}

/// 分 → 元文本（去尾零：`10.00` → `10`、`19.90` → `19.9`）。
pub fn format_price(minor: i64) -> String {
    let v = minor.max(0) as f64 / 100.0;
    let s = format!("{v:.2}");
    let t = s.trim_end_matches('0').trim_end_matches('.');
    if t.is_empty() {
        "0".into()
    } else {
        t.to_string()
    }
}

/// 元文本 → 分（四舍五入）。
pub fn parse_price(text: &str) -> i64 {
    let cleaned: String = text.trim().replace(',', "");
    if cleaned.is_empty() {
        return 0;
    }
    let (neg, body) = match cleaned.strip_prefix('-') {
        Some(r) => (true, r),
        None => (false, cleaned.as_str()),
    };
    let (int_part, frac_part) = match body.split_once('.') {
        Some((a, b)) => (a, b),
        None => (body, ""),
    };
    let int_v: i64 = int_part.parse().unwrap_or(0);
    let mut frac = String::new();
    for c in frac_part.chars().take(2) {
        frac.push(if c.is_ascii_digit() { c } else { '0' });
    }
    while frac.len() < 2 {
        frac.push('0');
    }
    let frac_v: i64 = frac.parse().unwrap_or(0);
    let round_up = frac_part.chars().nth(2).map(|c| c >= '5').unwrap_or(false);
    let mut v = int_v * 100 + frac_v + if round_up { 1 } else { 0 };
    if neg {
        v = -v;
    }
    v
}

/// 编码单行（59 列 TAB 分隔）。
pub fn encode_line(p: &PluItem) -> String {
    let mut c: Vec<String> = vec![String::new(); HEADER.len()];
    c[0] = p.plu_no.to_string();
    c[1] = p.ean_code.clone();
    c[2] = p.main_group.to_string();
    c[3] = "1".into();
    c[4] = p.name.clone();
    c[5] = p.name_en.clone();
    c[7] = format_price(p.unit_price);
    c[8] = unit_id(p.unit).to_string();
    c[9] = p.barcode_type.to_string();
    c[10] = "0".into();
    c[11] = p.label1_format.to_string();
    c[12] = p.label2_format.to_string();
    c[14] = "0".into();
    c[15] = p.effective_shelf_life_days().to_string();
    for i in 16..22 {
        c[i] = "0".into();
    }
    for i in 22..30 {
        c[i] = "0".into();
    }
    for i in 30..35 {
        c[i] = "0".into();
    }
    c[35] = p.tare.to_string();
    c[36] = "0".into();
    c[37] = "0".into();
    c[38] = p.place_no.to_string();
    c[39] = "0".into();
    c[40] = "0".into();
    for i in 41..45 {
        c[i] = "0".into();
    }
    c[45] = FLAG1_DEFAULT.to_string();
    c[46] = FLAG2_DEFAULT.to_string();
    c[47] = "0".into();
    c[48] = "0".into();
    c[49] = "0".into();
    c[50] = "0".into();
    c[51] = "0".into();
    c[52] = if p.hot_key > 0 { p.hot_key.to_string() } else { String::new() };
    c[53] = "0".into();
    c[54] = "0".into();
    c[55] = ZERO_DATE.into();
    c[56] = ZERO_DATE.into();
    c[57] = "0".into();
    c[58] = "0".into();
    c.join("\t")
}

/// 完整文件文本（表头 + 行，CRLF）。
pub fn encode_file(items: &[PluItem]) -> String {
    let mut sb = String::new();
    sb.push_str(&HEADER.join("\t"));
    sb.push_str("\r\n");
    for p in items {
        sb.push_str(&encode_line(p));
        sb.push_str("\r\n");
    }
    sb
}

/// 文本 → UTF-16 字节流（与 Java `Charsets.UTF_16` 一致：BOM FE FF + 大端）。
pub fn encode_utf16_java(text: &str) -> Vec<u8> {
    let mut out = Vec::with_capacity(2 + text.len() * 2);
    out.extend_from_slice(&[0xFE, 0xFF]);
    for u in text.encode_utf16() {
        out.extend_from_slice(&u.to_be_bytes());
    }
    out
}

/// UTF-16 字节流（自动识别 BOM）→ 文本。
pub fn decode_utf16(bytes: &[u8]) -> String {
    if bytes.len() >= 2 && bytes[0] == 0xFF && bytes[1] == 0xFE {
        let units: Vec<u16> = bytes[2..]
            .chunks_exact(2)
            .map(|c| u16::from_le_bytes([c[0], c[1]]))
            .collect();
        String::from_utf16_lossy(&units)
    } else if bytes.len() >= 2 && bytes[0] == 0xFE && bytes[1] == 0xFF {
        let units: Vec<u16> = bytes[2..]
            .chunks_exact(2)
            .map(|c| u16::from_be_bytes([c[0], c[1]]))
            .collect();
        String::from_utf16_lossy(&units)
    } else {
        String::from_utf8_lossy(bytes).into_owned()
    }
}

/// 解析 Aclas PLU 文本（回收输出），按表头列名映射。
pub fn parse_file_text(text: &str) -> Vec<PluItem> {
    let lines: Vec<&str> = text
        .split('\n')
        .map(|l| l.trim_end_matches('\r'))
        .filter(|l| !l.trim().is_empty())
        .collect();
    if lines.is_empty() {
        return Vec::new();
    }
    let header_cells: Vec<String> = lines[0]
        .trim_start_matches('\u{FEFF}')
        .split('\t')
        .map(|s| s.trim().to_uppercase())
        .collect();
    if header_cells.first().map(|s| s.as_str()) != Some("ID") {
        return Vec::new();
    }
    let col = |name: &str| -> Option<usize> {
        header_cells.iter().position(|h| h == &name.to_uppercase())
    };
    let cell = |cells: &[&str], name: &str| -> String {
        col(name)
            .and_then(|i| cells.get(i))
            .map(|s| s.trim().to_string())
            .unwrap_or_default()
    };
    lines
        .iter()
        .skip(1)
        .filter_map(|line| {
            let cells: Vec<&str> = line.split('\t').collect();
            let id: i32 = cell(&cells, "ID").parse().ok()?;
            let price = parse_price(&cell(&cells, "Price"));
            let unit_aclas: i32 = cell(&cells, "UnitID").parse().unwrap_or(4);
            let name1 = cell(&cells, "Name1");
            Some(PluItem {
                plu_no: id,
                ean_code: cell(&cells, "ItemCode"),
                main_group: cell(&cells, "DepartmentID").parse().unwrap_or(997),
                name: name1.clone(),
                name_en: cell(&cells, "Name2"),
                unit_price: price,
                unit: aclas_to_unit(unit_aclas),
                weight_flag: if unit_aclas >= 9 {
                    1
                } else if unit_aclas == 1 || unit_aclas == 4 || unit_aclas == 6 || unit_aclas == 7 {
                    0
                } else {
                    0
                },
                label1_format: cell(&cells, "Label1ID").parse().unwrap_or(0),
                label2_format: cell(&cells, "Label2ID").parse().unwrap_or(0),
                used_by_date: cell(&cells, "ValidDate").parse().unwrap_or(0),
                shelf_life_unit: 0,
                tare: cell(&cells, "TareValue").parse().unwrap_or(0),
                place_no: cell(&cells, "OriginID").parse().unwrap_or(0),
                commodity_lines: if name1.is_empty() {
                    Vec::new()
                } else {
                    vec![PluTextLine {
                        font_no: 0,
                        text: name1,
                    }]
                },
                ..Default::default()
            })
        })
        .collect()
}

// ---------------------------------------------------------------------------
// 驱动
// ---------------------------------------------------------------------------

pub struct AclasDriver;

impl AclasDriver {
    async fn exec_task(
        &self,
        ip: &str,
        proc_type: u32,
        data_type: u32,
        file: &str,
        timeout_ms: u64,
    ) -> Result<TaskResult, DriverError> {
        let _guard = bridge_lock().lock().await;
        let ip = ip.to_string();
        let file = file.to_string();
        match tokio::task::spawn_blocking(move || {
            exec_task_blocking(&ip, proc_type, data_type, &file, timeout_ms)
        })
        .await
        {
            Ok(Ok(r)) => Ok(r),
            Ok(Err(e)) => Err(DriverError::Protocol(e)),
            Err(e) => Err(DriverError::Io(format!("桥接任务失败：{e}"))),
        }
    }
}

#[async_trait]
impl ScaleDriver for AclasDriver {
    fn brand(&self) -> ScaleBrand {
        ScaleBrand::Dingtop
    }

    async fn status(&self, device: &ScaleDevice) -> Result<ScaleStatus, DriverError> {
        let info = self.exec_task(&device.ip, PROC_LIST, DATA_PLU, "*", 20_000).await?;
        Ok(ScaleStatus {
            online: info.online,
            model: if !info.device_name.is_empty() {
                info.device_name.clone()
            } else if !device.model.is_empty() {
                device.model.clone()
            } else {
                "ACLAS".into()
            },
            channel: if info.online { "AclasSDK".into() } else { String::new() },
            channel_detail: "GetDevicesInfo 设备探测".into(),
            version: info.firmware,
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
        let file = std::env::temp_dir().join(format!(
            "aclas-plu-down-{}-{}.txt",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or(0)
        ));
        let text = encode_file(plus);
        std::fs::write(&file, encode_utf16_java(&text))
            .map_err(|e| DriverError::Io(format!("写 PLU 文件失败：{e}")))?;
        let r = self
            .exec_task(&device.ip, PROC_DOWN, DATA_PLU, &file.display().to_string(), 300_000)
            .await;
        let _ = std::fs::remove_file(&file);
        let r = r?;
        if r.ok() {
            Ok(BatchResult {
                total: plus.len(),
                success: plus.len(),
                failed: 0,
                errors: Vec::new(),
            })
        } else {
            let msg = r.describe();
            Ok(BatchResult {
                total: plus.len(),
                success: 0,
                failed: plus.len(),
                errors: vec![BatchError {
                    device_id: device.id,
                    plu_no: None,
                    message: msg,
                }],
            })
        }
    }

    async fn upload_plu(&self, device: &ScaleDevice) -> Result<Vec<PluItem>, DriverError> {
        let out = std::env::temp_dir().join(format!(
            "aclas-plu-up-{}-{}.txt",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_nanos())
                .unwrap_or(0)
        ));
        let r = self
            .exec_task(&device.ip, PROC_UP, DATA_PLU, &out.display().to_string(), 300_000)
            .await;
        let res = match r {
            Ok(r) if r.online => {
                let bytes = std::fs::read(&out).unwrap_or_default();
                let text = decode_utf16(&bytes);
                Ok(parse_file_text(&text))
            }
            Ok(r) => Err(DriverError::Protocol(r.describe())),
            Err(e) => Err(e),
        };
        let _ = std::fs::remove_file(&out);
        res
    }

    async fn read_trade_log(&self, _device: &ScaleDevice) -> Result<Vec<TradeRecord>, DriverError> {
        Err(DriverError::Unsupported(
            "顶尖流水回收暂未接入（官方 Demo 无对应 DataType）".into(),
        ))
    }

    async fn sync_time(&self, _device: &ScaleDevice) -> Result<(), DriverError> {
        Err(DriverError::Unsupported("顶尖时间同步暂未接入".into()))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn header_has_59_columns() {
        assert_eq!(59, HEADER.len());
    }

    #[test]
    fn encode_line_columns() {
        let p = PluItem {
            plu_no: 5,
            name: "苹果".into(),
            name_en: "apple".into(),
            ean_code: "6901".into(),
            main_group: 3,
            unit_price: 1990,
            unit: 0,
            label1_format: 2,
            used_by_date: 7,
            tare: 12,
            place_no: 4,
            ..Default::default()
        };
        let line = encode_line(&p);
        let c: Vec<&str> = line.split('\t').collect();
        assert_eq!(59, c.len());
        assert_eq!("5", c[0]);
        assert_eq!("6901", c[1]);
        assert_eq!("3", c[2]);
        assert_eq!("苹果", c[4]);
        assert_eq!("19.9", c[7]);
        assert_eq!("4", c[8]); // kg
        assert_eq!("2", c[11]);
        assert_eq!("7", c[15]);
        assert_eq!("12", c[35]);
        assert_eq!("4", c[38]);
        assert_eq!("60", c[45]);
        assert_eq!("240", c[46]);
        assert_eq!("1899/12/30", c[55]);
    }

    #[test]
    fn parse_roundtrip() {
        let p = PluItem {
            plu_no: 8,
            name: "香蕉".into(),
            name_en: "banana".into(),
            ean_code: "1234".into(),
            main_group: 2,
            unit_price: 990,
            unit: 4,
            label1_format: 3,
            used_by_date: 5,
            tare: 7,
            place_no: 1,
            ..Default::default()
        };
        let text = encode_file(&[p]);
        let back = parse_file_text(&text);
        assert_eq!(1, back.len());
        assert_eq!(8, back[0].plu_no);
        assert_eq!("香蕉", back[0].name);
        assert_eq!("banana", back[0].name_en);
        assert_eq!(990, back[0].unit_price);
        assert_eq!(4, back[0].unit);
        assert_eq!(1, back[0].weight_flag);
        assert_eq!(3, back[0].label1_format);
        assert_eq!(5, back[0].used_by_date);
        assert_eq!(7, back[0].tare);
    }

    #[test]
    fn utf16_java_roundtrip() {
        let bytes = encode_utf16_java("ID\t名称\r\n");
        assert_eq!(&[0xFE, 0xFF, 0x00, 0x49], &bytes[..4]);
        assert_eq!("ID\t名称\r\n", decode_utf16(&bytes));
    }

    #[test]
    fn price_formatting() {
        assert_eq!("19.9", format_price(1990));
        assert_eq!("20", format_price(2000));
        assert_eq!("10", format_price(1000));
        assert_eq!(0, parse_price(""));
        assert_eq!(1990, parse_price("19.90"));
        assert_eq!(120, parse_price("1.2"));
        assert_eq!(1234, parse_price("12.34"));
    }

    #[test]
    fn result_json_parse() {
        let r = parse_result(
            r#"{"online":true,"ret":0,"lastError":0,"port":5002,"protocol":1,"name":"LS2X","firmware":"V1.0"}"#,
        );
        assert!(r.online && r.ok());
        assert_eq!(5002, r.port);
        assert_eq!("LS2X", r.device_name);
        assert_eq!("V1.0", r.firmware);
        let off = parse_result(r#"{"online":false}"#);
        assert!(!off.online);
        assert_eq!("秤不在线或网络不通", off.describe());
    }
}
