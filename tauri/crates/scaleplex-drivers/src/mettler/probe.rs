//! 托利多 b 族 / RL00 直连在线探测（对齐 Kotlin `MettlerArtsProbe`）。
//!
//! 对 3001 端口做应用层探测：b 族 ARTS/XML 会回应 `<ARTSCommonHeader>`；
//! RL00 等老机型不回应但会保持 TCP 连接 —— 端口可连即视为可达。

use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

pub const PORT: u16 = 3001;
const PROBE_FRAME: &[u8] = b"<Message/>\r\n";

#[derive(Debug, Clone)]
pub struct ProbeResult {
    pub alive: bool,
    pub protocol: &'static str,
    pub detail: String,
}

pub async fn probe(ip: &str, connect_timeout_ms: u64, read_timeout_ms: u64) -> ProbeResult {
    let ip = ip.trim();
    if ip.is_empty() {
        return ProbeResult { alive: false, protocol: "", detail: "IP 为空".into() };
    }
    let ct = connect_timeout_ms.clamp(300, 5000);
    let rt = read_timeout_ms.clamp(300, 5000);
    let addr = format!("{ip}:{PORT}");
    let stream = match tokio::time::timeout(Duration::from_millis(ct), TcpStream::connect(&addr)).await {
        Ok(Ok(s)) => s,
        Ok(Err(e)) => {
            return ProbeResult { alive: false, protocol: "", detail: format!("连接失败: {e}") };
        }
        Err(_) => {
            return ProbeResult { alive: false, protocol: "", detail: "连接超时".into() };
        }
    };
    let (mut rd, mut wr) = stream.into_split();
    if let Err(e) = wr.write_all(PROBE_FRAME).await {
        return ProbeResult { alive: false, protocol: "", detail: format!("写入探测帧失败: {e}") };
    }
    let _ = wr.flush().await;
    let mut buf = [0u8; 512];
    let n = match tokio::time::timeout(Duration::from_millis(rt), rd.read(&mut buf)).await {
        Ok(Ok(n)) => n,
        _ => 0,
    };
    if n > 0 {
        let text = String::from_utf8_lossy(&buf[..n]).to_string();
        if text.contains("<ARTSCommonHeader") {
            let code = error_code(&text)
                .map(|c| format!("({c})"))
                .unwrap_or_default();
            return ProbeResult {
                alive: true,
                protocol: "ARTS",
                detail: format!("ARTS 应答 {code}").trim().to_string(),
            };
        }
        return ProbeResult {
            alive: true,
            protocol: "TCP",
            detail: "3001 有应答（非 ARTS）".into(),
        };
    }
    ProbeResult {
        alive: true,
        protocol: "TCP",
        detail: "3001 端口可达（无协议应答）".into(),
    }
}

/// 取 ARTS 应答里的业务错误码（1001=报文非法，1002=缺 ARTSCommonHeader）。
pub fn error_code(text: &str) -> Option<String> {
    super::xml::tag_text(text, "Code")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extracts_error_code() {
        let text = r#"<Message><ARSResponse><Code>1002</Code></ARSResponse></Message>"#;
        assert_eq!(Some("1002".to_string()), error_code(text));
        assert_eq!(None, error_code("<Message/>"));
    }

    #[tokio::test]
    async fn probe_empty_ip_is_offline() {
        let r = probe("  ", 1000, 1000).await;
        assert!(!r.alive);
    }
}
