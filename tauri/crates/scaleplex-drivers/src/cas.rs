//! 凯士 CAS CL 族条码秤驱动（真机校准 2026-11-26 @192.168.0.111，CL5200N V3.02.7）。
//!
//! 移植自 Kotlin `CasClDriver`：
//! - 传输：CL 族秤监听 **TCP 20304**，私有二进制帧；
//! - 在线探测：PowerShell 桥接官方 `CasComm.dll` / `CasLib.dll`（`Scales.Open` → `IsOpen`）；
//! - PLU 下发：桥接官方库（`CasLib`/`Cl5k`/`CommManager` + `plustruct.str` schema）批量生成帧，
//!   裸 TCP 逐帧 ×8 发送，等 `W02:O`；
//! - PLU 回收：`R02F01{plu:X6},00\n` 逐条查询 → 解析 `W02A` 回帧（`F=code.type,lenHex:` 字段）；
//! - 校时 / 读时间：桥接 `Cl5k.ScaleDate.Make4Download/Upload` 生成帧，裸 TCP 发送，等 `W45` / `Y=`。

use async_trait::async_trait;
use scaleplex_core::{BatchError, BatchResult, PluItem, ScaleBrand, ScaleDevice, ScaleStatus, TradeRecord};
use std::path::PathBuf;
use std::process::Command;
use std::sync::OnceLock;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

use crate::proc::run_capture;
use crate::tools;
use crate::{DriverError, ScaleDriver};

const RESPONSE_TIMEOUT_MS: u64 = 8000;
const FRAME_GAP_MS: u64 = 50;
const PROBE_TIMEOUT_MS: u64 = 40_000;
const FRAME_GEN_BASE_TIMEOUT_MS: u64 = 60_000;
const FRAME_GEN_PER_PLU_TIMEOUT_MS: u64 = 3_000;
const DATE_GEN_TIMEOUT_MS: u64 = 60_000;
const MAX_UPLOAD_PLU: i32 = 3000;
const EMPTY_RUN_STOP: i32 = 20;
const FIELD_HEADER_MIN: usize = 10;
const FIELD_DEPT: u8 = 0x01;
const FIELD_PLU_NO: u8 = 0x02;
const FIELD_PLU_TYPE: u8 = 0x04;
const FIELD_UNIT_PRICE: u8 = 0x06;
const FIELD_NAME: u8 = 0x0A;
const FIELD_ITEM_CODE: u8 = 0x0B;
const FIELD_SELL_BY_DATE: u8 = 0x10;
const PLU_TYPE_COUNT: u8 = 2;

fn bridge_lock() -> &'static tokio::sync::Mutex<()> {
    static LOCK: OnceLock<tokio::sync::Mutex<()>> = OnceLock::new();
    LOCK.get_or_init(|| tokio::sync::Mutex::new(()))
}

fn tools_dir() -> Option<PathBuf> {
    tools::tools_dir("cas").filter(|d| d.join("CasComm.dll").is_file())
}

fn powershell_bitness() -> PathBuf {
    let p = PathBuf::from(r"C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe");
    if p.is_file() {
        p
    } else {
        PathBuf::from(r"C:\Windows\SysWOW64\WindowsPowerShell\v1.0\powershell.exe")
    }
}

/// 型号 → PROTOCOL_TYPE 枚举（默认 CL5200）。
pub fn protocol_type_of(model: &str) -> i32 {
    let m = model.trim().to_uppercase().replace(' ', "");
    if m.contains("CL5000J") {
        5010
    } else if m.contains("CL5000") {
        5000
    } else if m.contains("CL5200J") {
        5210
    } else if m.contains("CL5200") {
        5200
    } else if m.contains("CL5500") {
        5500
    } else if m.contains("CL7000") {
        7000
    } else {
        5200
    }
}

fn esc_single(s: &str) -> String {
    s.replace('\'', "''")
}

/// 运行 PowerShell 脚本（UTF-8 + BOM 写入临时 .ps1；PowerShell 5.1 无 BOM 会按 ANSI 误读）。
fn run_ps(script: &str, envs: &[(&str, String)], timeout_ms: u64) -> Result<(i32, String), String> {
    let ps1 = std::env::temp_dir().join(format!(
        "scaleplex-cas-{}-{}.ps1",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0)
    ));
    let mut bytes = Vec::with_capacity(script.len() + 3);
    bytes.extend_from_slice(&[0xEF, 0xBB, 0xBF]);
    bytes.extend_from_slice(script.as_bytes());
    std::fs::write(&ps1, bytes).map_err(|e| format!("写脚本失败：{e}"))?;
    let mut cmd = Command::new(powershell_bitness());
    cmd.args(["-NoProfile", "-ExecutionPolicy", "Bypass", "-File"]).arg(&ps1);
    for (k, v) in envs {
        cmd.env(k, v);
    }
    let r = run_capture(cmd, timeout_ms);
    let _ = std::fs::remove_file(&ps1);
    r
}

