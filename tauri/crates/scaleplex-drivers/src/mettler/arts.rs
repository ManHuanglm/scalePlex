//! 托利多 **bPlus 下位机** 整包刷写（ARTS / XML over TCP 3001）。
//!
//! 移植自 Kotlin `MettlerArtsFirmware`（2026-12-08 抓包 @192.168.0.233，原厂 5 条事务）：
//! ```text
//! 1 写 C:/CONFIG/DEFAULT.INI                     (base64)
//! 2 写 C:/CONFIG/OPTIONS.INI                     (base64)
//! 3 写固件                                       (<Firmware>S-record 文本，CRLF→LF + XML 转义，~65s)
//! 4 写 C:/CONFIG/COUNTRY/<CC>.INI                (按秤 CountryCode 挑)
//! 5 改 Platform.ImageVersion                     (ConfigTransaction，无 SystemTransaction 包裹)
//! ```
//! 另支持 zip 整包（自动取 `Firmware/` 下 `.mot`）与 `ReadAll ModuleInformation` 回读版本。

use std::collections::HashMap;
use std::path::Path;
use std::time::{Duration, Instant};

use serde::Serialize;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

use crate::ziputil;

pub const PORT: u16 = 3001;
const CHUNK: usize = 32 * 1024;
const HEADER_MARK: &[u8] = b"$Firmware for";
const REQ_HEAD: &str =
    "<Message><ARTSCommonHeader MessageType=\"Request\"/><SystemTransaction ActionCode=\"Write\"><Firmware>";
const REQ_TAIL: &str = "</Firmware></SystemTransaction></Message>";

const PC_CONFIG_END: i64 = 6;
const PC_FIRMWARE_END: i64 = 96;

#[derive(Debug, Clone)]
pub struct Progress {
    pub percent: i32,
    pub phase: String,
}

#[derive(Debug, Clone, Default)]
pub struct FlashResult {
    pub ok: bool,
    pub error: String,
    pub elapsed_ms: u64,
    pub bytes: u64,
    pub version: String,
    pub image_version: String,
}

impl FlashResult {
    pub fn elapsed_sec(&self) -> f64 {
        self.elapsed_ms as f64 / 1000.0
    }
}

#[derive(Debug, Clone, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Modules {
    pub device_type: String,
    pub software_version: String,
    pub image_version: String,
    pub country_code: String,
    pub serial: String,
}

impl Modules {
    pub fn summary(&self) -> String {
        let mut s = String::new();
        if !self.device_type.is_empty() {
            s.push_str(&self.device_type);
        }
        if !self.software_version.is_empty() {
            if !s.is_empty() {
                s.push_str(" · ");
            }
            s.push_str(&self.software_version);
        }
        if !self.image_version.is_empty() {
            s.push_str(" · ");
            s.push_str(&self.image_version);
        }
        s
    }
}

#[derive(Debug, Clone, Default)]
pub struct Package {
    pub firmware_text: Vec<u8>,
    pub firmware_bytes: u64,
    pub pre_files: Vec<(String, Vec<u8>)>,
    pub country_files: HashMap<String, Vec<u8>>,
    pub image_version: String,
    pub source: String,
}

/// 文件是否能当 bPlus 固件刷（S-record 文本，或含固件的原厂 zip 整包）。
pub fn looks_like_firmware(bytes: &[u8]) -> bool {
    is_firmware_file(bytes) || (ziputil::is_zip(bytes) && find_firmware_entry(bytes).is_some())
}

/// 是否 bPlus 固件（`.mot` S-record 文本，首行 `$Firmware for`；跳过 UTF-8 BOM 与空白）。
pub fn is_firmware_file(bytes: &[u8]) -> bool {
    if bytes.len() < 32 {
        return false;
    }
    let mut start = if bytes.len() > 3 && bytes[0] == 0xEF && bytes[1] == 0xBB && bytes[2] == 0xBF {
        3
    } else {
        0
    };
    let end = (start + 256).min(bytes.len());
    while start < end && matches!(bytes[start], b' ' | b'\t' | b'\r' | b'\n') {
        start += 1;
    }
    bytes[start..].starts_with(HEADER_MARK)
}

