//! 寺冈 SM-5100 系（b 族：SM-110N STE57+ / SM-120 / SM-5100）官方 `SMScaleAPI.dll` 桥接。
//!
//! 移植自 Kotlin `DigiSm5100Bridge`：
//! - `ConnectScale(ip, port)`：端口 = **2000 + IP 最后一段**（SMScaleAPI.xls）；
//! - `SendLPlu(s, LabelPLU*)` 逐条下发；`RDPluFAsLabel(s, RecordNo, LabelPLU*)` 按记录号回收
//!   （RecordNo 从 0 开始：先单独读 0 号，再 1..N）；
//! - `DelPluRecord` / `DelPluFile` / `SyncDateTime` / `ReadReceiptDetail` / `DelReceiptDetailRD`；
//! - 读操作 0x00=成功，写操作 **0x06=成功**；
//! - 32 位 DLL：用 SysWOW64 的 32 位 PowerShell + 内嵌 C# P/Invoke，纯 ASCII 脚本。
//!
//! ⚠ UP 回读在读完秤端有效槽位后 32 位 DLL 会 native 崩溃（0xC0000005）；脚本已逐条
//! Flush，崩溃前落盘的完整结构按「部分结果」返回（detail 前缀 `up-partial`）。

use std::path::PathBuf;
use std::process::Command;
use std::time::Duration;

use super::plu_codec;
use crate::proc::run_capture;
use crate::tools;
use crate::DriverError;

pub const DLL_NAME: &str = "SMScaleAPI.dll";
pub const DLL_SUBDIR: &str = "SM5100DLL&Demo";
pub const WRITE_OK: i32 = 6;
pub const MAX_UP_RECORDS: i32 = 500;
pub const UP_PARTIAL_PREFIX: &str = "up-partial";
pub const RECEIPT_BUFFER_SIZE: usize = 512;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Mode {
    Down,
    Up,
    DelRecord,
    DelAll,
    Time,
    Probe,
    Receipt,
    DelReceipt,
}

impl Mode {
    fn name(self) -> &'static str {
        match self {
            Mode::Down => "down",
            Mode::Up => "up",
            Mode::DelRecord => "delrecord",
            Mode::DelAll => "delall",
            Mode::Time => "time",
            Mode::Probe => "probe",
            Mode::Receipt => "receipt",
            Mode::DelReceipt => "delreceipt",
        }
    }
}

#[derive(Debug, Clone, Default)]
pub struct SessionResult {
    pub connected: bool,
    pub ok: bool,
    pub detail: String,
    pub record_count: i32,
    pub plus_nos: String,
}

/// SMScaleAPI.dll 路径：`SM5100DLL&Demo/` 子目录优先，其次工具目录根。
pub fn dll_path() -> Option<PathBuf> {
    let tools = tools::tools_dir("digi")?;
    let in_sub = tools.join(DLL_SUBDIR).join(DLL_NAME);
    if in_sub.is_file() {
        return Some(in_sub);
    }
    let in_root = tools.join(DLL_NAME);
    if in_root.is_file() {
        return Some(in_root);
    }
    None
}

pub fn is_configured() -> bool {
    dll_path().is_some()
}

/// 通讯端口 = 2000 + IP 最后一段。
pub fn port_of(ip: &str) -> Result<u16, String> {
    let last = ip.trim().rsplit('.').next().unwrap_or("");
    last.parse::<u16>()
        .map(|v| 2000 + v)
        .map_err(|_| format!("无法解析秤 IP 最后一段: {ip}"))
}

/// 纯 TCP 在线探测（不加载 32 位 DLL，避免 native 崩溃）。
pub async fn probe_tcp(ip: &str, connect_timeout_ms: u64, read_timeout_ms: u64) -> SessionResult {
    let Ok(port) = port_of(ip) else {
        return SessionResult {
            connected: false,
            ok: false,
            detail: format!("IP 无法解析: {ip}"),
            ..Default::default()
        };
    };
    let connect_ms = connect_timeout_ms.clamp(300, 5000);
    match crate::net::tcp_connect(ip, port, connect_ms).await {
        Ok(mut stream) => {
            use tokio::io::AsyncReadExt;
            let mut b = [0u8; 1];
            let n = tokio::time::timeout(
                Duration::from_millis(read_timeout_ms.clamp(100, 2000)),
                stream.read(&mut b),
            )
            .await
            .ok()
            .and_then(|r| r.ok());
            let detail = match n {
                Some(k) if k > 0 => format!("{ip}:{port} 可连且有应答"),
                _ => format!("{ip}:{port} 端口可达（无主动应答）"),
            };
            SessionResult {
                connected: true,
                ok: true,
                detail,
                ..Default::default()
            }
        }
        Err(e) => SessionResult {
            connected: false,
            ok: false,
            detail: e,
            ..Default::default()
        },
    }
}

