//! 托利多（METTLER TOLEDO）UDP 5001 刷机驱动（bCom / RL00 等：`UDPFlashCHS` 同款协议）。
//!
//! 移植自 Kotlin `MettlerUdpFlasher`（2026-12-05/07 真机抓包标定）：
//! - 请求帧：`[seq u16 LE][1024 字节数据]`（**必须 1026 字节**，短帧会让秤 stack overflow）；
//! - 应答帧：bCom = `[06]`（1 字节）、RL00/SM100 = `[06][seq u16 LE]`（3 字节）；
//! - 串行（窗口 1）；每 64KB 边界秤擦除下一页要 ~262ms，首超 400ms；
//! - 超时阶梯 `400/800/1600/3200/4000/4000/4000`（累计 ~18s，扛住秤 7.9s 停顿）；
//! - 重发过的块先 drain 掉迟到应答，避免 1 字节 ACK 错位。

use std::time::{Duration, Instant};
use tokio::net::UdpSocket;

pub const PORT: u16 = 5001;
pub const FRAME_PAYLOAD: usize = 1024;
pub const BLOCK_SIZE: usize = 1024;
const ACK_LEAD: u8 = 0x06;

/// 默认数据帧等待阶梯（毫秒）。
pub const ACK_TIMEOUT_STEPS: &[u64] = &[400, 800, 1600, 3200, 4000, 4000, 4000];
/// 头两帧（身份帧/Flash 参数帧）等待阶梯。
pub const FIRST_FRAME_TIMEOUT_STEPS: &[u64] = &[1200, 1200, 1500, 2000, 3000, 4000];

#[derive(Debug, Clone)]
pub struct Progress {
    pub seq: i32,
    pub total: i32,
    pub phase: String,
}

impl Progress {
    pub fn percent(&self) -> i32 {
        if self.total <= 0 {
            0
        } else {
            100 * (self.seq + 1) / self.total
        }
    }
}

#[derive(Debug, Clone, Default)]
pub struct FlashResult {
    pub ok: bool,
    pub frames: i32,
    pub error: String,
    pub elapsed_ms: u64,
    pub retransmits: i32,
}

impl FlashResult {
    pub fn elapsed_sec(&self) -> f64 {
        self.elapsed_ms as f64 / 1000.0
    }
}

/// 总帧数（1KB 整块）。
pub fn frame_count(file_size: i64) -> i32 {
    if file_size <= 0 {
        0
    } else {
        ((file_size + BLOCK_SIZE as i64 - 1) / BLOCK_SIZE as i64) as i32
    }
}

/// 取第 `seq` 帧的 1024 字节，越界补 `0xFF`。
pub fn frame_data(bytes: &[u8], seq: i32) -> Vec<u8> {
    let offset = seq as usize * BLOCK_SIZE;
    let mut out = vec![0xFFu8; FRAME_PAYLOAD];
    if offset >= bytes.len() {
        return out;
    }
    let n = FRAME_PAYLOAD.min(bytes.len() - offset);
    out[..n].copy_from_slice(&bytes[offset..offset + n]);
    out
}