// ---------------------------------------------------------------------------
// 脚本
// ---------------------------------------------------------------------------

fn build_probe_script(tools: &str, ip: &str, port: u16, proto: i32) -> String {
    let t = esc_single(tools);
    let ip = esc_single(ip);
    format!(
        "$ErrorActionPreference = 'Stop'\n\
Set-Location '{t}'\n\
[void][Reflection.Assembly]::LoadFrom('{t}\\CasLib.dll')\n\
[void][Reflection.Assembly]::LoadFrom('{t}\\CasComm.dll')\n\
$onRecv = [Cas.Scale.DataReceiveDelegate]{{ param($recv, $data) }}\n\
$onState = [Cas.Scale.DataReceiveDelegate]{{ param($recv, $data) }}\n\
$scales = New-Object Cas.CasIOLib.Scales(0, '{t}\\config', $onRecv, $onState)\n\
$r = $scales.Open({proto}, 'V3.02.7', '{ip}', {port}, 3000, 1, {proto})\n\
Start-Sleep -Seconds 4\n\
$io = $scales.IsOpen('{ip}', {port})\n\
[void]$scales.Close('{ip}', {port})\n\
Write-Output ('CAS_ONLINE=' + $io)\n"
    )
}

fn build_plu_frame_script(_tools: &str, json_path: &str, out_path: &str, _ip: &str) -> String {
    let json_path = esc_single(json_path);
    let out_path = esc_single(out_path);
    format!(
        r#"$ErrorActionPreference = 'Stop'
$jsonPath = "{json_path}"
$outPath = "{out_path}"
$tools = $env:SCALEPLEX_CAS_TOOLS
Set-Location $tools
$casLib = [Reflection.Assembly]::LoadFrom("$tools\CasLib.dll")
[void][Reflection.Assembly]::LoadFrom("$tools\CasComm.dll")
[void][Reflection.Assembly]::LoadFrom("$tools\AppSetting.dll")
[void][Reflection.Assembly]::LoadFrom("$tools\Cl5k.dll")
[void][Reflection.Assembly]::LoadFrom("$tools\CommManager.dll")
[void][Reflection.Assembly]::LoadFrom("$tools\DBManager.dll")
$cs = @'
using System;
public class ScaleplexConnect : Cas.IConnect
{{
    private string _ip;
    public ScaleplexConnect(string ip) {{ _ip = ip; }}
    public Int32 GetCode() {{ return 111; }}
    public Int32 GetKind() {{ return 5200; }}
    public String GetName() {{ return _ip; }}
    public Int32 Open() {{ return 1; }}
    public Int32 Close() {{ return 1; }}
    public Boolean IsOpen() {{ return true; }}
    public Int32 SetCallBackRecvData(Cas.Scale.SockReceiveDelegate d) {{ return 1; }}
    public Int32 SetCallBackRecvState(Cas.Scale.DataReceiveDelegate d) {{ return 1; }}
}}
'@
Add-Type -TypeDefinition $cs -ReferencedAssemblies @("$tools\CasLib.dll") -Language CSharp
$config = $null
$cands = @("$tools\config")
if ($env:SCALEPLEX_DATA_DIR) {{ $cands += (Join-Path $env:SCALEPLEX_DATA_DIR "tools\cas\config") }}
foreach ($cand in $cands) {{
    if (Test-Path (Join-Path $cand "plustruct.str")) {{ $config = $cand; break }}
}}
if (-not $config) {{ throw "未找到 plustruct.str（工具目录 config 或数据目录 tools/cas/config）" }}
$acm = New-Object CommManager.AppCommManager
[void]$acm.InitCommLibrary(0, $config)
$schemaPs = [Cl5k.Plu].GetProperties('Public,NonPublic,Static') | Where-Object {{ $_.Name -eq 'PluSchema' }} | Select-Object -First 1
$schema = $schemaPs.GetGetMethod($true).Invoke($null, $null)
if ($schema.Count -eq 0) {{
    $fiType = $casLib.GetType('Cas.FieldInfo')
    $defs = @(
        @(0x01,0x57,2,2,'DeptNo'), @(0x02,0x4C,6,4,'PluNo'), @(0x04,0x4D,1,1,'PluType'),
        @(0x06,0x4C,7,4,'UnitPrice'), @(0x0B,0x4C,8,4,'ItemCode'), @(0x0F,0x42,1,1,''),
        @(0x10,0x4C,6,4,'SellByDate'), @(0x13,0x42,1,1,''), @(0x03,0x53,0,0,''),
        @(0x4C,0x42,1,1,''), @(0x4D,0x42,1,1,''), @(0x4E,0x42,1,1,''), @(0x4F,0x42,1,1,''),
        @(0x27,0x42,1,1,''), @(0x28,0x42,1,1,''), @(0x29,0x42,1,1,''), @(0x2A,0x42,1,1,''), @(0x2B,0x42,1,1,''),
        @(0x0A,0x53,40,40,'Name1'), @(0x1E,0x53,40,40,'Name2'), @(0x1F,0x53,40,40,'Name3'),
        @(0x5C,0x53,40,40,''), @(0x5D,0x53,40,40,'')
    )
    foreach ($d in $defs) {{
        $fi = [Activator]::CreateInstance($fiType)
        $fi.nCode = [UInt16]$d[0]
        $fi.nType = [Byte]$d[1]
        $fi.nLength = [Int16]$d[2]
        $fi.nSize = [Int16]$d[3]
        $fi.nUseCL5200 = [Int16]1
        $fi.nEnable = $true
        $fi.nLevel = [Byte]1
        if ($d[4]) {{ $fi.strDBFieldName = $d[4] }}
        [void]$schema.Add([int]$d[0], $fi)
    }}
}}
$plus = Get-Content -Raw -Encoding UTF8 "{json_path}" | ConvertFrom-Json
$bw = New-Object IO.BinaryWriter([IO.File]::Create("{out_path}"))
foreach ($p in $plus) {{
    $table = New-Object System.Data.DataTable
    foreach ($n in @('PluNo','DeptNo','PluType','GroupNo','LabelNo','UnitPrice','SellByDate','ItemCode')) {{
        [void]$table.Columns.Add($n, [int])
    }}
    [void]$table.Columns.Add('Name1', [string])
    $row = $table.NewRow()
    $row['PluNo'] = [int]$p.pluNo
    $row['DeptNo'] = [int]$p.dept
    $row['PluType'] = [int]$p.pluType
    $row['GroupNo'] = 1
    $row['UnitPrice'] = [int][math]::Round($p.priceMinor / 100.0)
    $row['SellByDate'] = [int]$p.sellByDate
    $row['Name1'] = $p.name
    [void]$table.Rows.Add($row)
    $pluData = [CommManager.AppCommManager].GetMethod('MakePLUData').Invoke($acm, @($row))
    $pluData.nUnitPrice = [UInt32]$p.priceMinor
    $nResult = 0
    $frame = [Cl5k.Plu]::Make4Download(0, (New-Object ScaleplexConnect("$env:SCALEPLEX_CAS_IP")), $pluData, [ref]$nResult)
    $bw.Write([int]$frame.Length)
    $bw.Write($frame)
}}
$bw.Close()
Write-Output 'FRAMES_OK'
"#,
        json_path = json_path,
        out_path = out_path,
    )
}