/// 在 zip 里找固件（`Firmware/` 下的 `.mot`，优先首行是 `$Firmware for` 的那条）。
pub fn find_firmware_entry(zip_bytes: &[u8]) -> Option<String> {
    let names: Vec<String> = ziputil::zip_names(zip_bytes)
        .into_iter()
        .filter(|n| n.to_lowercase().contains("firmware/") && n.to_lowercase().ends_with(".mot"))
        .collect();
    if names.is_empty() {
        return None;
    }
    for name in &names {
        if let Ok(data) = ziputil::read_zip_entry(zip_bytes, name) {
            if is_firmware_file(&data) {
                return Some(name.clone());
            }
        }
    }
    Some(names[0].clone())
}

fn crlf_to_lf(bytes: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        if bytes[i] == b'\r' && i + 1 < bytes.len() && bytes[i + 1] == b'\n' {
            out.push(b'\n');
            i += 2;
        } else {
            out.push(bytes[i]);
            i += 1;
        }
    }
    out
}

/// 读取刷写包：zip 整包 → 固件 + 配置 + 镜像版本；单个 `.mot` → 只有固件。
pub fn load_package(file: &Path) -> Result<Package, String> {
    if !file.is_file() {
        return Err(format!("固件文件不存在：{}", file.display()));
    }
    let bytes = std::fs::read(file).map_err(|e| format!("读取固件失败：{e}"))?;
    let file_name = file.file_name().map(|s| s.to_string_lossy().to_string()).unwrap_or_default();
    if !ziputil::is_zip(&bytes) {
        if !is_firmware_file(&bytes) {
            return Err(
                "不是 bPlus 固件：需 S-record 文本（首行 `$Firmware for …`）或原厂 zip 整包".into(),
            );
        }
        let text = crlf_to_lf(&bytes);
        let n = text.len() as u64;
        return Ok(Package {
            firmware_text: text,
            firmware_bytes: n,
            source: file_name,
            ..Default::default()
        });
    }
    let entry = find_firmware_entry(&bytes)
        .ok_or_else(|| "zip 里没有固件：应含 `Firmware/` 下的 `.mot`（如 CaesarAppR38173.mot）".to_string())?;
    let fw_bytes = ziputil::read_zip_entry(&bytes, &entry)?;
    if !is_firmware_file(&fw_bytes) {
        return Err(format!("zip 内 {entry} 不是 bPlus 固件（首行应为 `$Firmware for …`）"));
    }
    let mut pre = Vec::new();
    let mut country = HashMap::new();
    let mut image_version = String::new();
    for name in ziputil::zip_names(&bytes) {
        let upper = name.to_uppercase();
        if upper == ".CONFIG/IMAGEVERSION" {
            let data = ziputil::read_zip_entry(&bytes, &name)?;
            image_version = String::from_utf8_lossy(&data).trim().to_string();
        } else if upper == "C/CONFIG/DEFAULT.INI" || upper == "C/CONFIG/OPTIONS.INI" {
            let data = ziputil::read_zip_entry(&bytes, &name)?;
            let path = format!("C:/{}", name.strip_prefix("C/").unwrap_or(&name));
            pre.push((path, data));
        } else if upper.starts_with("C/CONFIG/COUNTRY/") && upper.ends_with(".INI") {
            let data = ziputil::read_zip_entry(&bytes, &name)?;
            let stem = name.rsplit('/').next().unwrap_or("").to_uppercase();
            let cc = stem.strip_suffix(".INI").unwrap_or(&stem).to_string();
            country.insert(cc, data);
        }
    }
    let text = crlf_to_lf(&fw_bytes);
    let n = fw_bytes.len() as u64;
    eprintln!(
        "bPlus package {file_name}: firmware={entry}({n}B) pre={:?} country={:?} imageVersion={image_version}",
        pre.iter().map(|(p, _)| p.rsplit('/').next().unwrap_or("")).collect::<Vec<_>>(),
        country.keys().collect::<Vec<_>>()
    );
    Ok(Package {
        firmware_text: text,
        firmware_bytes: n,
        pre_files: pre,
        country_files: country,
        image_version,
        source: format!("{file_name}!/{entry}"),
    })
}

