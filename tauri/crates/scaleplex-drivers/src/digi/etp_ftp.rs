//! 寺冈 ETP 族（SM-120）FTP 客户端 —— 最小实现（真机校准 2026-11-25）。
//!
//! - 端口 21，用户 admin / 密码 admin（可用环境变量 `SCALEPLEX_DIGI_FTP_USER` /
//!   `SCALEPLEX_DIGI_FTP_PASSWORD` 覆盖）；
//! - 控制连接 + 数据连接 PASV + 二进制流；PLU 全量文件为根目录 `plu0uall.csv`（GBK CSV）。

use std::time::Duration;
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::net::TcpStream;

pub const DEFAULT_FTP_PORT: u16 = 21;
pub const PLU_ALL_FILE: &str = "plu0uall.csv";
const CONNECT_TIMEOUT_MS: u64 = 10_000;

fn ftp_user() -> String {
    std::env::var("SCALEPLEX_DIGI_FTP_USER").unwrap_or_else(|_| "admin".into())
}
fn ftp_password() -> String {
    std::env::var("SCALEPLEX_DIGI_FTP_PASSWORD").unwrap_or_else(|_| "admin".into())
}

pub struct EtpSession {
    reader: BufReader<TcpStream>,
}

impl EtpSession {
    pub async fn open(ip: &str, ftp_port: u16) -> Result<Self, String> {
        let stream = crate::net::tcp_connect(ip, ftp_port, CONNECT_TIMEOUT_MS).await?;
        let mut s = EtpSession {
            reader: BufReader::new(stream),
        };
        let banner = s.read_line().await?;
        if !banner.starts_with("220") {
            return Err(format!("ETP FTP 欢迎语异常: {banner}"));
        }
        let r1 = s.cmd(&format!("USER {}", ftp_user())).await?;
        if !(r1.starts_with('2') || r1.starts_with('3')) {
            return Err(format!("FTP 用户被拒: {r1}"));
        }
        let r2 = s.cmd(&format!("PASS {}", ftp_password())).await?;
        if !r2.starts_with("230") {
            return Err(format!("FTP 密码错误: {r2}"));
        }
        Ok(s)
    }

    async fn read_line(&mut self) -> Result<String, String> {
        let mut buf = Vec::new();
        let n = self
            .reader
            .read_until(b'\n', &mut buf)
            .await
            .map_err(|e| format!("FTP 读失败：{e}"))?;
        if n == 0 {
            return Err("FTP 连接已断开".into());
        }
        Ok(String::from_utf8_lossy(&buf).trim_end_matches(['\r', '\n']).to_string())
    }

    /// 发送命令并读取（可能多行）响应，返回最后一行。
    pub async fn cmd(&mut self, line: &str) -> Result<String, String> {
        let stream = self.reader.get_mut();
        stream
            .write_all(format!("{line}\r\n").as_bytes())
            .await
            .map_err(|e| format!("FTP 写失败：{e}"))?;
        stream.flush().await.map_err(|e| format!("FTP 写失败：{e}"))?;
        let mut resp = self.read_line().await?;
        while resp.len() >= 4 && resp.as_bytes()[3] == b'-' {
            resp = self.read_line().await?;
        }
        Ok(resp)
    }

    async fn open_data(&mut self) -> Result<TcpStream, String> {
        let resp = self.cmd("PASV").await?;
        let (h1, h2, h3, h4, p1, p2) = parse_pasv(&resp)
            .ok_or_else(|| format!("PASV 响应异常: {resp}"))?;
        let addr = format!("{h1}.{h2}.{h3}.{h4}");
        let port = p1 * 256 + p2;
        tokio::time::timeout(
            Duration::from_millis(15_000),
            TcpStream::connect((addr.as_str(), port)),
        )
        .await
        .map_err(|_| format!("FTP 数据连接超时 {addr}:{port}"))?
        .map_err(|e| format!("FTP 数据连接失败 {addr}:{port}: {e}"))
    }

    /// 下载文件（二进制），失败抛错字符串。
    pub async fn retr(&mut self, name: &str) -> Result<Vec<u8>, String> {
        let mut data = self.open_data().await?;
        let resp = self.cmd(&format!("RETR {name}")).await?;
        if !resp.starts_with('1') {
            return Err(format!("RETR {name} 失败: {resp}"));
        }
        let mut out = Vec::new();
        data.read_to_end(&mut out)
            .await
            .map_err(|e| format!("FTP 数据读取失败：{e}"))?;
        let final_line = self.read_line().await?;
        if !final_line.starts_with("226") {
            return Err(format!("RETR {name} 未完成: {final_line}"));
        }
        Ok(out)
    }

    pub async fn close(&mut self) {
        let _ = self.cmd("QUIT").await;
    }
}

/// 解析 PASV 响应里的 `h1,h2,h3,h4,p1,p2`。
fn parse_pasv(resp: &str) -> Option<(u16, u16, u16, u16, u16, u16)> {
    let start = resp.find('(')?;
    let end = resp[start..].find(')')? + start;
    let nums: Vec<u16> = resp[start + 1..end]
        .split(',')
        .map(|s| s.trim().parse::<u16>().ok())
        .collect::<Option<Vec<u16>>>()?;
    if nums.len() != 6 {
        return None;
    }
    Some((nums[0], nums[1], nums[2], nums[3], nums[4], nums[5]))
}

/// 在线探测：FTP 可登录即在线。
pub async fn check_online(ip: &str, ftp_port: u16) -> bool {
    match EtpSession::open(ip, ftp_port).await {
        Ok(mut s) => {
            s.close().await;
            true
        }
        Err(_) => false,
    }
}

/// 下载 PLU 全量 CSV 文本（GBK），失败返回 None。
pub async fn download_plu_csv(ip: &str, ftp_port: u16) -> Option<String> {
    let r = async {
        let mut s = EtpSession::open(ip, ftp_port).await?;
        let bytes = s.retr(PLU_ALL_FILE).await?;
        s.close().await;
        Ok::<Vec<u8>, String>(bytes)
    }
    .await;
    r.ok().map(|b| encoding_rs::GBK.decode(&b).0.into_owned())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pasv_parse() {
        assert_eq!(
            Some((192, 168, 0, 55, 234, 120)),
            parse_pasv("227 Entering Passive Mode (192,168,0,55,234,120).")
        );
        assert_eq!(None, parse_pasv("227 bad"));
    }
}