fn build_date_frame_script(tools: &str, include_download: bool, out_path: &str, ip: &str, port: u16, proto: i32) -> String {
    let t = esc_single(tools);
    let ip = esc_single(ip);
    let out = esc_single(out_path);
    let make_call = if include_download {
        "$frame = [Cl5k.ScaleDate]::Make4Download(0, $conn, $di, [ref]$nResult)"
    } else {
        "$frame = [Cl5k.ScaleDate]::Make4Upload(0, $conn, $di, [ref]$nResult)"
    };
    format!(
        "$ErrorActionPreference = 'Stop'\n\
$tools = '{t}'\n\
Set-Location $tools\n\
[void][Reflection.Assembly]::LoadFrom(\"$tools\\CasLib.dll\")\n\
[void][Reflection.Assembly]::LoadFrom(\"$tools\\CasComm.dll\")\n\
[void][Reflection.Assembly]::LoadFrom(\"$tools\\AppSetting.dll\")\n\
[void][Reflection.Assembly]::LoadFrom(\"$tools\\Cl5k.dll\")\n\
$onRecv = [Cas.Scale.DataReceiveDelegate]{{ param($recv, $data) }}\n\
$onState = [Cas.Scale.DataReceiveDelegate]{{ param($recv, $data) }}\n\
$scales = New-Object Cas.CasIOLib.Scales(0, \"$tools\\config\", $onRecv, $onState)\n\
$r = $scales.Open({proto}, 'V3.02.7', '{ip}', {port}, 3000, 1, {proto})\n\
Start-Sleep -Seconds 4\n\
if ($scales.IsOpen('{ip}', {port}) -ne 1) {{ throw \"握手失败 (Open=$r)\" }}\n\
$fMap = [Cas.CasIOLib.Scales].GetField('m_mapClients', 'NonPublic,Instance')\n\
$map = $fMap.GetValue($scales)\n\
$conn = $null\n\
foreach ($k in $map.Keys) {{ $conn = $map[$k] }}\n\
if (-not $conn) {{ throw \"未取到连接对象\" }}\n\
$now = Get-Date\n\
$bytes = [Byte[]]@([Byte]($now.Year - 2000), [Byte]$now.Month, [Byte]$now.Day, [Byte]$now.Hour, [Byte]$now.Minute, [Byte]$now.Second)\n\
$casLib = [Reflection.Assembly]::LoadFrom(\"$tools\\CasLib.dll\")\n\
$diType = $casLib.GetType('Cas.Scale.Data+Structure+DateInfo')\n\
$di = [Activator]::CreateInstance($diType)\n\
$fi = 'Public,NonPublic,Instance'\n\
$diType.GetField('arrSystemDate', $fi).SetValue($di, $bytes)\n\
$diType.GetField('arrSaleDate', $fi).SetValue($di, $bytes)\n\
$diType.GetField('nNo', $fi).SetValue($di, [UInt32]1)\n\
$diType.GetField('strName', $fi).SetValue($di, '{ip}')\n\
$diType.GetField('m_nSubDataType', $fi).SetValue($di, [Int32]2031)\n\
$nResult = 0\n\
{make_call}\n\
if (-not $frame) {{ throw \"帧生成失败 (nResult=$nResult)\" }}\n\
[void]$scales.Close('{ip}', {port})\n\
$bw = New-Object IO.BinaryWriter([IO.File]::Create(\"{out}\"))\n\
$bw.Write([int]$frame.Length)\n\
$bw.Write($frame)\n\
$bw.Close()\n\
Write-Output 'FRAMES_OK'\n"
    )
}

