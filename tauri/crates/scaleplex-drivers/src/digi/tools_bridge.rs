//! 寺冈官方 TWS.exe（TCPDriver）与 SMScale.dll 桥接（移植自 Kotlin `DigiToolsBridge`）。
//!
//! - `TWS RDFL <文件号> <IP> <端口>` 读整文件（输出 `IP.文件号.DAT`，每行一条记录）；
//! - `TWS RDR <文件号> <记录号> <IP> <端口>` 读单条记录；
//! - `TWS DELF <文件号> <IP> <端口>` 删除秤上文件；`DELR <文件号> <记录号> <IP> <端口>` 删单条；
//! - 结果文件 `result` 每行 `IP:文件号:结果`（0=成功，-3=无记录，见错误码表）；
//! - PLU 下发：`SMScale.dll` `DownloadPLUtoScales(csv, ips)` + `GetScaleStatus()` 轮询（32 位 PS）。

use std::collections::{HashMap, HashSet};
use std::path::{Path, PathBuf};
use std::process::Command;

use scaleplex_core::TradeRecord;

use super::receipt;
use crate::proc::{decode_console, run_capture};
use crate::tools;
use crate::DriverError;

/// PLU 文件号：25H。
pub const PLU_FILE_NO: i32 = 0x25;

fn tools_path() -> Option<PathBuf> {
    tools::tools_dir("digi").filter(|d| d.join("TWS.exe").is_file())
}

pub fn is_configured() -> bool {
    tools_path().is_some()
}

pub fn describe_result(code: i32) -> &'static str {
    match code {
        0 => "成功",
        -1 => "打开文件错误",
        -2 => "打开网络错误",
        -3 => "机器上无记录",
        -4 => "机器上无空间",
        -5 => "机器未定义错误",
        -6 => "文件数据错误",
        _ => "未知错误",
    }
}

fn dat_files(dir: &Path) -> HashSet<String> {
    let mut out = HashSet::new();
    if let Ok(rd) = std::fs::read_dir(dir) {
        for e in rd.flatten() {
            let name = e.file_name().to_string_lossy().to_string();
            if name.to_uppercase().ends_with(".DAT") {
                out.insert(name.to_uppercase());
            }
        }
    }
    out
}

/// 执行一条 TWS 命令。返回 `(结果码列表, 下载的数据文件)`。
pub fn run_tws_blocking(args: &[&str], timeout_ms: u64) -> Result<(Vec<i32>, Option<PathBuf>), DriverError> {
    let tools = tools_path().ok_or_else(|| {
        DriverError::Unsupported("寺冈工具目录未配置（需 TWS.exe / SMScale.dll）".into())
    })?;
    let tws = tools.join("TWS.exe");
    let before = dat_files(&tools);
    let mut cmd = Command::new(&tws);
    cmd.args(args).current_dir(&tools);
    let (code, output) = run_capture(cmd, timeout_ms).map_err(|e| {
        if e.contains("超时") {
            DriverError::Timeout(format!("TWS 命令超时: {}", args.join(" ")))
        } else {
            DriverError::Io(e)
        }
    })?;
    eprintln!(
        "[digi tws] {} -> exit={} output={}",
        args.join(" "),
        code,
        output.chars().take(200).collect::<String>()
    );
    let result_file = tools.join("result");
    let codes: Vec<i32> = if result_file.is_file() {
        let text = decode_console(&std::fs::read(&result_file).unwrap_or_default());
        text.lines()
            .filter(|l| !l.trim().is_empty())
            .filter_map(|l| l.rsplit(':').next().and_then(|v| v.trim().parse::<i32>().ok()))
            .collect()
    } else {
        Vec::new()
    };
    // 新生成的 .DAT 文件（取最新修改）
    let mut dat_file: Option<PathBuf> = None;
    if let Ok(rd) = std::fs::read_dir(&tools) {
        let mut best: Option<(std::time::SystemTime, PathBuf)> = None;
        for e in rd.flatten() {
            let name = e.file_name().to_string_lossy().to_string();
            if !name.to_uppercase().ends_with(".DAT") || before.contains(&name.to_uppercase()) {
                continue;
            }
            let p = e.path();
            if let Ok(meta) = e.metadata() {
                let mt = meta.modified().unwrap_or(std::time::UNIX_EPOCH);
                if best.as_ref().map(|(t, _)| mt > *t).unwrap_or(true) {
                    best = Some((mt, p));
                }
            }
        }
        dat_file = best.map(|(_, p)| p);
    }
    Ok((codes, dat_file))
}