/// 执行一次刷机（异步；进度通过回调上报）。
pub async fn flash<F: FnMut(Progress)>(
    ip: &str,
    bytes: &[u8],
    port: u16,
    timeout_steps: &[u64],
    first_frame_steps: &[u64],
    mut on_progress: F,
) -> FlashResult {
    let total = frame_count(bytes.len() as i64);
    if total <= 0 {
        return FlashResult {
            ok: false,
            frames: 0,
            error: "固件文件为空".into(),
            ..Default::default()
        };
    }
    eprintln!("METTLER flash {ip}:{port} size={} frames={total}", bytes.len());
    let t0 = Instant::now();
    let elapsed_ms = || t0.elapsed().as_millis() as u64;
    let mut retransmits = 0i32;

    let addr = format!("{ip}:{port}");
    let Ok(sock) = UdpSocket::bind("0.0.0.0:0").await else {
        return FlashResult {
            ok: false,
            error: "UDP 绑定失败".into(),
            elapsed_ms: elapsed_ms(),
            ..Default::default()
        };
    };
    if let Err(e) = sock.connect(&addr).await {
        return FlashResult {
            ok: false,
            error: format!("UDP 连接 {addr} 失败：{e}"),
            elapsed_ms: elapsed_ms(),
            ..Default::default()
        };
    }

    let make_frame = |seq: i32| -> Vec<u8> {
        let mut packet = vec![0u8; 2 + FRAME_PAYLOAD];
        packet[0] = (seq & 0xFF) as u8;
        packet[1] = ((seq >> 8) & 0xFF) as u8;
        packet[2..].copy_from_slice(&frame_data(bytes, seq));
        packet
    };

    let mut failed_seq = -1i32;
    let mut last_error = String::new();
    let mut next_seq = 0i32;

    while next_seq < total {
        let head = next_seq;
        next_seq += 1;
        let steps = if head <= 1 { first_frame_steps } else { timeout_steps };
        let steps = if steps.is_empty() { ACK_TIMEOUT_STEPS } else { steps };
        let mut acked = false;
        let mut attempt = 0usize;
        let mut duplicates = 0i32;

        if let Err(e) = sock.send(&make_frame(head)).await {
            return FlashResult {
                ok: false,
                frames: head,
                error: format!("第 {head} 帧发送失败：{e}"),
                elapsed_ms: elapsed_ms(),
                retransmits,
            };
        }

        while !acked {
            let wait = steps[attempt.min(steps.len() - 1)];
            let mut buf = [0u8; 16];
            match tokio::time::timeout(Duration::from_millis(wait), sock.recv(&mut buf)).await {
                Ok(Ok(len)) => {
                    let lead = buf[0];
                    if len >= 3 && lead == ACK_LEAD {
                        let ack_seq = (buf[1] as i32) | ((buf[2] as i32) << 8);
                        if ack_seq == head {
                            acked = true;
                        } else if ack_seq < head {
                            last_error = format!("丢弃迟到应答 seq={ack_seq}（当前 {head}）");
                        } else {
                            last_error = format!("应答 seq={ack_seq} 与期望 {head} 不匹配");
                        }
                    } else if len == 1 && lead == ACK_LEAD {
                        // bCom 1 字节 ACK（串行下必然对应当前帧）
                        acked = true;
                    } else {
                        let hex: Vec<String> = buf[..len.min(8)].iter().map(|b| format!("{b:02X}")).collect();
                        last_error = format!("非预期应答 {len}B: {}", hex.join(" "));
                    }
                }
                Ok(Err(e)) => {
                    let kind = e.kind();
                    if matches!(
                        kind,
                        std::io::ErrorKind::ConnectionRefused
                            | std::io::ErrorKind::ConnectionReset
                            | std::io::ErrorKind::ConnectionAborted
                    ) {
                        last_error = "目标端口不可达（秤离线或未开启 UDP 5001）".into();
                        tokio::time::sleep(Duration::from_millis(wait)).await;
                        if attempt >= steps.len() - 1 {
                            failed_seq = head;
                            break;
                        }
                        attempt += 1;
                    } else {
                        failed_seq = head;
                        last_error = format!("UDP 接收失败：{e}");
                        break;
                    }
                }
                Err(_) => {
                    if attempt >= steps.len() - 1 {
                        last_error = format!(
                            "第 {head} 帧等待应答超时：已重发 {attempt} 次，累计 {}ms 无响应",
                            steps.iter().sum::<u64>()
                        );
                        failed_seq = head;
                        break;
                    }
                    attempt += 1;
                    duplicates += 1;
                    retransmits += 1;
                    last_error = format!("第 {head} 帧等待应答超时，第 {attempt} 次重发");
                    if let Err(e) = sock.send(&make_frame(head)).await {
                        last_error = format!("重发失败：{e}");
                        failed_seq = head;
                        break;
                    }
                }
            }
        }
        if failed_seq >= 0 {
            break;
        }

        on_progress(Progress {
            seq: head,
            total,
            phase: "sending".into(),
        });

        // 重发过的块会多出迟到应答（bCom 1 字节分不清序号），先清掉
        if duplicates > 0 {
            let mut stale = [0u8; 16];
            for _ in 0..duplicates {
                match tokio::time::timeout(Duration::from_millis(5), sock.recv(&mut stale)).await {
                    Ok(Ok(_)) => continue,
                    _ => break,
                }
            }
        }
        // 等下一帧前让出一次（与原实现每帧一次 recv 的节奏一致）
        tokio::task::yield_now().await;
    }

    if failed_seq >= 0 {
        let hint = if failed_seq <= 1 {
            "；请先关闭原厂「电子秤网络刷新程序」与 MTScaleKey（都会绑定 UDP 5001），再给秤断电重启后重试"
        } else {
            ""
        };
        let kb = (failed_seq as usize + 1) * BLOCK_SIZE / 1024;
        let total_ms: u64 = timeout_steps.iter().sum();
        return FlashResult {
            ok: false,
            frames: failed_seq,
            error: format!(
                "第 {failed_seq} 帧失败：{last_error}{hint}；秤已 {kb}KB 处停止应答（累计等待 {total_ms}ms），请断电重启秤后整片重刷"
            ),
            elapsed_ms: elapsed_ms(),
            retransmits,
        };
    }

    eprintln!(
        "METTLER flash {ip} 完成，共 {total} 帧，用时 {} ms（重发 {retransmits} 次）",
        elapsed_ms()
    );
    FlashResult {
        ok: true,
        frames: total,
        error: String::new(),
        elapsed_ms: elapsed_ms(),
        retransmits,
    }
}

