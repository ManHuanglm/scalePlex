//! 抓包调试（V1）：UDP 监听 + TCP 中继。捕获帧进内存环形队列，由前端轮询展示/导出。
//!
//! - UDP 监听：绑定本机端口（如 2305/5002），记录秤端推送的原始帧；
//! - TCP 中继：本机监听端口 → 秤 IP:端口，双向转发并分别记为 `tx`（本机→秤）/ `rx`（秤→本机）；
//!   把秤的上位机地址临时指向本机端口即可抓完整会话（无需管理员权限 / pcap）。

use serde::Serialize;
use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, UdpSocket};

use crate::now_ms;

/// 最多保留的帧数（超出丢弃最旧的）。
const MAX_FRAMES: usize = 4000;
/// 单帧最多保留的字节数（六边形 dump 上限，避免巨型帧占内存）。
const MAX_FRAME_BYTES: usize = 64 * 1024;

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CapturedFrame {
    pub id: i64,
    pub ts: i64,
    /// `udp` / `tcp-relay`
    pub kind: String,
    /// `rx` = 收到（秤→本机）；`tx` = 发出（本机→秤）
    pub direction: String,
    pub peer: String,
    pub len: usize,
    /// 完整帧十六进制（小写无空格；超过上限截断）
    pub hex: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct CaptureHandleInfo {
    pub id: i64,
    pub kind: String,
    pub label: String,
}

struct ActiveHandle {
    info: CaptureHandleInfo,
    stop: Arc<AtomicBool>,
}

pub struct CaptureManager {
    next_id: AtomicI64,
    next_frame: AtomicI64,
    frames: Mutex<VecDeque<CapturedFrame>>,
    active: Mutex<Vec<ActiveHandle>>,
}

impl Default for CaptureManager {
    fn default() -> Self {
        Self::new()
    }
}

impl CaptureManager {
    pub fn new() -> Self {
        CaptureManager {
            next_id: AtomicI64::new(1),
            next_frame: AtomicI64::new(1),
            frames: Mutex::new(VecDeque::new()),
            active: Mutex::new(Vec::new()),
        }
    }

    fn push(&self, kind: &str, direction: &str, peer: &str, data: &[u8]) {
        let id = self.next_frame.fetch_add(1, Ordering::SeqCst);
        let n = data.len().min(MAX_FRAME_BYTES);
        let mut hex = String::with_capacity(n * 2);
        for b in &data[..n] {
            hex.push_str(&format!("{b:02x}"));
        }
        let frame = CapturedFrame {
            id,
            ts: now_ms(),
            kind: kind.to_string(),
            direction: direction.to_string(),
            peer: peer.to_string(),
            len: data.len(),
            hex,
        };
        if let Ok(mut q) = self.frames.lock() {
            q.push_back(frame);
            while q.len() > MAX_FRAMES {
                q.pop_front();
            }
        }
    }

    pub fn frames_since(&self, since_id: i64) -> Vec<CapturedFrame> {
        match self.frames.lock() {
            Ok(q) => q.iter().filter(|f| f.id > since_id).cloned().collect(),
            Err(_) => Vec::new(),
        }
    }

    pub fn clear(&self) {
        if let Ok(mut q) = self.frames.lock() {
            q.clear();
        }
    }

    pub fn active_list(&self) -> Vec<CaptureHandleInfo> {
        self.active
            .lock()
            .map(|v| v.iter().map(|h| h.info.clone()).collect())
            .unwrap_or_default()
    }

    pub fn stop(&self, id: i64) -> bool {
        if let Ok(mut v) = self.active.lock() {
            if let Some(pos) = v.iter().position(|h| h.info.id == id) {
                let h = v.remove(pos);
                h.stop.store(true, Ordering::SeqCst);
                return true;
            }
        }
        false
    }

    pub async fn start_udp_listener(self: &Arc<Self>, port: u16) -> Result<CaptureHandleInfo, String> {
        let sock = UdpSocket::bind(("0.0.0.0", port))
            .await
            .map_err(|e| format!("绑定 UDP {port} 失败：{e}"))?;
        let info = CaptureHandleInfo {
            id: self.next_id.fetch_add(1, Ordering::SeqCst),
            kind: "udp".into(),
            label: format!("UDP 监听 :{port}"),
        };
        let stop = Arc::new(AtomicBool::new(false));
        self.active.lock().map_err(|_| "状态锁异常".to_string())?.push(ActiveHandle {
            info: info.clone(),
            stop: stop.clone(),
        });
        let mgr = self.clone();
        let kind = "udp";
        let label = info.label.clone();
        tokio::spawn(async move {
            let mut buf = vec![0u8; 65535];
            loop {
                if stop.load(Ordering::SeqCst) {
                    break;
                }
                let recv = tokio::time::timeout(Duration::from_millis(200), sock.recv_from(&mut buf)).await;
                match recv {
                    Ok(Ok((n, peer))) => {
                        mgr.push(kind, "rx", &peer.to_string(), &buf[..n]);
                    }
                    Ok(Err(_)) => break,
                    Err(_) => continue,
                }
            }
            eprintln!("[capture] {label} 已停止");
        });
        Ok(info)
    }

    /// 开始 TCP 中继：本机监听 `local_port` → 转发到 `target_ip:target_port`。
    pub async fn start_tcp_relay(
        self: &Arc<Self>,
        local_port: u16,
        target_ip: String,
        target_port: u16,
    ) -> Result<CaptureHandleInfo, String> {
        let listener = TcpListener::bind(("0.0.0.0", local_port))
            .await
            .map_err(|e| format!("绑定本机端口 {local_port} 失败：{e}"))?;
        let info = CaptureHandleInfo {
            id: self.next_id.fetch_add(1, Ordering::SeqCst),
            kind: "tcp-relay".into(),
            label: format!("TCP 中继 :{local_port} → {target_ip}:{target_port}"),
        };
        let stop = Arc::new(AtomicBool::new(false));
        self.active
            .lock()
            .map_err(|_| "状态锁异常".to_string())?
            .push(ActiveHandle {
                info: info.clone(),
                stop: stop.clone(),
            });
        let mgr = self.clone();
        let label = info.label.clone();
        tokio::spawn(async move {
            loop {
                if stop.load(Ordering::SeqCst) {
                    break;
                }
                let accepted = tokio::time::timeout(Duration::from_millis(200), listener.accept()).await;
                let Ok(Ok((client, client_addr))) = accepted else {
                    continue;
                };
                let mgr2 = mgr.clone();
                let target = format!("{target_ip}:{target_port}");
                tokio::spawn(async move {
                    let server = match tokio::time::timeout(
                        Duration::from_millis(3000),
                        tokio::net::TcpStream::connect(&target),
                    )
                    .await
                    {
                        Ok(Ok(s)) => s,
                        _ => return,
                    };
                    let _ = client.set_nodelay(true);
                    let _ = server.set_nodelay(true);
                    let (mut cr, mut cw) = client.into_split();
                    let (mut sr, mut sw) = server.into_split();
                    let client_peer = client_addr.to_string();
                    let target_peer = target.clone();
                    let m1 = mgr2.clone();
                    let m2 = mgr2.clone();
                    let tx = tokio::spawn(async move {
                        let mut buf = vec![0u8; 16384];
                        loop {
                            let Ok(n) = cr.read(&mut buf).await else { break };
                            if n == 0 {
                                break;
                            }
                            m1.push("tcp-relay", "tx", &target_peer, &buf[..n]);
                            if sw.write_all(&buf[..n]).await.is_err() {
                                break;
                            }
                        }
                        let _ = sw.shutdown().await;
                    });
                    let rx = tokio::spawn(async move {
                        let mut buf = vec![0u8; 16384];
                        loop {
                            let Ok(n) = sr.read(&mut buf).await else { break };
                            if n == 0 {
                                break;
                            }
                            m2.push("tcp-relay", "rx", &client_peer, &buf[..n]);
                            if cw.write_all(&buf[..n]).await.is_err() {
                                break;
                            }
                        }
                        let _ = cw.shutdown().await;
                    });
                    let _ = tokio::join!(tx, rx);
                });
            }
            eprintln!("[capture] {label} 已停止");
        });
        Ok(info)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn udp_capture_records_frames() {
        let mgr = Arc::new(CaptureManager::new());
        let info = mgr.start_udp_listener(0).await.unwrap();
        // 端口 0 会被随机分配：从 label 里不好拿；重新绑定固定测试端口更简单
        mgr.stop(info.id);
        let port = 34567u16;
        let info = mgr.start_udp_listener(port).await.unwrap();
        let client = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        client.send_to(&[1u8, 2, 3, 4], ("127.0.0.1", port)).await.unwrap();
        tokio::time::sleep(Duration::from_millis(120)).await;
        let frames = mgr.frames_since(0);
        assert!(!frames.is_empty(), "应捕获 UDP 帧");
        assert_eq!("udp", frames[0].kind);
        assert_eq!("rx", frames[0].direction);
        assert_eq!("01020304", frames[0].hex);
        mgr.stop(info.id);
        mgr.clear();
        assert!(mgr.frames_since(0).is_empty());
    }

    #[tokio::test]
    async fn tcp_relay_forwards_and_records_both_directions() {
        // 目标回声服务
        let echo = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let echo_port = echo.local_addr().unwrap().port();
        tokio::spawn(async move {
            while let Ok((mut s, _)) = echo.accept().await {
                tokio::spawn(async move {
                    let mut buf = [0u8; 1024];
                    while let Ok(n) = s.read(&mut buf).await {
                        if n == 0 {
                            break;
                        }
                        let _ = s.write_all(&buf[..n]).await;
                    }
                });
            }
        });
        let mgr = Arc::new(CaptureManager::new());
        let local_port = 34568u16;
        let info = mgr.start_tcp_relay(local_port, "127.0.0.1".into(), echo_port).await.unwrap();
        let mut c = tokio::net::TcpStream::connect(("127.0.0.1", local_port)).await.unwrap();
        tokio::time::sleep(Duration::from_millis(80)).await;
        c.write_all(b"HELLO").await.unwrap();
        let mut buf = [0u8; 16];
        let n = tokio::time::timeout(Duration::from_millis(1500), c.read(&mut buf)).await.unwrap().unwrap();
        assert_eq!(b"HELLO", &buf[..n]);
        tokio::time::sleep(Duration::from_millis(120)).await;
        let frames = mgr.frames_since(0);
        assert!(frames.iter().any(|f| f.direction == "tx" && f.hex == "48454c4c4f"), "应记录 TX：{frames:?}");
        assert!(frames.iter().any(|f| f.direction == "rx" && f.hex == "48454c4c4f"), "应记录 RX：{frames:?}");
        mgr.stop(info.id);
    }
}