/// XML 转义（字节级；引号写 `&quot;`）。
pub fn escape_xml_bytes(text: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(text.len() + text.len() / 64);
    for &c in text {
        match c {
            b'&' => out.extend_from_slice(b"&amp;"),
            b'<' => out.extend_from_slice(b"&lt;"),
            b'>' => out.extend_from_slice(b"&gt;"),
            b'"' => out.extend_from_slice(b"&quot;"),
            _ => out.push(c),
        }
    }
    out
}

/// 组装整条 ARTS 写固件请求。
pub fn build_request_bytes(firmware_text: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(firmware_text.len() + 256);
    out.extend_from_slice(REQ_HEAD.as_bytes());
    out.extend_from_slice(&escape_xml_bytes(firmware_text));
    out.extend_from_slice(REQ_TAIL.as_bytes());
    out
}

fn base64_encode(data: &[u8]) -> String {
    const TABLE: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let mut out = String::with_capacity((data.len() + 2) / 3 * 4);
    for chunk in data.chunks(3) {
        let b0 = chunk[0] as u32;
        let b1 = *chunk.get(1).unwrap_or(&0) as u32;
        let b2 = *chunk.get(2).unwrap_or(&0) as u32;
        let n = (b0 << 16) | (b1 << 8) | b2;
        out.push(TABLE[((n >> 18) & 63) as usize] as char);
        out.push(TABLE[((n >> 12) & 63) as usize] as char);
        if chunk.len() > 1 {
            out.push(TABLE[((n >> 6) & 63) as usize] as char);
        } else {
            out.push('=');
        }
        if chunk.len() > 2 {
            out.push(TABLE[(n & 63) as usize] as char);
        } else {
            out.push('=');
        }
    }
    out
}

/// 写单个文件（base64）。
pub fn build_file_request(scale_path: &str, bytes: &[u8]) -> Vec<u8> {
    let mut s = String::new();
    s.push_str("<Message><ARTSCommonHeader MessageType=\"Request\"/><SystemTransaction ActionCode=\"Write\">");
    s.push_str("<File FileType=\"unknown\" encoding=\"base64\" Name=\"");
    s.push_str(scale_path);
    s.push_str("\">");
    s.push_str(&base64_encode(bytes));
    s.push_str("</File></SystemTransaction></Message>");
    s.into_bytes()
}

/// 改配置项（镜像版本）：注意**没有** SystemTransaction 包裹。
pub fn build_config_update_request(name: &str, value: &str) -> Vec<u8> {
    format!(
        "<Message><ARTSCommonHeader MessageType=\"Request\"/><ConfigTransaction ActionCode=\"Update\"><ConfigValue><Name>{name}</Name><Value>{value}</Value></ConfigValue></ConfigTransaction></Message>"
    )
    .into_bytes()
}

fn extract_code(text: &str) -> Option<i64> {
    let i = text.find("<Code>")? + 6;
    let j = text[i..].find("</Code>")? + i;
    text[i..j].trim().parse().ok()
}

/// ARTS 应答是否成功（`MessageType="Response"` 且不是 `ResponseCode="Rejected"`）。
pub fn is_success_response(text: &str) -> bool {
    if !text.contains("MessageType=\"Response\"") {
        return false;
    }
    if text.contains("ResponseCode=\"Rejected\"") {
        return false;
    }
    match extract_code(text) {
        Some(code) => code == 0,
        None => true,
    }
}

/// 按秤的 CountryCode 挑国家配置；找不到退回第一个（按名称排序）。
pub fn pick_country<'a>(
    files: &'a HashMap<String, Vec<u8>>,
    country_code: &str,
) -> Option<(String, &'a Vec<u8>)> {
    if files.is_empty() {
        return None;
    }
    let cc = country_code.trim().to_uppercase();
    if !cc.is_empty() {
        if let Some(v) = files.get(&cc) {
            return Some((cc, v));
        }
    }
    let mut keys: Vec<&String> = files.keys().collect();
    keys.sort();
    let first = keys[0].clone();
    Some((first.clone(), files.get(&first).unwrap()))
}

