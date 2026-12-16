//! 子进程执行工具（带超时捕获输出），用于各品牌 PowerShell / SDK 桥接。

use std::io::Read;
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

/// 运行命令并捕获合并输出（stdout+stderr），超时强杀。
/// 返回 `(exit_code, output_text)`；输出按 UTF-8 解码，失败退 GBK（Windows 控制台默认）。
pub fn run_capture(mut cmd: Command, timeout_ms: u64) -> Result<(i32, String), String> {
    cmd.stdout(Stdio::piped()).stderr(Stdio::piped()).stdin(Stdio::null());
    let mut child = cmd.spawn().map_err(|e| format!("启动进程失败：{e}"))?;
    let mut out_pipe = child.stdout.take();
    let mut err_pipe = child.stderr.take();
    let out_thread = std::thread::spawn(move || {
        let mut buf = Vec::new();
        if let Some(p) = out_pipe.as_mut() {
            let _ = p.read_to_end(&mut buf);
        }
        buf
    });
    let err_thread = std::thread::spawn(move || {
        let mut buf = Vec::new();
        if let Some(p) = err_pipe.as_mut() {
            let _ = p.read_to_end(&mut buf);
        }
        buf
    });
    let deadline = Instant::now() + Duration::from_millis(timeout_ms);
    let status = loop {
        match child.try_wait() {
            Ok(Some(s)) => break s,
            Ok(None) => {
                if Instant::now() >= deadline {
                    let _ = child.kill();
                    let _ = child.wait();
                    let _ = out_thread.join();
                    let _ = err_thread.join();
                    return Err(format!("进程超时（{timeout_ms}ms）"));
                }
                std::thread::sleep(Duration::from_millis(50));
            }
            Err(e) => {
                let _ = child.kill();
                return Err(format!("等待进程失败：{e}"));
            }
        }
    };
    let out = out_thread.join().unwrap_or_default();
    let err = err_thread.join().unwrap_or_default();
    let mut all = out;
    all.extend_from_slice(&err);
    let text = decode_console(&all);
    Ok((status.code().unwrap_or(-1), text))
}

/// 控制台输出解码：优先 UTF-8，非法则按 GBK（Windows PowerShell 5.1 默认 ANSI）。
pub fn decode_console(bytes: &[u8]) -> String {
    match std::str::from_utf8(bytes) {
        Ok(s) => s.to_string(),
        Err(_) => encoding_rs::GBK.decode(bytes).0.into_owned(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn run_capture_reads_output() {
        let mut c = Command::new("cmd");
        c.args(["/C", "echo hello-proc"]);
        let (code, text) = run_capture(c, 5000).unwrap();
        assert_eq!(0, code);
        assert!(text.contains("hello-proc"), "{text}");
    }
}