async fn run_tws_async(args: &[&str], timeout_ms: u64) -> Result<(Vec<i32>, Option<PathBuf>), DriverError> {
    let owned: Vec<String> = args.iter().map(|s| s.to_string()).collect();
    tokio::task::spawn_blocking(move || {
        let refs: Vec<&str> = owned.iter().map(|s| s.as_str()).collect();
        run_tws_blocking(&refs, timeout_ms)
    })
    .await
    .map_err(|e| DriverError::Io(format!("TWS 线程失败：{e}")))?
}

/// 在线探测：读 PLU 文件第 1 条记录；`0` / `-1` / `-3` 视为在线。
pub async fn check_online(ip: &str, port: u16) -> bool {
    let port_s = port.to_string();
    let args = ["RDR", "37", "1", ip, &port_s];
    let Ok((codes, _)) = run_tws_async(&args, 15_000).await else {
        return false;
    };
    codes.iter().any(|&c| c == 0 || c == -1 || c == -3)
}

/// 删除秤上指定文件（如 PLU 文件 25H = 清空 PLU）。
pub async fn delete_file(file_no: i32, ip: &str, port: u16) -> Result<(), DriverError> {
    let file_s = file_no.to_string();
    let port_s = port.to_string();
    let args = ["DELF", &file_s, ip, &port_s];
    let (codes, _) = run_tws_async(&args, 60_000).await?;
    if !codes.is_empty() && !codes.contains(&0) {
        let desc: Vec<String> = codes.iter().map(|&c| format!("{} {c}", describe_result(c))).collect();
        return Err(DriverError::Protocol(format!(
            "删除文件 {file_no} 失败: {}",
            desc.join(",")
        )));
    }
    Ok(())
}

/// 删除秤上指定文件的单条记录（`TWS DELR <文件号> <记录号> <IP> <端口>`）。
pub async fn delete_record(file_no: i32, record_no: i32, ip: &str, port: u16) -> Result<(), DriverError> {
    let file_s = file_no.to_string();
    let rec_s = record_no.to_string();
    let port_s = port.to_string();
    let args = ["DELR", &file_s, &rec_s, ip, &port_s];
    let (codes, _) = run_tws_async(&args, 30_000).await?;
    if !codes.is_empty() && !codes.contains(&0) {
        let desc: Vec<String> = codes.iter().map(|&c| format!("{} {c}", describe_result(c))).collect();
        return Err(DriverError::Protocol(format!(
            "删除记录 {record_no} 失败: {}",
            desc.join(",")
        )));
    }
    Ok(())
}

/// 读取流水明细文件（0x51）并解析为交易记录。
pub async fn read_receipt_detail(ip: &str, port: u16, device_id: i64) -> Result<Vec<TradeRecord>, DriverError> {
    let file_s = receipt::RECEIPT_DETAIL_FILE_NO.to_string();
    let port_s = port.to_string();
    let args = ["RDFL", &file_s, ip, &port_s];
    let (codes, dat_file) = run_tws_async(&args, 120_000).await?;
    let ok = codes.contains(&0);
    if !ok {
        if !codes.is_empty() && codes.iter().all(|&c| c == -3) {
            return Ok(Vec::new());
        }
        let desc: Vec<String> = codes.iter().map(|&c| format!("{} {c}", describe_result(c))).collect();
        return Err(DriverError::Protocol(format!(
            "读取流水失败: {}",
            desc.join(",")
        )));
    }
    match dat_file {
        None => Ok(Vec::new()),
        Some(p) => {
            let text = decode_console(&std::fs::read(&p).unwrap_or_default());
            let lines: Vec<String> = text.lines().map(|s| s.to_string()).collect();
            Ok(receipt::parse_lines(&lines, device_id, &HashMap::new()))
        }
    }
}

/// 运行一个 TWS 读取并返回解析后的 PLU 列表与是否「无记录(-3)」。
pub async fn read_plu_file(ip: &str, port: u16) -> Result<(Vec<i32>, Option<PathBuf>, bool), DriverError> {
    let file_s = PLU_FILE_NO.to_string();
    let port_s = port.to_string();
    let args = ["RDFL", &file_s, ip, &port_s];
    let (codes, dat) = run_tws_async(&args, 120_000).await?;
    let no_records = codes.contains(&-3);
    Ok((codes, dat, no_records))
}

// ---------------------------------------------------------------------------
// SMScale.dll 下发（32 位 PowerShell）
// ---------------------------------------------------------------------------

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