fn iso_text(bytes: &[u8]) -> String {
    bytes.iter().map(|&b| b as char).collect()
}

/// 读到 `</Message>` 为止（或超时/EOF）。
async fn read_response(stream: &mut TcpStream, deadline_ms: u64) -> String {
    let deadline = Instant::now() + Duration::from_millis(deadline_ms);
    let mut acc: Vec<u8> = Vec::new();
    let mut chunk = [0u8; 8192];
    loop {
        if acc.windows(10).any(|w| w == b"</Message>") {
            break;
        }
        let remain = deadline.saturating_duration_since(Instant::now());
        if remain.is_zero() {
            break;
        }
        match tokio::time::timeout(remain.min(Duration::from_millis(1000)), stream.read(&mut chunk)).await {
            Ok(Ok(0)) => break,
            Ok(Ok(n)) => acc.extend_from_slice(&chunk[..n]),
            Ok(Err(_)) => break,
            Err(_) => continue,
        }
    }
    iso_text(&acc).trim().to_string()
}

/// 一条 ARTS 事务：单独连接 → 发一条 XML → 读到 `</Message>`。
pub async fn transaction(ip: &str, port: u16, xml: &[u8], timeout_ms: u64) -> Result<String, String> {
    let mut stream = crate::net::tcp_connect(ip, port, timeout_ms.min(5000)).await?;
    stream
        .write_all(xml)
        .await
        .map_err(|e| format!("发送失败：{e}"))?;
    let _ = stream.flush().await;
    let text = read_response(&mut stream, timeout_ms).await;
    if text.is_empty() {
        return Err("无 ARTS 应答".into());
    }
    if !is_success_response(&text) {
        return Err(format!("秤返回失败：{}", text.chars().take(200).collect::<String>()));
    }
    Ok(text)
}

fn token_after_eq(text: &str, key: &str) -> String {
    let Some(i) = text.find(key) else { return String::new() };
    let rest = &text[i + key.len()..];
    let rest = rest.trim_start();
    let rest = rest.strip_prefix('=').unwrap_or(rest).trim_start();
    let rest = rest.strip_prefix('"').unwrap_or(rest);
    rest.chars()
        .take_while(|c| !c.is_whitespace() && *c != '<' && *c != '"')
        .collect()
}

fn serial_from(text: &str) -> String {
    let lower = text.to_lowercase();
    for key in ["usid", "serialnumber"] {
        let mut from = 0usize;
        while let Some(rel) = lower[from..].find(key) {
            let mut idx = from + rel + key.len();
            let bytes = text.as_bytes();
            while idx < bytes.len() && (bytes[idx] == b' ' || bytes[idx] == b'=' || bytes[idx] == b'"') {
                idx += 1;
            }
            let start = idx;
            while idx < bytes.len() && bytes[idx].is_ascii_alphanumeric() {
                idx += 1;
            }
            if idx - start >= 6 {
                return text[start..idx].to_uppercase();
            }
            from = from + rel + key.len();
        }
    }
    String::new()
}

/// 解析 `ReadAll ModuleInformation` 应答。
pub fn parse_modules(text: &str) -> Modules {
    let software = text
        .find("SoftwareVersion=\"")
        .and_then(|i| {
            let rest = &text[i + "SoftwareVersion=\"".len()..];
            rest.find('"').map(|j| rest[..j].to_string())
        })
        .map(|v| v.split('|').nth(1).unwrap_or("").trim().to_string())
        .unwrap_or_default();
    Modules {
        device_type: token_after_eq(text, "DeviceType"),
        software_version: software,
        image_version: token_after_eq(text, "ImageVersion"),
        country_code: token_after_eq(text, "CountryCode"),
        serial: serial_from(text),
    }
}