// ---------------------------------------------------------------------------
// 帧流 / 文本
// ---------------------------------------------------------------------------

/// 解析帧流：`[int32 LE 长度][帧字节]` 重复。
pub fn parse_frame_stream(bin: &[u8]) -> Vec<Vec<u8>> {
    let mut frames = Vec::new();
    let mut off = 0usize;
    while bin.len() >= off + 4 {
        let len = i32::from_le_bytes([bin[off], bin[off + 1], bin[off + 2], bin[off + 3]]);
        off += 4;
        if len <= 0 || bin.len() < off + len as usize {
            break;
        }
        frames.push(bin[off..off + len as usize].to_vec());
        off += len as usize;
    }
    frames
}

/// PLU 列表 → JSON（官方库按系统 ANSI 编码回帧）。
pub fn build_plu_json(list: &[PluItem]) -> String {
    fn esc(s: &str) -> String {
        s.replace('\\', "\\\\")
            .replace('"', "\\\"")
            .replace('\r', "")
            .replace('\n', " ")
    }
    let parts: Vec<String> = list
        .iter()
        .map(|p| {
            let dept = if (1..=9999).contains(&p.main_group) {
                p.main_group
            } else {
                1
            };
            let plu_type = if p.weight_flag == 1 { 2 } else { 1 };
            format!(
                "{{\"pluNo\":{},\"dept\":{},\"pluType\":{},\"priceMinor\":{},\"sellByDate\":{},\"name\":\"{}\"}}",
                p.plu_no,
                dept,
                plu_type,
                p.unit_price,
                p.used_by_date,
                esc(p.display_name())
            )
        })
        .collect();
    format!("[{}]", parts.join(","))
}

fn hex2(text: &[u8], idx: usize) -> Option<u8> {
    if idx + 2 > text.len() {
        return None;
    }
    let s = std::str::from_utf8(&text[idx..idx + 2]).ok()?;
    u8::from_str_radix(s, 16).ok()
}

fn le16(b: &[u8], off: usize) -> i32 {
    (b[off] as i32) | ((b[off + 1] as i32) << 8)
}

fn le32(b: &[u8], off: usize) -> u32 {
    u32::from_le_bytes([b[off], b[off + 1], b[off + 2], b[off + 3]])
}