/// UP 输出文件里完整 LabelPLU 结构的条数（崩溃时只保留完整块）。
pub fn partial_up_count(file: Option<&PathBuf>) -> i32 {
    match file {
        Some(p) if p.is_file() => std::fs::metadata(p)
            .map(|m| (m.len() as usize / plu_codec::STRUCT_SIZE) as i32)
            .unwrap_or(0),
        _ => 0,
    }
}

fn powershell32() -> PathBuf {
    let wow = PathBuf::from(r"C:\Windows\SysWOW64\WindowsPowerShell\v1.0\powershell.exe");
    if wow.is_file() {
        wow
    } else {
        PathBuf::from(r"C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe")
    }
}

fn esc_single(s: &str) -> String {
    s.replace('\'', "''")
}

/// 生成桥接脚本（**纯 ASCII**：PowerShell 5.1 会把无 BOM 的 UTF-8 按 ANSI 读，中文会乱码）。
pub fn build_script(
    dll_path: &str,
    ip: &str,
    mode: Mode,
    data_path: &str,
    record_no: i32,
) -> String {
    let port = port_of(ip).unwrap_or(0);
    let struct_size = plu_codec::STRUCT_SIZE;
    let mode_init: String = match mode {
        Mode::Down => format!(
            r#"$bytes = [System.IO.File]::ReadAllBytes('{data}')
$size = {size}
if (($bytes.Length % $size) -ne 0) {{ throw "PLU stream size ($($bytes.Length)) is not a multiple of $size" }}
$count = $bytes.Length / $size
$sent = 0
for ($i = 0; $i -lt $count; $i++) {{
    $chunk = New-Object byte[] $size
    [Array]::Copy($bytes, ($i * $size), $chunk, 0, $size)
    $r = [SmApi]::SendLPlu($s, $chunk)
    if ($r -ne 0 -and $r -ne {write_ok}) {{ throw "SendLPlu record $($i+1) failed ret=$r" }}
    $sent++
}}
Write-Output ('{{"connected":true,"ret":0,"count":' + $sent + ',"detail":"down"}}')"#,
            data = esc_single(data_path),
            size = struct_size,
            write_ok = WRITE_OK,
        ),
        Mode::Up => format!(
            r#"$fs = [System.IO.File]::Create('{data}')
$bw = New-Object System.IO.BinaryWriter($fs)
$size = {size}
$buf = New-Object byte[] $size
$n = 0
$pluNos = ''
$r0 = [SmApi]::RDPluFAsLabel($s, 0, $buf)
if ($r0 -eq 0) {{
    $p0 = [BitConverter]::ToInt32($buf, 0)
    if ($p0 -gt 0 -and $p0 -lt 999900) {{
        $bw.Write($buf)
        $bw.Flush()
        $n++
        $pluNos = '' + $p0
    }}
}}
$recNo = 1
while ($true) {{
    [Array]::Clear($buf, 0, $size)
    $r = [SmApi]::RDPluFAsLabel($s, $recNo, $buf)
    if ($r -ne 0) {{ break }}
    $pluNo = [BitConverter]::ToInt32($buf, 0)
    if ($pluNo -le 0 -or $pluNo -ge 999900) {{ break }}
    $bw.Write($buf)
    $bw.Flush()
    $n++
    if ($pluNos -eq '') {{ $pluNos = '' + $pluNo }} else {{ $pluNos = $pluNos + ',' + $pluNo }}
    $recNo++
    if ($n -ge {max_rec}) {{ break }}
}}
$bw.Flush(); $bw.Close(); $fs.Close()
Write-Output ('{{"connected":true,"ret":0,"count":' + $n + ',"detail":"up","plus":"' + $pluNos + '"}}')"#,
            data = esc_single(data_path),
            size = struct_size,
            max_rec = MAX_UP_RECORDS,
        ),
        Mode::DelRecord => format!(
            r#"$r = [SmApi]::DelPluRecord($s, {rec})
if ($r -ne 0 -and $r -ne {write_ok}) {{ throw "DelPluRecord({rec}) failed ret=$r" }}
Write-Output '{{"connected":true,"ret":0,"detail":"delRecord"}}'"#,
            rec = record_no,
            write_ok = WRITE_OK,
        ),
        Mode::DelAll => format!(
            r#"$r = [SmApi]::DelPluFile($s)
if ($r -ne 0 -and $r -ne {write_ok}) {{ throw "DelPluFile failed ret=$r" }}
Write-Output '{{"connected":true,"ret":0,"detail":"delAll"}}'"#,
            write_ok = WRITE_OK,
        ),
        Mode::DelReceipt => format!(
            r#"$r = [SmApi]::DelReceiptDetailRD($s, {rec})
if ($r -ne 0 -and $r -ne {write_ok}) {{ throw "DelReceiptDetailRD({rec}) failed ret=$r" }}
Write-Output '{{"connected":true,"ret":0,"detail":"delReceipt"}}'"#,
            rec = record_no,
            write_ok = WRITE_OK,
        ),
        Mode::Time => format!(
            r#"$r = [SmApi]::SyncDateTime($s)
if ($r -ne 0 -and $r -ne {write_ok}) {{ throw "SyncDateTime failed ret=$r" }}
Write-Output '{{"connected":true,"ret":0,"detail":"time"}}'"#,
            write_ok = WRITE_OK,
        ),
        Mode::Probe => format!(
            r#"$buf = New-Object byte[] {size}
$r = -1
if ($s.ToInt64() -gt 0) {{ $r = [SmApi]::RDPluFAsLabel($s, 1, $buf) }}
if ($s.ToInt64() -gt 0 -and $r -ne -1) {{ Write-Output ('{{"connected":true,"ret":' + $r + ',"detail":"probe"}}') }} else {{ Write-Output ('{{"connected":false,"ret":' + $r + ',"detail":"probe api fail"}}') }}"#,
            size = struct_size,
        ),
        Mode::Receipt => format!(
            r#"$fs = [System.IO.File]::Create('{data}')
$bw = New-Object System.IO.BinaryWriter($fs)
$buf = New-Object byte[] {buf_size}
$n = 0
$last = 0
for ($rec = 1; $rec -le 2000; $rec++) {{
    [Array]::Clear($buf, 0, {buf_size})
    $r = [SmApi]::ReadReceiptDetail($s, $rec, $buf)
    if ($r -ne 0) {{ $last = $r; break }}
    $bw.Write($buf, 0, {buf_size})
    $n++
}}
$bw.Flush(); $bw.Close(); $fs.Close()
Write-Output ('{{"connected":true,"ret":0,"count":' + $n + ',"detail":"receipt last=' + $last + '"}}')"#,
            data = esc_single(data_path),
            buf_size = RECEIPT_BUFFER_SIZE,
        ),
    };

    format!(
        r#"$ErrorActionPreference = 'Stop'
Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;
public static class SmApi {{
    [DllImport(@"__DLL__", CharSet = CharSet.Ansi)]
    public static extern IntPtr ConnectScale(string ip, int port);
    [DllImport(@"__DLL__")]
    public static extern int CloseConnect(IntPtr s);
    [DllImport(@"__DLL__")]
    public static extern int SendLPlu(IntPtr s, byte[] plu);
    [DllImport(@"__DLL__")]
    public static extern int RDPluFAsLabel(IntPtr s, int recordNo, byte[] plu);
    [DllImport(@"__DLL__")]
    public static extern int DelPluRecord(IntPtr s, int recordNo);
    [DllImport(@"__DLL__")]
    public static extern int DelPluFile(IntPtr s);
    [DllImport(@"__DLL__")]
    public static extern int SyncDateTime(IntPtr s);
    [DllImport(@"__DLL__")]
    public static extern int ReadReceiptDetail(IntPtr s, int recordNo, byte[] data);
    [DllImport(@"__DLL__")]
    public static extern int DelReceiptDetailRD(IntPtr s, int recordNo);
}}
"@
$s = [SmApi]::ConnectScale('__IP__', __PORT__)
try {{
__MODE__
}} finally {{
    if ($s -ne [IntPtr]::Zero -and $s.ToInt64() -gt 0) {{ $null = [SmApi]::CloseConnect($s) }}
}}
exit 0
"#
    )
    .replace("__DLL__", dll_path)
    .replace("__IP__", &esc_single(ip))
    .replace("__PORT__", &port.to_string())
    .replace("__MODE__", &mode_init)
}