/// 读模块信息（`ReadAll ModuleInformation`）。
pub async fn read_modules(ip: &str, port: u16, timeout_ms: u64) -> Result<Modules, String> {
    let request = b"<Message><ARTSCommonHeader MessageType=\"Request\"/><SystemTransaction ActionCode=\"ReadAll\"><ModuleInformation/></SystemTransaction></Message>";
    let mut stream = crate::net::tcp_connect(ip, port, timeout_ms).await?;
    stream
        .write_all(request)
        .await
        .map_err(|e| format!("发送失败：{e}"))?;
    let _ = stream.flush().await;
    let text = read_response(&mut stream, timeout_ms * 2).await;
    if !text.contains("ModuleInformation") {
        return Err(format!("非模块信息应答：{}", text.chars().take(120).collect::<String>()));
    }
    Ok(parse_modules(&text))
}

/// 把固件（原厂 zip 整包时连同配置与镜像版本）写进 bPlus 秤。
pub async fn flash<F: FnMut(Progress)>(
    ip: &str,
    file: &Path,
    port: u16,
    mut on_progress: F,
    verify_version: bool,
    reboot_wait_ms: u64,
) -> FlashResult {
    let t0 = Instant::now();
    let elapsed_ms = || t0.elapsed().as_millis() as u64;

    let pkg = match load_package(file) {
        Ok(p) => p,
        Err(e) => {
            return FlashResult {
                ok: false,
                error: e,
                ..Default::default()
            }
        }
    };

    // ---- 1) 刷前配置：DEFAULT.INI / OPTIONS.INI ----
    let config_steps = pkg.pre_files.len() as i64 + 1 + 1;
    let mut done_steps = 0i64;
    on_progress(Progress {
        percent: 0,
        phase: "config".into(),
    });
    for (path, data) in &pkg.pre_files {
        let xml = build_file_request(path, data);
        if let Err(e) = transaction(ip, port, &xml, 30_000).await {
            return FlashResult {
                ok: false,
                error: format!(
                    "写 {} 失败：{e}",
                    path.rsplit('/').next().unwrap_or(path)
                ),
                elapsed_ms: elapsed_ms(),
                ..Default::default()
            };
        }
        done_steps += 1;
        on_progress(Progress {
            percent: (PC_CONFIG_END * done_steps / config_steps).clamp(0, 100) as i32,
            phase: "config".into(),
        });
    }

    // ---- 2) 固件（大块） ----
    let payload = build_request_bytes(&pkg.firmware_text);
    eprintln!(
        "bPlus flash {ip}:{port} source={} request={}B",
        pkg.source,
        payload.len()
    );
    let mut sent: u64 = 0;
    match crate::net::tcp_connect(ip, port, 3000).await {
        Err(e) => {
            return FlashResult {
                ok: false,
                error: e,
                elapsed_ms: elapsed_ms(),
                ..Default::default()
            }
        }
        Ok(mut stream) => {
            let mut off = 0usize;
            while off < payload.len() {
                let n = CHUNK.min(payload.len() - off);
                if let Err(e) = stream.write_all(&payload[off..off + n]).await {
                    return FlashResult {
                        ok: false,
                        error: format!("发送固件失败：{e}"),
                        elapsed_ms: elapsed_ms(),
                        bytes: sent,
                        ..Default::default()
                    };
                }
                off += n;
                sent = off as u64;
                if off % (CHUNK * 4) == 0 || off == payload.len() {
                    let _ = stream.flush().await;
                    let pct = PC_CONFIG_END
                        + (PC_FIRMWARE_END - PC_CONFIG_END) * off as i64 / payload.len() as i64;
                    on_progress(Progress {
                        percent: pct.clamp(0, 100) as i32,
                        phase: "firmware".into(),
                    });
                }
            }
            let _ = stream.flush().await;
            eprintln!(
                "bPlus flash {ip} 已发送 {}B，等待应答（{}ms）",
                payload.len(),
                elapsed_ms()
            );
            let response = read_response(&mut stream, 180_000).await;
            if response.is_empty() {
                return FlashResult {
                    ok: false,
                    error: format!(
                        "已发送 {}B 但 {}s 内没有收到 ARTS 应答（秤可能仍在写 Flash，请断电重启后重刷）",
                        payload.len(),
                        elapsed_ms() / 1000
                    ),
                    elapsed_ms: elapsed_ms(),
                    bytes: sent,
                    ..Default::default()
                };
            }
            if !is_success_response(&response) {
                let code = extract_code(&response);
                return FlashResult {
                    ok: false,
                    error: format!(
                        "秤拒绝写入固件{}：{}",
                        code.map(|c| format!("（业务错误码 {c}）")).unwrap_or_default(),
                        response.chars().take(200).collect::<String>()
                    ),
                    elapsed_ms: elapsed_ms(),
                    bytes: sent,
                    ..Default::default()
                };
            }
        }
    }
    on_progress(Progress {
        percent: PC_FIRMWARE_END as i32,
        phase: "final".into(),
    });

    // ---- 3) 刷后：国家配置 + 镜像版本 ----
    if !pkg.country_files.is_empty() {
        let country = read_modules(ip, port, 4000)
            .await
            .map(|m| m.country_code)
            .unwrap_or_default();
        if let Some((name, data)) = pick_country(&pkg.country_files, &country) {
            let xml = build_file_request(&format!("C:/CONFIG/COUNTRY/{name}.INI"), data);
            if let Err(e) = transaction(ip, port, &xml, 30_000).await {
                return FlashResult {
                    ok: false,
                    error: format!("写国家配置 {name}.INI 失败：{e}"),
                    elapsed_ms: elapsed_ms(),
                    bytes: sent,
                    ..Default::default()
                };
            }
            eprintln!("bPlus flash {ip} 已写国家配置 {name}.INI（秤 CountryCode={country}）");
        }
        on_progress(Progress {
            percent: (PC_FIRMWARE_END + 2).min(99) as i32,
            phase: "final".into(),
        });
    }
    if !pkg.image_version.is_empty() {
        let xml = build_config_update_request("Platform.ImageVersion", &pkg.image_version);
        if let Err(e) = transaction(ip, port, &xml, 15_000).await {
            return FlashResult {
                ok: false,
                error: format!("写镜像版本 {} 失败：{e}", pkg.image_version),
                elapsed_ms: elapsed_ms(),
                bytes: sent,
                ..Default::default()
            };
        }
        eprintln!("bPlus flash {ip} 已写 Platform.ImageVersion={}", pkg.image_version);
    }
    on_progress(Progress {
        percent: 100,
        phase: "done".into(),
    });

    let flash_ms = elapsed_ms();
    let mut version = String::new();
    if verify_version {
        tokio::time::sleep(Duration::from_millis(reboot_wait_ms)).await;
        for attempt in 0..4 {
            if let Ok(m) = read_modules(ip, port, 4000).await {
                if !m.software_version.is_empty() {
                    version = m.software_version;
                    break;
                }
            }
            if attempt < 3 {
                tokio::time::sleep(Duration::from_millis(3000)).await;
            }
        }
    }
    eprintln!(
        "bPlus flash {ip} 完成：{flash_ms}ms，固件 {}B，imageVersion={}，回读版本 {version}",
        pkg.firmware_bytes, pkg.image_version
    );
    FlashResult {
        ok: true,
        error: String::new(),
        elapsed_ms: flash_ms,
        bytes: pkg.firmware_bytes,
        version,
        image_version: pkg.image_version,
    }
}