/// 顺序解析 `W02A` PLU 回帧为 [PluItem]（`F={code:02X}.{type},{lenHex}:` + len 字节原始数据）。
pub fn parse_cas_plu_frame(frame: &[u8]) -> Option<PluItem> {
    let text = frame;
    if !text.starts_with(b"W02A") || text.starts_with(b"W02AF4240") {
        return None;
    }
    let mut dept = 1;
    let mut plu_no = 0;
    let mut plu_type: u8 = 1;
    let mut unit_price: i64 = 0;
    let mut sell_by_date = 0;
    let mut name = String::new();
    let mut item_code: u32 = 0;
    // 找 "F="
    let find = |needle: &[u8], from: usize| -> Option<usize> {
        text[from..].windows(needle.len()).position(|w| w == needle).map(|p| p + from)
    };
    let mut pos = find(b"F=", 0);
    while let Some(p) = pos {
        if p + FIELD_HEADER_MIN > frame.len() {
            break;
        }
        let code = hex2(text, p + 2).unwrap_or(0xFF);
        if text.get(p + 4) != Some(&b'.') {
            pos = find(b"F=", p + 2);
            continue;
        }
        let _type = match hex2(text, p + 5) {
            Some(t) => t,
            None => break,
        };
        if text.get(p + 7) != Some(&b',') {
            break;
        }
        let mut q = p + 8;
        let mut len_str = String::new();
        while q < text.len() && (text[q] as char).is_ascii_hexdigit() {
            len_str.push(text[q] as char);
            q += 1;
        }
        if len_str.is_empty() || q >= text.len() || text[q] != b':' {
            pos = find(b"F=", p + 2);
            continue;
        }
        let len = usize::from_str_radix(&len_str, 16).unwrap_or(0);
        let data_start = q + 1;
        let data_end = data_start + len;
        if data_end > frame.len() {
            break;
        }
        let data = &frame[data_start..data_end];
        match code {
            FIELD_DEPT if len >= 2 => dept = le16(data, 0),
            FIELD_PLU_NO if len >= 4 => plu_no = le32(data, 0) as i32,
            FIELD_PLU_TYPE if len >= 1 => plu_type = data[0],
            FIELD_UNIT_PRICE if len >= 4 => unit_price = le32(data, 0) as i64,
            FIELD_NAME => name = encoding_rs::GBK.decode(data).0.into_owned(),
            FIELD_ITEM_CODE if len >= 4 => item_code = le32(data, 0),
            FIELD_SELL_BY_DATE if len >= 4 => sell_by_date = le32(data, 0) as i32,
            _ => {}
        }
        pos = find(b"F=", data_end);
    }
    if plu_no <= 0 {
        return None;
    }
    Some(PluItem {
        plu_no,
        name,
        weight_flag: if plu_type == PLU_TYPE_COUNT { 1 } else { 0 },
        main_group: dept,
        unit_price,
        used_by_date: sell_by_date,
        ean_code: if item_code > 0 {
            item_code.to_string()
        } else {
            String::new()
        },
        ..Default::default()
    })
}

/// 解析时间回包：取首个 `(` 前的包，提取 `Y/M/D/h/m/s={X2}.`（Y 为年-2000）。
pub fn parse_cl_time(text: &str) -> Option<chrono::NaiveDateTime> {
    let packet = text.split('(').next().unwrap_or(text);
    let field = |code: &str| -> Option<u32> {
        let pat = format!("{code}=");
        let i = packet.find(&pat)?;
        let rest = &packet[i + pat.len()..];
        let end = rest.find('.')?;
        u32::from_str_radix(rest[..end].trim(), 16).ok()
    };
    let year = field("Y")?;
    let month = field("M")?;
    let day = field("D")?;
    let hour = field("h")?;
    let minute = field("m")?;
    let second = field("s")?;
    chrono::NaiveDate::from_ymd_opt(2000 + year as i32, month, day)
        .and_then(|d| d.and_hms_opt(hour, minute, second))
}

// ---------------------------------------------------------------------------
// 驱动
// ---------------------------------------------------------------------------

pub struct CasDriver;

impl CasDriver {
    async fn generate_frames_via_bridge(
        &self,
        device: &ScaleDevice,
        list: &[PluItem],
    ) -> Result<Vec<Vec<u8>>, DriverError> {
        let tools = tools_dir().ok_or_else(|| {
            DriverError::Unsupported("凯士工具目录未配置（需 CL-Works Pro 的 CasComm.dll / CasLib.dll / config）".into())
        })?;
        let tmp = std::env::temp_dir();
        let json_file = tmp.join(format!("scaleplex-cas-plu-{}.json", std::process::id()));
        let out_bin = tmp.join(format!("scaleplex-cas-frames-{}.bin", std::process::id()));
        std::fs::write(&json_file, build_plu_json(list))
            .map_err(|e| DriverError::Io(e.to_string()))?;
        let script = build_plu_frame_script(
            &tools.display().to_string(),
            &json_file.display().to_string(),
            &out_bin.display().to_string(),
            &device.ip,
        );
        let timeout = FRAME_GEN_BASE_TIMEOUT_MS + FRAME_GEN_PER_PLU_TIMEOUT_MS * list.len() as u64;
        let envs = vec![
            ("SCALEPLEX_CAS_TOOLS", tools.display().to_string()),
            ("SCALEPLEX_DATA_DIR", tools::data_dir().display().to_string()),
            ("SCALEPLEX_CAS_IP", device.ip.clone()),
        ];
        let tools_str = tools.display().to_string();
        let res = tokio::task::spawn_blocking(move || {
            let _ = tools_str;
            run_ps(&script, &envs, timeout)
        })
        .await
        .map_err(|e| DriverError::Io(format!("帧生成线程失败：{e}")))?;
        let r = match res {
            Ok((code, out)) => {
                if code != 0 || !out.contains("FRAMES_OK") {
                    Err(DriverError::Protocol(format!(
                        "凯士帧生成失败 (exit={code}): {}",
                        out.chars().take(300).collect::<String>()
                    )))
                } else {
                    Ok(())
                }
            }
            Err(e) => Err(DriverError::Timeout(format!("凯士帧生成失败：{e}"))),
        };
        let result = match r {
            Ok(()) => std::fs::read(&out_bin)
                .map(|b| parse_frame_stream(&b))
                .map_err(|e| DriverError::Io(e.to_string())),
            Err(e) => Err(e),
        };
        let _ = std::fs::remove_file(&json_file);
        let _ = std::fs::remove_file(&out_bin);
        result
    }