fn json_int(json: &str, key: &str) -> i32 {
    let pat = format!("\"{key}\":");
    let Some(i) = json.find(&pat) else { return 0 };
    let rest = &json[i + pat.len()..];
    let end = rest
        .find(|c: char| !c.is_ascii_digit() && c != '-')
        .unwrap_or(rest.len());
    rest[..end].parse().unwrap_or(0)
}

fn json_str(json: &str, key: &str) -> String {
    let pat = format!("\"{key}\":\"");
    let Some(i) = json.find(&pat) else { return String::new() };
    let rest = &json[i + pat.len()..];
    match rest.find('"') {
        Some(e) => rest[..e].to_string(),
        None => String::new(),
    }
}

pub fn parse_result(json: &str) -> SessionResult {
    SessionResult {
        connected: json.contains("\"connected\":true"),
        ok: json_int(json, "ret") == 0,
        detail: json_str(json, "detail"),
        record_count: json_int(json, "count"),
        plus_nos: json_str(json, "plus"),
    }
}

/// 执行一个连接会话（阻塞；异步调用方用 `spawn_blocking` 或 [`execute`]）。
pub fn execute_blocking(
    ip: &str,
    mode: Mode,
    data_file: Option<&PathBuf>,
    record_no: i32,
    timeout_ms: u64,
) -> Result<SessionResult, DriverError> {
    let dll = dll_path().ok_or_else(|| {
        DriverError::Unsupported(format!(
            "SM5100 SMScaleAPI.dll 未找到（寺冈工具目录下 {DLL_SUBDIR}\\{DLL_NAME} 或根目录）"
        ))
    })?;
    let tools_dir = tools::tools_dir("digi").unwrap_or_else(|| dll.parent().unwrap_or(std::path::Path::new(".")).to_path_buf());
    let data_path = data_file.map(|p| p.display().to_string()).unwrap_or_default();
    let script = build_script(&dll.display().to_string(), ip, mode, &data_path, record_no);
    let ps1 = std::env::temp_dir().join(format!(
        "scaleplex-sm5100-{}-{}.ps1",
        mode.name(),
        std::process::id()
    ));
    std::fs::write(&ps1, script.as_bytes()).map_err(|e| DriverError::Io(e.to_string()))?;
    let mut cmd = Command::new(powershell32());
    cmd.args(["-NoProfile", "-ExecutionPolicy", "Bypass", "-File"])
        .arg(&ps1)
        .current_dir(&tools_dir);
    let r = run_capture(cmd, timeout_ms);
    let _ = std::fs::remove_file(&ps1);
    let (code, output) = match r {
        Ok(v) => v,
        Err(e) => return Err(DriverError::Timeout(format!("SMScaleAPI 会话失败：{e}"))),
    };
    if code != 0 {
        // UP：32 位 DLL 读完最后一个有效槽位后再调会 native 崩溃；已落盘结构仍有效
        if mode == Mode::Up {
            let partial = partial_up_count(data_file);
            if partial > 0 {
                return Ok(SessionResult {
                    connected: true,
                    ok: true,
                    detail: format!("{UP_PARTIAL_PREFIX}(bridge crashed after {partial} records)"),
                    record_count: partial,
                    plus_nos: String::new(),
                });
            }
        }
        return Err(DriverError::Protocol(format!(
            "SMScaleAPI 调用失败 (exit={code}): {}",
            output.chars().take(300).collect::<String>()
        )));
    }
    let json = output
        .lines()
        .map(|l| l.trim())
        .find(|l| l.starts_with('{'))
        .ok_or_else(|| {
            DriverError::Protocol(format!(
                "SMScaleAPI 桥接无结果: {}",
                output.chars().take(200).collect::<String>()
            ))
        })?;
    Ok(parse_result(json))
}