/// 供上层判断用：文件是否为 bPlus 固件（等价于 [looks_like_firmware] 的路径版）。
pub fn looks_like_firmware_file(path: &Path) -> bool {
    std::fs::read(path).map(|b| looks_like_firmware(&b)).unwrap_or(false)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mot_text() -> String {
        "$Firmware for LPSOne 30232593F, version \"AP1.3.2\"\r\nS31580000000AABBCC\r\nS705800000007A\r\n".into()
    }

    #[test]
    fn firmware_file_detection() {
        assert!(is_firmware_file(mot_text().as_bytes()));
        let bom = [0xEFu8, 0xBB, 0xBF];
        let mut with_bom = bom.to_vec();
        with_bom.extend_from_slice(mot_text().as_bytes());
        assert!(is_firmware_file(&with_bom));
        assert!(!is_firmware_file(b"PK\x03\x04something else not firmware"));
        assert!(!looks_like_firmware(b"hello"));
    }

    #[test]
    fn escape_and_request() {
        let fw = b"$Firmware for \"X\" & <tag>\r\n";
        let esc = escape_xml_bytes(fw);
        assert_eq!(b"$Firmware for &quot;X&quot; &amp; &lt;tag&gt;\r\n".to_vec(), esc);
        // 手工编码："$Firmware for \"" 不验证完整 base64，检查关键片段
        let req = build_file_request("C:/CONFIG/DEFAULT.INI", b";file: CONFIG/Default.ini");
        let text = String::from_utf8(req).unwrap();
        assert!(text.contains("encoding=\"base64\" Name=\"C:/CONFIG/DEFAULT.INI\">"));
        assert!(text.ends_with("</File></SystemTransaction></Message>"));
        let file_start = text.find("<File ").unwrap();
    let gt = file_start + text[file_start..].find('>').unwrap() + 1;
    let end = text.find("</File>").unwrap();
    let b64 = &text[gt..end];
        let decoded = base64_decode(b64);
        assert_eq!(b";file: CONFIG/Default.ini".to_vec(), decoded);
    }

    fn base64_decode(s: &str) -> Vec<u8> {
        let table = |c: u8| -> u8 {
            match c {
                b'A'..=b'Z' => c - b'A',
                b'a'..=b'z' => c - b'a' + 26,
                b'0'..=b'9' => c - b'0' + 52,
                b'+' => 62,
                b'/' => 63,
                _ => 0,
            }
        };
        let bytes: Vec<u8> = s.bytes().filter(|&c| c != b'=').collect();
        let mut out = Vec::new();
        let mut buf = 0u32;
        let mut bits = 0;
        for c in bytes {
            buf = (buf << 6) | table(c) as u32;
            bits += 6;
            if bits >= 8 {
                bits -= 8;
                out.push(((buf >> bits) & 0xFF) as u8);
            }
        }
        out
    }

    #[test]
    fn success_response_parse() {
        assert!(is_success_response(
            "<Message><ARTSCommonHeader MessageType=\"Response\"/></Message>"
        ));
        assert!(!is_success_response(
            "<Message><ARTSCommonHeader MessageType=\"Response\" ResponseCode=\"Rejected\"/></Message>"
        ));
        assert!(!is_success_response(
            "<Message><ARTSCommonHeader MessageType=\"Response\"><Code>3</Code></Message>"
        ));
        assert!(is_success_response(
            "<Message><ARTSCommonHeader MessageType=\"Response\"><Code>0</Code></Message>"
        ));
    }

    #[test]
    fn pick_country_by_code() {
        let mut m = HashMap::new();
        m.insert("CN".to_string(), b"CN".to_vec());
        m.insert("BR".to_string(), b"BR".to_vec());
        assert_eq!("CN", pick_country(&m, "CN").unwrap().0);
        assert_eq!("BR", pick_country(&m, "us").unwrap().0); // 排序取第一个
        assert_eq!("BR", pick_country(&m, "br").unwrap().0);
        assert!(pick_country(&HashMap::new(), "CN").is_none());
    }

    #[test]
    fn parse_modules_response() {
        let xml = r#"<Message><ARTSCommonHeader MessageType="Response"/><SystemTransaction>
<ModuleInformation Type="LPSOne" SoftwareVersion="30232593F| AP1.3.2 RB2.2.0" ImageVersion="bPlus_CN_SEG_190218">
DeviceType = bPlus
CountryCode = CN
SerialNumber = 1234567890
</ModuleInformation></SystemTransaction></Message>"#;
        let m = parse_modules(xml);
        assert_eq!("bPlus", m.device_type);
        assert_eq!("AP1.3.2 RB2.2.0", m.software_version);
        assert_eq!("bPlus_CN_SEG_190218", m.image_version);
        assert_eq!("CN", m.country_code);
        assert_eq!("1234567890", m.serial);
        assert!(m.summary().contains("bPlus · AP1.3.2 RB2.2.0 · bPlus_CN_SEG_190218"));
    }

    #[test]
    fn zip_package_extracts_firmware_and_configs() {
        let zip = crate::ziputil::testutil::build_stored_zip(&[
            (".Config/ImageVersion", b"bPlus_CN_SEG_190218"),
            ("C/CONFIG/DEFAULT.INI", b";file: CONFIG/Default.ini\r\n"),
            ("C/CONFIG/COUNTRY/CN.INI", b"[Language]\r\n"),
            ("C/CONFIG/COUNTRY/BR.INI", b"[Language]\r\n"),
            ("Firmware/CaesarAppR38173.mot", mot_text().as_bytes()),
        ]);
        let dir = std::env::temp_dir();
        let f = dir.join("scaleplex-test-bplus.zip");
        std::fs::write(&f, &zip).unwrap();
        let pkg = load_package(&f).unwrap();
        let _ = std::fs::remove_file(&f);
        assert_eq!("bPlus_CN_SEG_190218", pkg.image_version);
        assert_eq!(1, pkg.pre_files.len());
        assert!(pkg.country_files.contains_key("CN"));
        assert!(pkg.country_files.contains_key("BR"));
        // 固件文本：CRLF → LF
        assert!(pkg.firmware_text.windows(2).all(|w| w != b"\r\n"));
        assert!(pkg.firmware_text.starts_with(b"$Firmware for"));
        assert!(pkg.source.contains("CaesarAppR38173.mot"));
    }

    #[tokio::test]
    async fn mock_arts_flash_end_to_end() {
        // mock bPlus：每个连接读完请求回一条 Response；ReadAll 回模块信息
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let server = tokio::spawn(async move {
            loop {
                let Ok((mut s, _)) = listener.accept().await else { break };
                let mut acc = Vec::new();
                let mut buf = [0u8; 8192];
                loop {
                    let Ok(Ok(n)) = tokio::time::timeout(Duration::from_millis(200), s.read(&mut buf)).await
                    else {
                        break;
                    };
                    if n == 0 {
                        break;
                    }
                    acc.extend_from_slice(&buf[..n]);
                    let text = String::from_utf8_lossy(&acc);
                    if text.contains("</Message>") {
                        let resp: &[u8] = if text.contains("ReadAll") {
                            b"<Message><ARTSCommonHeader MessageType=\"Response\"/><SystemTransaction><ModuleInformation Type=\"LPSOne\" SoftwareVersion=\"X| AP1.3.2\">DeviceType = bPlus\nCountryCode = CN\n</ModuleInformation></SystemTransaction></Message>"
                        } else {
                            b"<Message><ARTSCommonHeader MessageType=\"Response\"/></Message>"
                        };
                        let _ = s.write_all(resp).await;
                        break;
                    }
                }
            }
        });
        let zip = crate::ziputil::testutil::build_stored_zip(&[
            (".Config/ImageVersion", b"bPlus_CN_SEG_190218"),
            ("C/CONFIG/DEFAULT.INI", b";file: CONFIG/Default.ini\r\n"),
            ("C/CONFIG/OPTIONS.INI", b";file: CONFIG/Options.ini\r\n"),
            ("C/CONFIG/COUNTRY/CN.INI", b"[Language]\r\n"),
            ("Firmware/CaesarAppR38173.mot", mot_text().as_bytes()),
        ]);
        let f = std::env::temp_dir().join("scaleplex-test-bplus-flash.zip");
        std::fs::write(&f, &zip).unwrap();
        let mut last = 0;
        let r = flash("127.0.0.1", &f, port, |p| last = p.percent, false, 10).await;
        let _ = std::fs::remove_file(&f);
        server.abort();
        assert!(r.ok, "mock ARTS 应刷成功：{}", r.error);
        assert_eq!("bPlus_CN_SEG_190218", r.image_version);
        assert_eq!(100, last);
    }

    #[test]
    fn flasher_module_has_port_5001() {
        assert_eq!(5001, super::super::flasher::PORT);
    }
}
