//! MTScaleAPI.dll 桥接（32 位 PowerShell + P/Invoke）。
//!
//! 64 位 Tauri 进程无法直接加载 32 位 `MTScaleAPI.dll`，沿用 Kotlin 版验证过的方案：
//! 生成纯 ASCII 的 `.ps1`（`ExecuteTaskInFileW` Unicode/stdcall），用 `SysWOW64` 下的
//! 32 位 Windows PowerShell 执行，工作目录切到 DLL 所在目录（依赖与 `MTScaleKey.config` 同目录）。
//!
//! **无服务直连**：`MTScaleKey.config` 的 `<GeneralSettings>` 必须有 `<ServerUsed>false</ServerUsed>`
//! （MTScaleKey 运行时可能把它挪到 LogSettings，导致 `ServiceError / CheckServerInfo Error`，
//! 见 2026-12-10 现场），每次执行前都会就地修补。

use std::fs;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

use super::xml;

pub const SERVER_PORT: u16 = 9898;

/// 无服务直连必需的同目录依赖（缺一即退化为 ConnectServer/ServiceError）。
pub const REQUIRED_DLLS: &[&str] = &[
    "MTCommonScaleAPI.dll",
    "MTScaleKeyData.dll",
    "MTSTDData.dll",
    "MTXML.dll",
    "TransferEth.dll",
    "TransferData.dll",
    "CheckOnline.dll",
    "MTScalebCom.dll",
];

/// 数据目录：与 Tauri 主程序约定一致（`%LOCALAPPDATA%\ScalePlex`）。
pub fn default_data_dir() -> PathBuf {
    if let Some(v) = std::env::var_os("SCALEPLEX_DATA_DIR") {
        return PathBuf::from(v);
    }
    if let Some(local) = std::env::var_os("LOCALAPPDATA") {
        return PathBuf::from(local).join("ScalePlex");
    }
    std::env::temp_dir().join("ScalePlex")
}

pub fn dll_dir(data_dir: &Path) -> PathBuf {
    data_dir.join("tools").join("mettler")
}

pub fn dll_path(data_dir: &Path) -> PathBuf {
    if let Some(v) = std::env::var_os("SCALEPLEX_MT_DLL") {
        return PathBuf::from(v);
    }
    dll_dir(data_dir).join("MTScaleAPI.dll")
}

fn powershell32() -> PathBuf {
    let wow = PathBuf::from(r"C:\Windows\SysWOW64\WindowsPowerShell\v1.0\powershell.exe");
    if wow.is_file() {
        wow
    } else {
        PathBuf::from(r"C:\Windows\System32\WindowsPowerShell\v1.0\powershell.exe")
    }
}

/// 把 `resources/tools/mettler` 释放到 `<data_dir>/tools/mettler`（缺失或大小不同才复制）。
///
/// 源目录按优先级尝试：环境变量 `SCALEPLEX_MT_TOOLS` → exe 同级 `resources/tools/mettler`
/// （Tauri 打包后资源） → 开发目录（`CARGO_MANIFEST_DIR/../../src-tauri/resources/tools/mettler`）。
pub fn deploy_tools(data_dir: &Path) -> PathBuf {
    let target = dll_dir(data_dir);
    let mut sources: Vec<PathBuf> = Vec::new();
    if let Some(v) = std::env::var_os("SCALEPLEX_MT_TOOLS") {
        sources.push(PathBuf::from(v));
    }
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            sources.push(dir.join("resources").join("tools").join("mettler"));
            sources.push(dir.join("tools").join("mettler"));
        }
    }
    sources.push(
        PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("..")
            .join("..")
            .join("src-tauri")
            .join("resources")
            .join("tools")
            .join("mettler"),
    );

    let Some(src) = sources.into_iter().find(|s| s.join("MTScaleAPI.dll").is_file()) else {
        return target;
    };
    let _ = fs::create_dir_all(&target);
    if let Ok(entries) = fs::read_dir(&src) {
        for e in entries.flatten() {
            let from = e.path();
            if !from.is_file() {
                continue;
            }
            let Some(name) = from.file_name() else { continue };
            let to = target.join(name);
            let is_config = name == "MTScaleKey.config";
            let need = match fs::metadata(&to) {
                Err(_) => true,
                Ok(meta) => {
                    // 配置由 MTScaleKey 运行时改写：只在缺失时释放，之后由 ensure_direct_mode 就地修
                    !is_config && meta.len() != fs::metadata(&from).map(|m| m.len()).unwrap_or(0)
                }
            };
            if need {
                let _ = fs::copy(&from, &to);
            }
        }
    }
    target
}