pub async fn execute(
    ip: &str,
    mode: Mode,
    data_file: Option<PathBuf>,
    record_no: i32,
    timeout_ms: u64,
) -> Result<SessionResult, DriverError> {
    let ip = ip.to_string();
    tokio::task::spawn_blocking(move || {
        execute_blocking(&ip, mode, data_file.as_ref(), record_no, timeout_ms)
    })
    .await
    .map_err(|e| DriverError::Io(format!("桥接线程失败：{e}")))?
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn port_is_2000_plus_last_octet() {
        assert_eq!(2055, port_of("192.168.0.55").unwrap());
        assert_eq!(2233, port_of("192.168.0.233").unwrap());
        assert!(port_of("not-an-ip").is_err());
    }

    #[test]
    fn script_contains_api_and_mode() {
        let s = build_script(r"C:\tools\SMScaleAPI.dll", "192.168.0.55", Mode::Down, r"C:\tmp\a.bin", 0);
        assert!(s.contains("SendLPlu"));
        assert!(s.contains("ConnectScale('192.168.0.55', 2055)"));
        assert!(s.contains(r"ReadAllBytes('C:\tmp\a.bin')"));
        assert!(s.contains("5284"));
        // 纯 ASCII（PowerShell 5.1 无 BOM 按 ANSI 读）
        assert!(s.is_ascii());
        let up = build_script(r"C:\t\SMScaleAPI.dll", "192.168.0.55", Mode::Up, r"C:\tmp\u.bin", 0);
        assert!(up.contains("RDPluFAsLabel($s, 0, $buf)"));
        assert!(up.contains("up\""));
    }

    #[test]
    fn parse_session_json() {
        let r = parse_result(r#"{"connected":true,"ret":0,"count":3,"detail":"up","plus":"1,2,3"}"#);
        assert!(r.connected && r.ok);
        assert_eq!(3, r.record_count);
        assert_eq!("1,2,3", r.plus_nos);
        let del = parse_result(r#"{"connected":true,"ret":0,"detail":"delRecord"}"#);
        assert!(del.connected && del.ok);
    }
}