/// 在线检测（UDP 更新模式探测）：发一帧完整 1026B 的 seq0，期待 `06` 开头应答。
pub async fn probe(ip: &str, port: u16, timeout_ms: u64) -> Result<String, String> {
    let addr = format!("{ip}:{port}");
    let sock = UdpSocket::bind("0.0.0.0:0")
        .await
        .map_err(|e| format!("UDP 绑定失败：{e}"))?;
    sock.connect(&addr)
        .await
        .map_err(|e| format!("UDP 连接 {addr} 失败：{e}"))?;
    let frame = vec![0u8; 2 + FRAME_PAYLOAD];
    sock.send(&frame)
        .await
        .map_err(|e| format!("发送探测帧失败：{e}"))?;
    let mut buf = [0u8; 16];
    let n = tokio::time::timeout(Duration::from_millis(timeout_ms), sock.recv(&mut buf))
        .await
        .map_err(|_| format!("UDP {addr} 无应答（{timeout_ms}ms）"))?
        .map_err(|e| format!("UDP 接收失败：{e}"))?;
    let hex: Vec<String> = buf[..n].iter().map(|b| format!("{b:02X}")).collect();
    if buf[0] != ACK_LEAD {
        return Err(format!("非托利多应答：{}", hex.join(" ")));
    }
    Ok(format!("ACK {}", hex.join(" ")))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn frame_count_and_data() {
        assert_eq!(0, frame_count(0));
        assert_eq!(1, frame_count(1));
        assert_eq!(1969, frame_count(2_016_256));
        assert_eq!(3467, frame_count(3_550_208));
        let bytes: Vec<u8> = (0..1500).map(|i| (i % 251) as u8).collect();
        let f0 = frame_data(&bytes, 0);
        assert_eq!(1024, f0.len());
        assert_eq!(&bytes[..1024], &f0[..]);
        let f1 = frame_data(&bytes, 1);
        assert_eq!(&bytes[1024..1500], &f1[..476]);
        assert!(f1[476..].iter().all(|&b| b == 0xFF), "越界补 FF");
        let f2 = frame_data(&bytes, 2);
        assert!(f2.iter().all(|&b| b == 0xFF));
    }

    #[test]
    fn default_steps_sum_over_15s() {
        let sum: u64 = ACK_TIMEOUT_STEPS.iter().sum();
        assert!(sum >= 15_000, "默认等待阶梯应累计 ≥ 15s，实际 {sum}");
    }

    #[tokio::test]
    async fn flashes_against_mock_bcom_scale() {
        // 模拟 bCom：收 1026B 帧回 1 字节 06；在第 3 块卡 600ms 再回（模拟擦除停顿）
        let server = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let srv_port = server.local_addr().unwrap().port();
        let worker = tokio::spawn(async move {
            let mut buf = vec![0u8; 2048];
            let mut seen = std::collections::HashMap::new();
            let mut handled_third = false;
            loop {
                let Ok((n, peer)) = server.recv_from(&mut buf).await else { break };
                if n < 1026 {
                    continue;
                }
                let seq = (buf[0] as i32) | ((buf[1] as i32) << 8);
                if seen.contains_key(&seq) {
                    // 重发：立刻回 ACK
                    let _ = server.send_to(&[0x06], peer).await;
                    continue;
                }
                seen.insert(seq, true);
                if seq == 3 && !handled_third {
                    handled_third = true;
                    let _ = server.send_to(&[0x06], peer).await;
                    continue;
                }
                let _ = server.send_to(&[0x06], peer).await;
            }
        });

        let data: Vec<u8> = (0..3072).map(|i| (i % 256) as u8).collect();
        let mut last = 0;
        let r = flash(
            "127.0.0.1",
            &data,
            srv_port,
            &[150, 150, 200],
            &[150, 150, 200],
            |p| last = p.seq,
        )
        .await;
        worker.abort();
        assert!(r.ok, "mock 应刷成功：{}", r.error);
        assert_eq!(3, r.frames);
        assert_eq!(2, last);
    }

    #[tokio::test]
    async fn accepts_rl00_sequenced_ack_and_retries() {
        let server = UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let srv_port = server.local_addr().unwrap().port();
        let worker = tokio::spawn(async move {
            let mut buf = vec![0u8; 2048];
            let mut missed = 0;
            loop {
                let Ok((n, peer)) = server.recv_from(&mut buf).await else { break };
                if n < 1026 {
                    continue;
                }
                let seq = (buf[0] as i32) | ((buf[1] as i32) << 8);
                if seq == 1 && missed == 0 {
                    missed = 1; // 丢第一包 → 触发重发
                    continue;
                }
                let ack = [0x06, (seq & 0xFF) as u8, ((seq >> 8) & 0xFF) as u8];
                let _ = server.send_to(&ack, peer).await;
            }
        });
        let data = vec![0u8; 2048];
        let r = flash(
            "127.0.0.1",
            &data,
            srv_port,
            &[120, 120, 200],
            &[120, 120, 200],
            |_| {},
        )
        .await;
        worker.abort();
        assert!(r.ok, "应能处理重发：{}", r.error);
        assert_eq!(2, r.frames);
        assert!(r.retransmits >= 1, "应有重发");
    }
}