/// 保证 `MTScaleKey.config` 的 `<GeneralSettings>` 段里有 `<ServerUsed>false</ServerUsed>`。
///
/// 只补这一项，不动 MTScaleKey 写入的其它参数（DeviceID/BackupDir/日志设置）。
/// 返回是否修改了文件。字节级保真（Latin-1 映射）避免改动 BOM/编码。
pub fn ensure_direct_mode(dir: &Path) -> bool {
    let cfg = dir.join("MTScaleKey.config");
    let Ok(raw) = fs::read(&cfg) else { return false };
    let text: String = raw.iter().map(|&b| b as char).collect();
    let Some(open) = text.find("<GeneralSettings>") else { return false };
    let body_start = open + "<GeneralSettings>".len();
    let Some(rel_end) = text[body_start..].find("</GeneralSettings>") else { return false };
    let body_end = body_start + rel_end;
    let body = &text[body_start..body_end];

    let fixed: String = if body.contains("<ServerUsed>true</ServerUsed>") {
        body.replace("<ServerUsed>true</ServerUsed>", "<ServerUsed>false</ServerUsed>")
    } else if body.contains("<ServerUsed>") {
        body.to_string()
    } else {
        format!("{}\r\n      <ServerUsed>false</ServerUsed>\r\n    ", body.trim_end())
    };
    if fixed == body {
        return false;
    }
    let mut out = String::with_capacity(text.len() + 64);
    out.push_str(&text[..body_start]);
    out.push_str(&fixed);
    out.push_str(&text[body_end..]);
    let bytes: Vec<u8> = out.chars().map(|c| c as u8).collect();
    let _ = fs::write(&cfg, bytes);
    true
}

fn build_script(dll_path: &str, task_id: &str, input_file: &str, output_file: &str) -> String {
    format!(
        "$ErrorActionPreference = 'Stop'\r\nAdd-Type -TypeDefinition @\"\r\nusing System;\r\nusing System.Runtime.InteropServices;\r\npublic static class MTScaleKeyApi {{\r\n    [DllImport(@\"{dll_path}\", CharSet = CharSet.Unicode, CallingConvention = CallingConvention.StdCall)]\r\n    public static extern bool ExecuteTaskInFileW(string taskId, string inputFile, string outputFile, bool synch);\r\n    [DllImport(@\"{dll_path}\", CharSet = CharSet.Unicode, CallingConvention = CallingConvention.StdCall)]\r\n    public static extern void Release();\r\n}}\r\n\"@\r\n$ok = [MTScaleKeyApi]::ExecuteTaskInFileW('{task_id}', '{input_file}', '{output_file}', $true)\r\nWrite-Output ('EXEC=' + $ok)\r\n[MTScaleKeyApi]::Release()\r\nexit 0\r\n"
    )
}