    async fn generate_date_frames_via_bridge(
        &self,
        device: &ScaleDevice,
        include_download: bool,
    ) -> Result<Vec<Vec<u8>>, DriverError> {
        let tools = tools_dir().ok_or_else(|| {
            DriverError::Unsupported("凯士工具目录未配置（需 CL-Works Pro 的 CasComm.dll / CasLib.dll）".into())
        })?;
        let out_bin = std::env::temp_dir().join(format!(
            "scaleplex-cas-date-frames-{}.bin",
            std::process::id()
        ));
        let proto = protocol_type_of(&device.model);
        let script = build_date_frame_script(
            &tools.display().to_string(),
            include_download,
            &out_bin.display().to_string(),
            &device.ip,
            device.effective_port(),
            proto,
        );
        let envs = vec![
            ("SCALEPLEX_CAS_TOOLS", tools.display().to_string()),
            ("SCALEPLEX_DATA_DIR", tools::data_dir().display().to_string()),
        ];
        let res = tokio::task::spawn_blocking(move || run_ps(&script, &envs, DATE_GEN_TIMEOUT_MS))
            .await
            .map_err(|e| DriverError::Io(format!("时间帧线程失败：{e}")))?;
        match res {
            Ok((code, out)) if code == 0 && out.contains("FRAMES_OK") => {
                let bin = std::fs::read(&out_bin).map_err(|e| DriverError::Io(e.to_string()))?;
                let _ = std::fs::remove_file(&out_bin);
                Ok(parse_frame_stream(&bin))
            }
            Ok((code, out)) => {
                let _ = std::fs::remove_file(&out_bin);
                Err(DriverError::Protocol(format!(
                    "凯士时间帧生成失败 (exit={code}): {}",
                    out.chars().take(300).collect::<String>()
                )))
            }
            Err(e) => {
                let _ = std::fs::remove_file(&out_bin);
                Err(DriverError::Timeout(format!("凯士时间帧生成失败：{e}")))
            }
        }
    }

    async fn probe_online(&self, device: &ScaleDevice) -> Result<bool, DriverError> {
        let tools = tools_dir().ok_or_else(|| {
            DriverError::Unsupported("凯士工具目录未配置（需 CasComm.dll）".into())
        })?;
        if !tools.join("config").join("plustruct.str").is_file() {
            return Err(DriverError::Unsupported(
                "凯士工具目录缺少 config/plustruct.str（帧生成 schema 依赖）".into(),
            ));
        }
        let script = build_probe_script(
            &tools.display().to_string(),
            &device.ip,
            device.effective_port(),
            protocol_type_of(&device.model),
        );
        let res = tokio::task::spawn_blocking(move || run_ps(&script, &[], PROBE_TIMEOUT_MS))
            .await
            .map_err(|e| DriverError::Io(format!("探测线程失败：{e}")))?;
        match res {
            Ok((code, out)) => {
                if code != 0 {
                    return Err(DriverError::Protocol(format!(
                        "凯士在线探测失败 (exit={code}): {}",
                        out.chars().take(200).collect::<String>()
                    )));
                }
                Ok(out.contains("CAS_ONLINE=True") || out.contains("CAS_ONLINE=1"))
            }
            Err(e) => Err(DriverError::Timeout(format!("凯士在线探测失败：{e}"))),
        }
    }
}