fn build_plu_bridge_script(dll_path: &str, csv_path: &str, ips: &str) -> String {
    format!(
        r#"$ErrorActionPreference = 'Stop'
Add-Type -TypeDefinition @"
using System;
using System.Runtime.InteropServices;
public static class DigiScaleApi {{
    [DllImport(@"__DLL__", CharSet = CharSet.Ansi, CallingConvention = CallingConvention.StdCall)]
    public static extern int DownloadPLUtoScales(string csvFile, string scaleIps);
    [DllImport(@"__DLL__", CharSet = CharSet.Ansi, CallingConvention = CallingConvention.StdCall)]
    public static extern IntPtr GetScaleStatus();
}}
"@
$null1 = [DigiScaleApi]::DownloadPLUtoScales('__CSV__', '__IPS__')
$deadline = (Get-Date).AddSeconds(120)
$last = ''
while ((Get-Date) -lt $deadline) {{
    Start-Sleep -Seconds 2
    $ptr = [DigiScaleApi]::GetScaleStatus()
    $status = [System.Runtime.InteropServices.Marshal]::PtrToStringAnsi($ptr)
    if ($status) {{
        Write-Output $status
        if ($status -eq $last) {{ break }}
        $last = $status
    }}
}}
exit 0
"#
    )
    .replace("__DLL__", &esc_single(dll_path))
    .replace("__CSV__", &esc_single(csv_path))
    .replace("__IPS__", &esc_single(ips))
}

/// PLU 下发：官方 SMScale.dll（`DownloadPLUtoScales(csv, ips)`），轮询 `GetScaleStatus()`。
/// 返回 `ip → 结果码`。
pub async fn download_plu_via_dll(
    csv_file: &Path,
    ips: &[String],
    timeout_ms: u64,
) -> Result<HashMap<String, i32>, DriverError> {
    let tools = tools::tools_dir("digi").ok_or_else(|| {
        DriverError::Unsupported("寺冈工具目录未配置（需 SMScale.dll）".into())
    })?;
    let dll = tools.join("SMScale.dll");
    if !dll.is_file() {
        return Err(DriverError::Unsupported(format!(
            "SMScale.dll 不存在: {}",
            dll.display()
        )));
    }
    if !csv_file.is_file() {
        return Err(DriverError::Io(format!(
            "PLU CSV 不存在: {}",
            csv_file.display()
        )));
    }
    let script = build_plu_bridge_script(
        &dll.display().to_string(),
        &csv_file.display().to_string(),
        &ips.join(","),
    );
    let ps1 = std::env::temp_dir().join(format!("scaleplex-digi-plu-{}.ps1", std::process::id()));
    std::fs::write(&ps1, script.as_bytes()).map_err(|e| DriverError::Io(e.to_string()))?;
    let mut cmd = Command::new(powershell32());
    cmd.args(["-NoProfile", "-ExecutionPolicy", "Bypass", "-File"])
        .arg(&ps1)
        .current_dir(&tools);
    let r = tokio::task::spawn_blocking(move || {
        let res = run_capture(cmd, timeout_ms);
        let _ = std::fs::remove_file(&ps1);
        res
    })
    .await
    .map_err(|e| DriverError::Io(format!("下发布线线程失败：{e}")))?;
    let (code, output) = match r {
        Ok(v) => v,
        Err(e) => return Err(DriverError::Timeout(format!("PLU 下发失败：{e}"))),
    };
    if code != 0 {
        return Err(DriverError::Protocol(format!(
            "SMScale.dll 调用失败 (exit={code}): {}",
            output.chars().take(300).collect::<String>()
        )));
    }
    let mut map = HashMap::new();
    for line in output.lines() {
        let line = line.trim();
        if !line.contains("::") {
            continue;
        }
        let ip = line.split(':').next().unwrap_or("").to_string();
        let code = line
            .rsplit(':')
            .next()
            .and_then(|v| v.trim().parse::<i32>().ok())
            .unwrap_or(-99);
        map.insert(ip, code);
    }
    Ok(map)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn describe_codes() {
        assert_eq!("成功", describe_result(0));
        assert_eq!("机器上无记录", describe_result(-3));
        assert_eq!("打开网络错误", describe_result(-2));
    }

    #[test]
    fn bridge_script_substitutes() {
        let s = build_plu_bridge_script(r"C:\t\SMScale.dll", r"C:\t\a.csv", "192.168.0.55");
        assert!(s.contains(r"DownloadPLUtoScales('C:\t\a.csv', '192.168.0.55')"));
        assert!(s.contains("SMScale.dll"));
        assert!(s.contains("GetScaleStatus"));
    }
}