/// 同步执行一次 MTScaleKey 任务（阻塞；在 async 里应放到 `spawn_blocking`）。
///
/// 返回 TaskResult.xml 路径（`<dllDir>/Data/<taskId>/Output/TaskResult.xml` 或 taskDir 下）。
pub fn execute_task(task_dir: &Path, task_id: &str, timeout_ms: u64) -> Result<PathBuf, String> {
    let data_dir = default_data_dir();
    deploy_tools(&data_dir);
    let dir = dll_dir(&data_dir);
    let dll = dll_path(&data_dir);
    if !dll.is_file() {
        return Err(format!(
            "MTScaleAPI.dll 不存在: {} （请把 MTScaleKey 工具链放到该目录）",
            dll.display()
        ));
    }
    ensure_direct_mode(dll.parent().unwrap_or(&dir));

    let task_file = task_dir.join("Task.xml");
    if !task_file.is_file() {
        return Err(format!("Task.xml 不存在: {}", task_file.display()));
    }
    let result_file = task_dir.join("TaskResult.xml");
    let _ = fs::remove_file(&result_file);

    let dll_str = dll.to_string_lossy().to_string();
    let task_id_s = task_id.to_string();
    let input_s = task_file.to_string_lossy().to_string();
    let output_s = result_file.to_string_lossy().to_string();
    if !dll_str.is_ascii() || !input_s.is_ascii() || !output_s.is_ascii() || !task_id_s.is_ascii() {
        return Err(format!(
            "桥接路径含非 ASCII 字符，32 位 PowerShell 无法解析: {dll_str}"
        ));
    }

    let ps1 = task_dir.join("bridge.ps1");
    fs::write(
        &ps1,
        build_script(&dll_str, &task_id_s, &input_s, &output_s),
    )
    .map_err(|e| format!("写 bridge.ps1 失败: {e}"))?;

    let ps = powershell32();
    if !ps.is_file() {
        return Err(format!("未找到 Windows PowerShell: {}", ps.display()));
    }

    let mut child = Command::new(&ps)
        .args(["-NoProfile", "-ExecutionPolicy", "Bypass", "-File"])
        .arg(&ps1)
        .current_dir(dll.parent().unwrap_or(&dir))
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .map_err(|e| format!("启动 32 位 PowerShell 失败: {e}"))?;

    let deadline = Instant::now() + Duration::from_millis(timeout_ms);
    let status = loop {
        match child.try_wait() {
            Ok(Some(st)) => break st,
            Ok(None) => {
                if Instant::now() >= deadline {
                    let _ = child.kill();
                    return Err(format!("MTScaleKey 任务执行超时 ({timeout_ms}ms)"));
                }
                std::thread::sleep(Duration::from_millis(50));
            }
            Err(e) => return Err(format!("等待桥接进程失败: {e}")),
        }
    };
    let out = child
        .wait_with_output()
        .map_err(|e| format!("收集桥接输出失败: {e}"))?;
    let output = String::from_utf8_lossy(&out.stdout).to_string()
        + &String::from_utf8_lossy(&out.stderr).to_string();
    if !status.success() {
        return Err(format!(
            "MTScaleKey 桥接调用失败 (exit={}): {}",
            status.code().unwrap_or(-1),
            output.chars().take(300).collect::<String>()
        ));
    }

    // EXEC=False 不代表失败（同步调用可能提前返回，任务仍在 DLL 后台线程），以 TaskStatus 为准
    let result = await_result(&task_id_s, dll.parent().unwrap_or(&dir), task_dir, timeout_ms)?;
    let text = fs::read_to_string(&result).unwrap_or_default();
    if text.contains("ConnectServer Error") {
        let missing: Vec<&str> = REQUIRED_DLLS
            .iter()
            .copied()
            .filter(|n| !dll.parent().unwrap_or(&dir).join(n).is_file())
            .collect();
        return Err(if missing.is_empty() {
            format!(
                "秤通讯组件未就绪：请确认 MTScaleKey.config 里 ServerUsed=false（无服务直连），或启动 MTScaleKey 服务（localhost:{SERVER_PORT}）"
            )
        } else {
            format!(
                "托利多 DLL 依赖缺失（{}）：请把 MTScaleKey「无服务调用 Dll」整套文件复制到 {}",
                missing.join(", "),
                dll.parent().unwrap_or(&dir).display()
            )
        });
    }
    Ok(result)
}

