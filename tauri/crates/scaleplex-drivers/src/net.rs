//! 通用网络小工具（UDP 请求/应答、TCP 连接超时）。

use std::time::Duration;
use tokio::net::{TcpStream, UdpSocket};

/// UDP 一次请求-应答（对应旧 `UdpClient.exchange`），超时重试 [retries] 次；
/// 全部超时返回 None。每次调用新建 socket，避免串包。
pub async fn udp_request(
    ip: &str,
    port: u16,
    payload: &[u8],
    timeout_ms: u64,
    retries: u32,
) -> Option<Vec<u8>> {
    let addr = format!("{ip}:{port}");
    let attempts = retries.max(1);
    for _ in 0..attempts {
        let Ok(sock) = UdpSocket::bind("0.0.0.0:0").await else {
            continue;
        };
        if sock.connect(&addr).await.is_err() {
            continue;
        }
        if sock.send(payload).await.is_err() {
            continue;
        }
        let mut buf = vec![0u8; 8192];
        match tokio::time::timeout(Duration::from_millis(timeout_ms), sock.recv(&mut buf)).await {
            Ok(Ok(n)) => {
                buf.truncate(n);
                return Some(buf);
            }
            _ => continue,
        }
    }
    None
}

/// 发一帧 UDP 不等应答（fire-and-forget）。
pub async fn udp_send(sock: &UdpSocket, addr: &str, payload: &[u8]) -> std::io::Result<()> {
    sock.send_to(payload, addr).await.map(|_| ())
}

/// TCP 连接（带超时）。
pub async fn tcp_connect(ip: &str, port: u16, timeout_ms: u64) -> Result<TcpStream, String> {
    match tokio::time::timeout(
        Duration::from_millis(timeout_ms),
        TcpStream::connect((ip, port)),
    )
    .await
    {
        Ok(Ok(s)) => {
            let _ = s.set_nodelay(true);
            Ok(s)
        }
        Ok(Err(e)) => Err(format!("连接 {ip}:{port} 失败：{e}")),
        Err(_) => Err(format!("连接 {ip}:{port} 超时（{timeout_ms}ms）")),
    }
}