/// 读直到出现 `marker`（超时返回已收数据）。
async fn read_until(
    stream: &mut TcpStream,
    marker: &str,
    timeout_ms: u64,
) -> Result<Vec<u8>, DriverError> {
    let deadline = tokio::time::Instant::now() + Duration::from_millis(timeout_ms);
    let mut acc: Vec<u8> = Vec::new();
    let mut buf = [0u8; 4096];
    loop {
        let remain = deadline.saturating_duration_since(tokio::time::Instant::now());
        if remain.is_zero() {
            return Ok(acc);
        }
        match tokio::time::timeout(remain.min(Duration::from_millis(500)), stream.read(&mut buf))
            .await
        {
            Ok(Ok(0)) => return Ok(acc),
            Ok(Ok(n)) => {
                acc.extend_from_slice(&buf[..n]);
                if acc.windows(marker.len()).any(|w| w == marker.as_bytes()) {
                    return Ok(acc);
                }
            }
            Ok(Err(e)) => return Err(DriverError::Io(e.to_string())),
            Err(_) => continue,
        }
    }
}

/// 读取一条 `W02A` 回帧：由 `L{hex}:` 载荷长度精确读满。
async fn read_upload_frame(stream: &mut TcpStream, timeout_ms: u64) -> Option<Vec<u8>> {
    let deadline = tokio::time::Instant::now() + Duration::from_millis(timeout_ms);
    let mut acc: Vec<u8> = Vec::new();
    let mut buf = [0u8; 4096];
    loop {
        if let Some(l_idx) = acc.iter().position(|&b| b == b'L') {
            if let Some(colon_rel) = acc[l_idx..].iter().position(|&b| b == b':') {
                let colon = l_idx + colon_rel;
                if let Ok(len_str) = std::str::from_utf8(&acc[l_idx + 1..colon]) {
                    if let Ok(payload_len) = usize::from_str_radix(len_str, 16) {
                        if payload_len > 0 && acc.len() >= colon + 1 + payload_len {
                            acc.truncate(colon + 1 + payload_len);
                            return Some(acc);
                        }
                    }
                }
            }
        }
        let remain = deadline.saturating_duration_since(tokio::time::Instant::now());
        if remain.is_zero() {
            return None;
        }
        match tokio::time::timeout(remain.min(Duration::from_millis(500)), stream.read(&mut buf))
            .await
        {
            Ok(Ok(0)) => return None,
            Ok(Ok(n)) => acc.extend_from_slice(&buf[..n]),
            Ok(Err(_)) => return None,
            Err(_) => continue,
        }
    }
}

#[async_trait]
impl ScaleDriver for CasDriver {
    fn brand(&self) -> ScaleBrand {
        ScaleBrand::Cas
    }