fn await_result(
    task_id: &str,
    dll_dir: &Path,
    task_dir: &Path,
    timeout_ms: u64,
) -> Result<PathBuf, String> {
    let deadline = Instant::now() + Duration::from_millis(timeout_ms);
    let candidates = [
        dll_dir.join("Data").join(task_id).join("Output").join("TaskResult.xml"),
        task_dir.join("TaskResult.xml"),
    ];
    let mut last_status: Option<String> = None;
    loop {
        for f in &candidates {
            let Ok(text) = fs::read_to_string(f) else { continue };
            let Some(status) = xml::tag_text(&text, "TaskStatus") else { continue };
            last_status = Some(status.clone());
            if status == "Complete" || status == "Error" {
                return Ok(f.clone());
            }
        }
        if Instant::now() >= deadline {
            break;
        }
        std::thread::sleep(Duration::from_millis(200));
    }
    let detail = last_status
        .map(|s| format!("最后状态 {s}"))
        .unwrap_or_else(|| "未产生结果文件".into());
    Err(format!("托利多任务超时（{timeout_ms}ms，{detail}）"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ensure_direct_mode_injects_into_general_settings() {
        let dir = std::env::temp_dir().join(format!("mtcfg-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let cfg = dir.join("MTScaleKey.config");
        fs::write(
            &cfg,
            "<Configuration><MTScaleKey><GeneralSettings><DeviceID>MTScaleKey</DeviceID></GeneralSettings><LogSettings><ServerUsed>false</ServerUsed></LogSettings></MTScaleKey></Configuration>",
        )
        .unwrap();
        assert!(ensure_direct_mode(&dir));
        let text = fs::read_to_string(&cfg).unwrap();
        let gs = &text[text.find("<GeneralSettings>").unwrap()..text.find("</GeneralSettings>").unwrap()];
        assert!(gs.contains("<ServerUsed>false</ServerUsed>"), "GeneralSettings 必须带 false: {gs}");
        // 再调一次不应改动
        assert!(!ensure_direct_mode(&dir));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn ensure_direct_mode_flips_true_and_keeps_other_fields() {
        let dir = std::env::temp_dir().join(format!("mtcfg-test2-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let cfg = dir.join("MTScaleKey.config");
        fs::write(
            &cfg,
            "<Configuration><GeneralSettings><ServerUsed>true</ServerUsed><DeviceID>X</DeviceID></GeneralSettings></Configuration>",
        )
        .unwrap();
        assert!(ensure_direct_mode(&dir));
        let text = fs::read_to_string(&cfg).unwrap();
        assert!(text.contains("<ServerUsed>false</ServerUsed>"));
        assert!(text.contains("<DeviceID>X</DeviceID>"));
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn bridge_script_is_pure_ascii_and_calls_entry() {
        let script = build_script(r"C:\tools\MTScaleAPI.dll", "20261216090000123", r"C:\t\Task.xml", r"C:\t\TaskResult.xml");
        assert!(script.is_ascii());
        assert!(script.contains("ExecuteTaskInFileW"));
        assert!(script.contains("StdCall"));
        assert!(script.contains("Release()"));
    }

    /// 真实 DLL 冒烟：需要本机有托利多工具链（src-tauri/resources/tools/mettler）。
    /// 用 `cargo test -p scaleplex-drivers real_dll_check_online -- --ignored --nocapture` 运行。
    /// 目标用 127.0.0.1（无秤）验证「DLL 加载 + 任务执行 + TaskResult 产出」整条链路。
    #[test]
    #[ignore = "需要本机 MTScaleAPI.dll（真实 DLL 冒烟）"]
    fn real_dll_check_online() {
        let data = default_data_dir();
        let tools = deploy_tools(&data);
        assert!(tools.join("MTScaleAPI.dll").is_file(), "工具链未释放到 {}", tools.display());
        let task_id = super::xml::new_task_id();
        let task_dir = std::env::temp_dir().join(format!("scaleplex-mt{task_id}"));
        std::fs::create_dir_all(&task_dir).unwrap();
        let d = [super::xml::DeviceRef { id: 999, ip: "127.0.0.1", port: 3001, model: "bCom" }];
        std::fs::write(task_dir.join("DeviceList.xml"), super::xml::build_device_list_xml(&d, &[], 2)).unwrap();
        std::fs::write(
            task_dir.join("Task.xml"),
            super::xml::build_task_xml(&task_id, super::xml::TASK_TYPE_CHECK_ONLINE, "DeviceList.xml"),
        )
        .unwrap();
        let r = execute_task(&task_dir, &task_id, 20_000).unwrap();
        let text = std::fs::read_to_string(&r).unwrap();
        println!("RESULT_FILE={}\n{}", r.display(), text);
        let parsed = super::xml::parse_task_result_xml(&text);
        assert!(!parsed.is_empty() || text.contains("TaskStatus"), "应产出 TaskResult: {text}");
    }
}