    async fn status(&self, device: &ScaleDevice) -> Result<ScaleStatus, DriverError> {
        let _guard = bridge_lock().lock().await;
        let online = self.probe_online(device).await.unwrap_or(false);
        Ok(ScaleStatus {
            online,
            model: if device.model.is_empty() {
                "CL5200".into()
            } else {
                device.model.clone()
            },
            channel: if online { "CL-Works:20304".into() } else { String::new() },
            channel_detail: "CL-Works 官方库协议探测".into(),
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
        let frames = self.generate_frames_via_bridge(device, plus).await?;
        let mut stream = crate::net::tcp_connect(&device.ip, device.effective_port(), 5000)
            .await
            .map_err(DriverError::Connect)?;
        let mut ok = 0usize;
        let mut errors = Vec::new();
        for (index, frame) in frames.iter().enumerate() {
            for _ in 0..8 {
                stream
                    .write_all(frame)
                    .await
                    .map_err(|e| DriverError::Io(e.to_string()))?;
                let _ = stream.flush().await;
                tokio::time::sleep(Duration::from_millis(FRAME_GAP_MS)).await;
            }
            let resp = read_until(&mut stream, "W02:", RESPONSE_TIMEOUT_MS).await?;
            let text = String::from_utf8_lossy(&resp);
            if text.contains("W02:O") {
                ok += 1;
            } else {
                errors.push(BatchError {
                    device_id: device.id,
                    plu_no: plus.get(index).map(|p| p.plu_no),
                    message: format!("凯士未确认 (期望 W02:O): {}", text.chars().take(80).collect::<String>()),
                });
            }
        }
        Ok(BatchResult {
            total: plus.len(),
            success: ok,
            failed: plus.len() - ok,
            errors,
        })
    }

    async fn upload_plu(&self, device: &ScaleDevice) -> Result<Vec<PluItem>, DriverError> {
        let mut stream = crate::net::tcp_connect(&device.ip, device.effective_port(), 5000)
            .await
            .map_err(DriverError::Connect)?;
        let mut result = Vec::new();
        let mut empty_run = 0;
        for plu_no in 1..=MAX_UPLOAD_PLU {
            let req = format!("R02F01{plu_no:06X},00\n");
            stream
                .write_all(req.as_bytes())
                .await
                .map_err(|e| DriverError::Io(e.to_string()))?;
            let _ = stream.flush().await;
            let Some(frame) = read_upload_frame(&mut stream, RESPONSE_TIMEOUT_MS).await else {
                break;
            };
            let text = String::from_utf8_lossy(&frame);
            if !text.starts_with("W02A") {
                break;
            }
            if text.starts_with("W02AF4240") {
                empty_run += 1;
                if empty_run >= EMPTY_RUN_STOP {
                    break;
                }
            } else {
                empty_run = 0;
                if let Some(p) = parse_cas_plu_frame(&frame) {
                    result.push(p);
                }
            }
        }
        Ok(result)
    }

    async fn read_trade_log(&self, _device: &ScaleDevice) -> Result<Vec<TradeRecord>, DriverError> {
        Err(DriverError::Unsupported(
            "凯士流水回收待接入（Cl5k.Report / SaleTransaction）".into(),
        ))
    }

    async fn sync_time(&self, device: &ScaleDevice) -> Result<(), DriverError> {
        let _guard = bridge_lock().lock().await;
        let frames = self.generate_date_frames_via_bridge(device, true).await?;
        let frame = frames
            .last()
            .cloned()
            .ok_or_else(|| DriverError::Protocol("凯士同步帧生成失败".into()))?;
        let mut stream = crate::net::tcp_connect(&device.ip, device.effective_port(), 5000)
            .await
            .map_err(DriverError::Connect)?;
        for _ in 0..8 {
            stream
                .write_all(&frame)
                .await
                .map_err(|e| DriverError::Io(e.to_string()))?;
            let _ = stream.flush().await;
            tokio::time::sleep(Duration::from_millis(FRAME_GAP_MS)).await;
        }
        let resp = read_until(&mut stream, "W45", RESPONSE_TIMEOUT_MS).await?;
        let text = String::from_utf8_lossy(&resp);
        if !text.contains("W45:O") {
            return Err(DriverError::Protocol(format!(
                "凯士时间同步未确认 (期望 W45:O): {}",
                text.chars().take(80).collect::<String>()
            )));
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn frame_stream_parse() {
        let mut bin = Vec::new();
        bin.extend_from_slice(&3i32.to_le_bytes());
        bin.extend_from_slice(&[1, 2, 3]);
        bin.extend_from_slice(&2i32.to_le_bytes());
        bin.extend_from_slice(&[9, 8]);
        let frames = parse_frame_stream(&bin);
        assert_eq!(vec![vec![1u8, 2, 3], vec![9, 8]], frames);
    }

    #[test]
    fn parses_w02a_frame() {
        // 最小样例：W02A + F=01.57,02: + dept(1) + F=02.4C,04: + plu(4) + F=0A.53,06: + 名称
        let mut f: Vec<u8> = Vec::new();
        f.extend_from_slice(b"W02A");
        f.extend_from_slice(b"F=01.57,02:");
        f.extend_from_slice(&2u16.to_le_bytes());
        f.extend_from_slice(b"F=02.4C,04:");
        f.extend_from_slice(&7u32.to_le_bytes());
        f.extend_from_slice(b"F=04.42,01:");
        f.push(0x02);
        f.extend_from_slice(b"F=06.4C,04:");
        f.extend_from_slice(&1990u32.to_le_bytes());
        let name = encoding_rs::GBK.encode("苹果").0;
        f.extend_from_slice(format!("F=0A.53,{:02X}:", name.len()).as_bytes());
        f.extend_from_slice(&name);
        f.push(0x00); // BCC
        let p = parse_cas_plu_frame(&f).expect("应能解析");
        assert_eq!(7, p.plu_no);
        assert_eq!("苹果", p.name);
        assert_eq!(2, p.main_group);
        assert_eq!(1990, p.unit_price);
        assert_eq!(1, p.weight_flag);
    }

    #[test]
    fn cl_time_parse() {
        let t = "W45F01,001L042:Y=1A.M=0C.D=10.h=09.m=26.s=35.(BCC)";
        let t2 = "xY=1A.M=0C.D=10.h=09.m=26.s=35.";
        let dt = parse_cl_time(t).unwrap();
        // 字段均为十六进制：D=10→16 日、m=26→38 分、s=35→53 秒
        assert_eq!("2026-12-16 09:38:53", dt.format("%Y-%m-%d %H:%M:%S").to_string());
        assert!(parse_cl_time(t2).is_some());
    }

    #[test]
    fn protocol_types() {
        assert_eq!(5200, protocol_type_of("CL5200"));
        assert_eq!(5210, protocol_type_of("CL5200J"));
        assert_eq!(5000, protocol_type_of("CL5000"));
        assert_eq!(5010, protocol_type_of("cl5000j"));
        assert_eq!(5500, protocol_type_of("CL5500"));
        assert_eq!(7000, protocol_type_of("CL7000"));
        assert_eq!(5200, protocol_type_of(""));
    }
}
