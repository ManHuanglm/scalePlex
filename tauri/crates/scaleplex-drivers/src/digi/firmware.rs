//! 寺冈固件刷写（SM100/SM101 升级模式 FTP）+ 固件包目录解析 + S-record 编解码。
//!
//! 移植自 Kotlin `DigiFtpFlasher` / `DigiFirmwareCatalog` / `DigiHeyCodec` / `DigiFirmware`：
//! - `.hey` = 标准 Motorola S-record「首尾反转 + XOR 0x4A」混淆；`.hex`/`.hey` 转 Fast Format
//!   镜像（SM101 系 1024K，SM100 主程序 **640K** 减基址 `0x10000`）；
//! - 升级模式 FTP：控制端口 SM100=1021 / 其余 1321，`PORT` 主动模式（数据监听口优先
//!   `控制口+1..+8` 且 `p1 ≤ 249`），`PORT` 后 400ms 消费应答，15ms 后发 `STOR`；
//!   SM100 设置文件按本地文件名下发；数据按 1024 字节分片；写完 shutdownOutput 再等 `226`；
//! - 固件包：目录或 zip 一组文件（主程序/BOOT/字库/设置/位图），四件套齐全且各一份才算完整。

use std::collections::HashMap;
use std::io::{Read, SeekFrom};
use std::path::{Path, PathBuf};
use std::time::Duration;

use serde::{Deserialize, Serialize};
use tokio::io::{AsyncBufReadExt, AsyncReadExt, AsyncSeekExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream};

use crate::ziputil;
use crate::DriverError;

// ===========================================================================
// 一、S-record / .hey 编解码（DigiHeyCodec）
// ===========================================================================

pub const XOR_KEY: u8 = 0x4A;
pub const IMAGE_SIZE: usize = 0x100000;
pub const SM100_IMAGE_SIZE: usize = 0xA0000;
pub const SM100_BASE: usize = 0x10000;

#[derive(Debug, Clone, Default)]
pub struct Decoded {
    pub ok: bool,
    pub reason: String,
    pub header: String,
    pub record_count: usize,
    pub bad_lines: usize,
    pub terminated: bool,
    pub start_addr: i64,
    pub end_addr: i64,
    pub payload_len: usize,
    pub srecord: String,
}

fn hex_to_bytes(s: &str) -> Option<Vec<u8>> {
    let b = s.as_bytes();
    if b.len() % 2 != 0 {
        return None;
    }
    let mut out = Vec::with_capacity(b.len() / 2);
    for i in (0..b.len()).step_by(2) {
        let hi = (b[i] as char).to_digit(16)?;
        let lo = (b[i + 1] as char).to_digit(16)?;
        out.push(((hi << 4) | lo) as u8);
    }
    Some(out)
}

fn legal_hey_byte(v: u8) -> bool {
    let plain = v ^ XOR_KEY;
    plain.is_ascii_digit() || (b'A'..=b'F').contains(&plain) || plain == b'\n' || plain == b'\r' || plain == b'S'
}

/// 快速判别 `.hey`：前 4KiB 全部落在 19 种合法字节内，且出现 S 与换行。
pub fn is_likely_hey(bytes: &[u8]) -> bool {
    if bytes.len() < 32 {
        return false;
    }
    let mut has_s = false;
    let mut has_eol = false;
    for &v in &bytes[..bytes.len().min(4096)] {
        if !legal_hey_byte(v) {
            return false;
        }
        let plain = v ^ XOR_KEY;
        if plain == b'S' {
            has_s = true;
        }
        if plain == b'\r' || plain == b'\n' {
            has_eol = true;
        }
    }
    has_s && has_eol
}

pub fn hey_plain(bytes: &[u8]) -> Vec<u8> {
    bytes.iter().rev().map(|b| *b ^ XOR_KEY).collect()
}

/// `.hey` → 解密后的明文 S-record 文本并逐行校验。
pub fn decode_hey(bytes: &[u8]) -> Decoded {
    if bytes.is_empty() {
        return Decoded { reason: "空文件".into(), ..Default::default() };
    }
    if !is_likely_hey(bytes) {
        return Decoded { reason: "不是 .hey 编码（字节集不匹配）".into(), ..Default::default() };
    }
    let plain = hey_plain(bytes);
    decode_text(&String::from_utf8_lossy(&plain))
}

/// 明文 S-record 文本逐行校验。
pub fn decode_text(text: &str) -> Decoded {
    let mut bad_lines = 0usize;
    let mut records = 0usize;
    let mut terminated = false;
    let mut header = String::new();
    let mut min_addr = i64::MAX;
    let mut max_addr: i64 = -1;
    let mut payload = 0usize;
    let mut kept: Vec<String> = Vec::new();

    for raw in text.split('\n') {
        let line = raw.trim();
        if line.len() < 4 || !line.starts_with('S') {
            continue;
        }
        let Some(body) = hex_to_bytes(&line[2..]) else {
            bad_lines += 1;
            continue;
        };
        if body.len() < 2 {
            bad_lines += 1;
            continue;
        }
        let sum: u32 = body.iter().map(|b| *b as u32).sum();
        if (sum & 0xFF) != 0xFF {
            bad_lines += 1;
            continue;
        }
        records += 1;
        kept.push(line.to_string());
        let Some(ty) = line.as_bytes().get(1).and_then(|c| (*c as char).to_digit(16)) else {
            continue;
        };
        match ty {
            0 => {
                // S0 原厂不带地址字段：长度字节之后、校验和之前是 ASCII 输出名
                let inner = &body[1..body.len() - 1];
                header = String::from_utf8_lossy(inner).trim().to_string();
            }
            7 | 8 | 9 => terminated = true,
            1 | 2 | 3 => {
                let addr_len = match ty {
                    1 => 2,
                    2 => 3,
                    _ => 4,
                };
                if body.len() < 1 + addr_len + 1 {
                    bad_lines += 1;
                    continue;
                }
                let mut addr: i64 = 0;
                for i in 0..addr_len {
                    addr = (addr << 8) | body[1 + i] as i64;
                }
                let data_len = body.len() - 1 - addr_len - 1;
                if data_len > 0 {
                    if addr < min_addr {
                        min_addr = addr;
                    }
                    if addr + data_len as i64 > max_addr {
                        max_addr = addr + data_len as i64;
                    }
                    payload += data_len;
                }
            }
            _ => {}
        }
    }

    let mut reasons: Vec<String> = Vec::new();
    if bad_lines > 0 {
        reasons.push(format!("{bad_lines} 行校验和/格式异常"));
    }
    if records == 0 {
        reasons.push("无有效 S-record 行".into());
    }
    if !terminated {
        reasons.push("缺少 S7/S8/S9 结束记录".into());
    }
    if payload == 0 {
        reasons.push("未解析到数据记录".into());
    }
    Decoded {
        ok: bad_lines == 0 && records > 0 && terminated && payload > 0,
        reason: reasons.join("；"),
        header,
        record_count: records,
        bad_lines,
        terminated,
        start_addr: if max_addr >= 0 { min_addr } else { -1 },
        end_addr: if max_addr >= 0 { max_addr - 1 } else { -1 },
        payload_len: payload,
        srecord: if kept.is_empty() {
            String::new()
        } else {
            kept.join("\r\n") + "\r\n"
        },
    }
}

pub fn srecord_header(text: &str) -> String {
    for raw in text.split('\n') {
        let line = raw.trim();
        if line.len() < 6 || !line.starts_with("S0") {
            continue;
        }
        if let Some(body) = hex_to_bytes(&line[2..]) {
            if body.len() >= 2 {
                return String::from_utf8_lossy(&body[1..body.len() - 1]).trim().to_string();
            }
        }
    }
    String::new()
}

/// 从 S0 输出名取程序槽号：`SM101_5_Mv308.out` → Some(5)。
pub fn program_slot(header: &str) -> Option<i32> {
    let b = header.as_bytes();
    let mut i = 0usize;
    while i + 4 < b.len() {
        // 匹配 SMxxx_<digit>_（大小写无关，xxx 2~3 位数字，可带 '+'）
        if (b[i] == b'S' || b[i] == b's') && (b[i + 1] == b'M' || b[i + 1] == b'm') {
            let mut j = i + 2;
            let mut digits = 0;
            while j < b.len() && b[j].is_ascii_digit() && digits < 3 {
                j += 1;
                digits += 1;
            }
            if digits >= 2 {
                if j < b.len() && b[j] == b'+' {
                    j += 1;
                }
                if j + 2 < b.len() && b[j] == b'_' && b[j + 1].is_ascii_digit() && b[j + 2] == b'_' {
                    return (b[j + 1] as char).to_digit(10).map(|v| v as i32);
                }
            }
        }
        i += 1;
    }
    None
}

/// 明文 S-record → `size` 字节镜像（空白 0xFF），`addr_bias` 为基址偏移。
pub fn srecord_to_image(text: &str, size: usize, addr_bias: usize) -> Option<Vec<u8>> {
    let mut img = vec![0xFFu8; size];
    let mut data_records = 0;
    for raw in text.split('\n') {
        let line = raw.trim();
        if line.len() < 4 || !line.starts_with('S') {
            continue;
        }
        let Some(ty) = line.as_bytes().get(1).and_then(|c| (*c as char).to_digit(10)) else {
            continue;
        };
        if !(1..=3).contains(&ty) {
            continue;
        }
        let body = hex_to_bytes(&line[2..])?;
        let sum: u32 = body.iter().map(|b| *b as u32).sum();
        if (sum & 0xFF) != 0xFF {
            return None;
        }
        let addr_len = match ty {
            1 => 2,
            2 => 3,
            _ => 4,
        };
        if body.len() < 1 + addr_len + 1 {
            continue;
        }
        let mut addr: usize = 0;
        for i in 0..addr_len {
            addr = (addr << 8) | body[1 + i] as usize;
        }
        let payload = &body[1 + addr_len..body.len() - 1];
        if addr < addr_bias {
            return None;
        }
        let off = addr - addr_bias;
        if off + payload.len() > size {
            return None;
        }
        img[off..off + payload.len()].copy_from_slice(payload);
        data_records += 1;
    }
    if data_records > 0 {
        Some(img)
    } else {
        None
    }
}

pub fn to_fast_format_image(bytes: &[u8], size: usize) -> Option<Vec<u8>> {
    let d = decode_hey(bytes);
    if !d.ok {
        return None;
    }
    srecord_to_image(&d.srecord, size, 0)
}

pub fn hex_to_fast_format_image(bytes: &[u8], size: usize) -> Option<Vec<u8>> {
    let text = String::from_utf8_lossy(bytes);
    if !text.trim_start().starts_with('S') {
        return None;
    }
    if !decode_text(&text).ok {
        return None;
    }
    srecord_to_image(&text, size, 0)
}

pub fn hex_to_sm100_image(bytes: &[u8]) -> Option<Vec<u8>> {
    let text = String::from_utf8_lossy(bytes);
    if !text.trim_start().starts_with('S') || !decode_text(&text).ok {
        return None;
    }
    srecord_to_image(&text, SM100_IMAGE_SIZE, SM100_BASE)
}

pub fn hey_to_sm100_image(bytes: &[u8]) -> Option<Vec<u8>> {
    let d = decode_hey(bytes);
    if !d.ok {
        return None;
    }
    srecord_to_image(&d.srecord, SM100_IMAGE_SIZE, SM100_BASE)
}

pub fn slot_of(bytes: &[u8]) -> Option<i32> {
    let text = if is_likely_hey(bytes) {
        String::from_utf8_lossy(&hey_plain(bytes)).into_owned()
    } else {
        String::from_utf8_lossy(bytes).into_owned()
    };
    program_slot(&srecord_header(&text))
}

// ===========================================================================
// 二、固件文件/包模型与目录解析（DigiFirmwareCatalog）
// ===========================================================================

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum FirmwareFileKind {
    Main,
    Boot,
    Font,
    Setting,
    Bmap,
    Unknown,
}

impl FirmwareFileKind {
    pub fn key(&self) -> &'static str {
        match self {
            FirmwareFileKind::Main => "main",
            FirmwareFileKind::Boot => "boot",
            FirmwareFileKind::Font => "font",
            FirmwareFileKind::Setting => "setting",
            FirmwareFileKind::Bmap => "bmap",
            FirmwareFileKind::Unknown => "unknown",
        }
    }

    pub fn from_key(key: &str) -> FirmwareFileKind {
        match key {
            "main" => FirmwareFileKind::Main,
            "boot" => FirmwareFileKind::Boot,
            "font" => FirmwareFileKind::Font,
            "setting" => FirmwareFileKind::Setting,
            "bmap" => FirmwareFileKind::Bmap,
            _ => FirmwareFileKind::Unknown,
        }
    }

    /// 按扩展名与文件名推断类型（`_B`/`Bv` 为引导程序，`_M`/`Mv` 为主程序）。
    pub fn infer(name: &str) -> FirmwareFileKind {
        let lower = name.to_lowercase();
        let ext = lower.rsplit('.').next().unwrap_or("");
        match ext {
            "bin" => FirmwareFileKind::Font,
            "txb" => FirmwareFileKind::Setting,
            "bap" => FirmwareFileKind::Bmap,
            "hex" | "hey" => {
                if is_boot_name(&lower) {
                    FirmwareFileKind::Boot
                } else {
                    FirmwareFileKind::Main
                }
            }
            _ => FirmwareFileKind::Unknown,
        }
    }
}

fn is_boot_name(lower: &str) -> bool {
    if lower.contains("boot") {
        return true;
    }
    let b = lower.as_bytes();
    for i in 0..b.len() {
        if b[i] == b'_' || b[i] == b'-' || b[i] == b'(' {
            if i + 1 < b.len() && b[i + 1] == b'b' {
                if i + 2 < b.len() {
                    let c = b[i + 2];
                    if c == b'v' || c.is_ascii_digit() {
                        return true;
                    }
                    if c == b'_' || c == b'-' {
                        return true;
                    }
                }
            }
        }
    }
    false
}

/// 型号归一化：去 `+`、`-`、空格并转大写。
pub fn normalize_model(raw: &str) -> String {
    raw.to_uppercase().replace(['+', '-', ' '], "").trim().to_string()
}

/// 版本号归一化：`v114` / `V114` / `0114` / `Mv114` → `1.14`。
pub fn normalize_version(raw: &str) -> String {
    let bytes = raw.as_bytes();
    let mut digits = String::new();
    let mut i = 0;
    while i + 1 < bytes.len() {
        if bytes[i].is_ascii_digit() {
            let start = i;
            while i < bytes.len() && bytes[i].is_ascii_digit() && i - start < 4 {
                i += 1;
            }
            let run = &raw[start..i];
            if (2..=4).contains(&run.len()) {
                digits = run.to_string();
                break;
            }
            continue;
        }
        i += 1;
    }
    if digits.is_empty() {
        return raw.trim().to_string();
    }
    let trimmed = digits.trim_start_matches('0');
    let trimmed = if trimmed.is_empty() { "0" } else { trimmed };
    if trimmed.len() < 3 {
        return raw.trim().to_string();
    }
    let major = &trimmed[0..1];
    let mut minor = trimmed[1..].to_string();
    while minor.len() < 2 {
        minor.push('0');
    }
    minor.truncate(2);
    format!("{major}.{minor}")
}

/// 从包名/文件名里取固件族：STE47 / STE48 / SM100 / SM100+ …
pub fn family_of(text: &str) -> String {
    let upper = text.to_uppercase();
    if let Some(i) = upper.find("STE") {
        let rest = &upper[i + 3..];
        let rest = rest.strip_prefix(' ').unwrap_or(rest);
        let digits: String = rest.chars().take_while(|c| c.is_ascii_digit()).collect();
        if digits.len() == 2 {
            return format!("STE{digits}");
        }
    }
    let compact = upper.replace(['-', ' '], "");
    if compact.contains("SM100+") {
        return "SM100+".into();
    }
    if compact.contains("SM100") {
        return "SM100".into();
    }
    String::new()
}

fn find_model(text: &str) -> Option<String> {
    // 优先括号里的型号，其次前缀，其次任意位置
    let bytes = text.as_bytes();
    let mut inside_paren: Option<String> = None;
    let mut any: Option<String> = None;
    let mut depth = 0i32;
    let mut i = 0usize;
    while i + 4 < bytes.len() {
        let c = bytes[i];
        if c == b'(' {
            depth += 1;
        } else if c == b')' {
            depth = (depth - 1).max(0);
        }
        let is_sm = (c == b'S' || c == b's') && (bytes[i + 1] == b'M' || bytes[i + 1] == b'm');
        let is_rm = (c == b'R' || c == b'r') && (bytes[i + 1] == b'M' || bytes[i + 1] == b'm');
        if is_sm || is_rm {
            let mut j = i + 2;
            if j < bytes.len() && (bytes[j] == b'-' || bytes[j] == b' ') {
                j += 1;
            }
            let need = if is_sm { 3 } else { 2 };
            let start = j;
            while j < bytes.len() && bytes[j].is_ascii_digit() && j - start < need {
                j += 1;
            }
            if j - start == need {
                let m = normalize_model(&text[i..j]);
                if depth > 0 && inside_paren.is_none() {
                    inside_paren = Some(m.clone());
                }
                if any.is_none() {
                    any = Some(m);
                }
                i = j;
                continue;
            }
        }
        i += 1;
    }
    inside_paren.or(any)
}

fn find_version(text: &str) -> Option<String> {
    let b = text.as_bytes();
    // 先找 [A-Za-z]v(\d{2,4})
    for i in 0..b.len() {
        if (b[i] == b'v' || b[i] == b'V') && i > 0 && b[i - 1].is_ascii_alphabetic() {
            let mut j = i + 1;
            let start = j;
            while j < b.len() && b[j].is_ascii_digit() && j - start < 4 {
                j += 1;
            }
            if j - start >= 2 {
                return Some(text[start..j].to_string());
            }
        }
    }
    for i in 0..b.len() {
        if b[i] == b'v' || b[i] == b'V' {
            let mut j = i + 1;
            let start = j;
            while j < b.len() && b[j].is_ascii_digit() && j - start < 4 {
                j += 1;
            }
            if j - start >= 2 {
                return Some(text[start..j].to_string());
            }
        }
    }
    None
}

fn le_u32(b: &[u8], off: usize) -> u32 {
    if off + 4 > b.len() {
        return 0;
    }
    u32::from_le_bytes([b[off], b[off + 1], b[off + 2], b[off + 3]])
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FirmwareFile {
    pub path: String,
    pub name: String,
    pub kind: FirmwareFileKind,
    pub model: String,
    pub version: String,
    pub size: u64,
    pub start_addr: i64,
    pub end_addr: i64,
    pub payload_len: i64,
    pub tag: String,
    pub valid: bool,
    pub note: String,
}

impl FirmwareFile {
    pub fn address_range(&self) -> String {
        if self.start_addr >= 0 && self.end_addr >= self.start_addr {
            format!("0x{:X}-0x{:X}", self.start_addr, self.end_addr)
        } else {
            "-".into()
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FirmwarePackage {
    pub name: String,
    pub location: String,
    pub model: String,
    pub version: String,
    pub files: Vec<FirmwareFile>,
    pub complete: bool,
    pub warnings: Vec<String>,
}

const FLASH_ORDER: &[FirmwareFileKind] = &[
    FirmwareFileKind::Main,
    FirmwareFileKind::Boot,
    FirmwareFileKind::Font,
    FirmwareFileKind::Setting,
    FirmwareFileKind::Bmap,
];

impl FirmwarePackage {
    pub fn total_bytes(&self) -> u64 {
        self.files.iter().map(|f| f.size).sum()
    }

    pub fn family(&self) -> String {
        let f = family_of(&self.name);
        if !f.is_empty() {
            return f;
        }
        for file in &self.files {
            let ff = family_of(&file.name);
            if !ff.is_empty() {
                return ff;
            }
        }
        String::new()
    }

    pub fn ordered_files(&self) -> Vec<FirmwareFile> {
        let mut out = Vec::new();
        for kind in FLASH_ORDER {
            for f in self.files.iter().filter(|f| f.kind == *kind) {
                out.push(f.clone());
            }
        }
        for f in self.files.iter().filter(|f| f.kind == FirmwareFileKind::Unknown) {
            out.push(f.clone());
        }
        out
    }

    pub fn matches_model(&self, device_model: &str) -> bool {
        let want = normalize_model(device_model);
        if want.is_empty() {
            return false;
        }
        let mut candidates = vec![want.clone()];
        if want.starts_with("SM110") {
            candidates.push("SM101".into());
        }
        self.files.iter().any(|f| candidates.contains(&normalize_model(&f.model)))
            || candidates.contains(&normalize_model(&self.model))
    }
}

#[derive(Debug, Clone)]
struct HeaderMeta {
    model: String,
    start: u32,
    end: u32,
    len: u32,
    version: String,
    tag: String,
    valid: bool,
    note: String,
}

fn parse_container_header(head: &[u8], read: usize, size: u64) -> Option<HeaderMeta> {
    if read < 42 {
        return None;
    }
    let magic_raw = String::from_utf8_lossy(&head[..32.min(head.len())]);
    let trimmed = magic_raw.trim_end_matches(['\0', ' ']).to_string();
    let upper = trimmed.to_uppercase();
    let mut model = String::new();
    let header_size: u32;
    if upper == "STARTADDRESSENDADDRESSFILELENGTH" {
        header_size = 128;
    } else if upper.contains("UPDATESTARTADDENDADDLENVER") {
        header_size = 58;
        model = trimmed.split(' ').next().unwrap_or("").trim().to_string();
    } else if upper.contains("UPDATESTARTADDRENDADDRLENVER") {
        header_size = 58;
        if let Some(idx) = upper.find("UPDATE") {
            model = trimmed[..idx].trim().to_string();
        }
    } else {
        return None;
    }
    let start = le_u32(head, 32);
    let end = le_u32(head, 36);
    let len = le_u32(head, 40);
    let has_version = header_size == 58;
    let version = if has_version && head.len() >= 48 {
        String::from_utf8_lossy(&head[44..48]).trim().to_string()
    } else {
        String::new()
    };
    let tag = if has_version && head.len() >= 58 {
        String::from_utf8_lossy(&head[50..58]).trim().trim_end_matches(['\0', ' ']).to_string()
    } else {
        "LEGACY".into()
    };
    let span_ok = end >= start && (end as i64 - start as i64 + 1) == len as i64;
    let size_ok = if has_version { len as u64 == size } else { len as u64 == size.saturating_sub(header_size as u64) };
    if !span_ok && !size_ok {
        return None;
    }
    let mut notes = Vec::new();
    if !span_ok {
        notes.push(format!("地址区间 0x{start:X}-0x{end:X} 与长度 {len} 不一致"));
    }
    if !size_ok {
        notes.push(format!("长度 {len} 与文件大小 {size} 不符"));
    }
    Some(HeaderMeta {
        model,
        start,
        end,
        len,
        version,
        tag,
        valid: span_ok && size_ok,
        note: notes.join("；"),
    })
}

fn parse_container_file(file: &Path) -> Option<FirmwareFile> {
    let mut bytes = std::fs::File::open(file).ok()?;
    let mut head = vec![0u8; 128];
    let read = bytes.read(&mut head).ok()?;
    let size = std::fs::metadata(file).ok()?.len();
    let name = file.file_name()?.to_string_lossy().to_string();
    let Some(meta) = parse_container_header(&head, read, size) else {
        return parse_opaque_file(file);
    };
    Some(FirmwareFile {
        path: file.to_string_lossy().to_string(),
        name: name.clone(),
        kind: FirmwareFileKind::infer(&name),
        model: if meta.model.is_empty() {
            find_model(&name).unwrap_or_default()
        } else {
            meta.model.clone()
        },
        version: {
            let raw = if meta.version.is_empty() {
                find_version(&name).unwrap_or_default()
            } else {
                meta.version.clone()
            };
            normalize_version(&raw)
        },
        size,
        start_addr: meta.start as i64,
        end_addr: meta.end as i64,
        payload_len: meta.len as i64,
        tag: meta.tag,
        valid: meta.valid,
        note: meta.note,
    })
}

fn parse_srecord_file(file: &Path) -> Option<FirmwareFile> {
    let bytes = std::fs::read(file).ok()?;
    let text = String::from_utf8_lossy(&bytes);
    let name = file.file_name()?.to_string_lossy().to_string();
    let header = srecord_header(&text);
    let mut min_addr = i64::MAX;
    let mut max_addr: i64 = -1;
    let mut payload = 0i64;
    let mut bad_lines = 0usize;
    let mut terminated = false;
    for raw in text.split('\n') {
        let line = raw.trim();
        if line.len() < 4 || !line.starts_with('S') {
            continue;
        }
        let Some(body) = hex_to_bytes(&line[2..]) else {
            bad_lines += 1;
            continue;
        };
        let sum: u32 = body.iter().map(|b| *b as u32).sum();
        if (sum & 0xFF) != 0xFF {
            bad_lines += 1;
        }
        let Some(ty) = line.as_bytes().get(1).and_then(|c| (*c as char).to_digit(10)) else {
            continue;
        };
        if ty == 8 || ty == 9 {
            terminated = true;
            continue;
        }
        let addr_len = match ty {
            1 => 2,
            2 => 3,
            3 => 4,
            _ => 0,
        };
        if addr_len == 0 || body.len() < addr_len + 2 {
            continue;
        }
        let mut addr: i64 = 0;
        for i in 0..addr_len {
            addr = (addr << 8) | body[1 + i] as i64;
        }
        let data_len = body.len() - addr_len - 2;
        if data_len > 0 {
            if addr < min_addr {
                min_addr = addr;
            }
            if addr + data_len as i64 > max_addr {
                max_addr = addr + data_len as i64;
            }
            payload += data_len as i64;
        }
    }
    let source = if header.is_empty() { name.clone() } else { header.clone() };
    let model = find_model(&source).or_else(|| find_model(&name)).unwrap_or_default();
    let version = normalize_version(
        &find_version(&source).or_else(|| find_version(&name)).unwrap_or_default(),
    );
    let mut notes = Vec::new();
    if bad_lines > 0 {
        notes.push(format!("{bad_lines} 行校验和/格式异常"));
    }
    if !terminated {
        notes.push("缺少 S8/S9 结束记录".into());
    }
    if payload <= 0 {
        notes.push("未解析到数据记录".into());
    }
    Some(FirmwareFile {
        path: file.to_string_lossy().to_string(),
        name: name.clone(),
        kind: FirmwareFileKind::infer(&name),
        model,
        version,
        size: bytes.len() as u64,
        start_addr: if max_addr >= 0 { min_addr } else { -1 },
        end_addr: if max_addr >= 0 { max_addr - 1 } else { -1 },
        payload_len: payload,
        tag: "S-RECORD".into(),
        valid: bad_lines == 0 && terminated && payload > 0,
        note: notes.join("；"),
    })
}

fn parse_hey_file(file: &Path) -> Option<FirmwareFile> {
    let bytes = std::fs::read(file).ok()?;
    let decoded = decode_hey(&bytes);
    let name = file.file_name()?.to_string_lossy().to_string();
    let source = if decoded.header.is_empty() {
        name.clone()
    } else {
        decoded.header.clone()
    };
    let model = find_model(&source).or_else(|| find_model(&name)).unwrap_or_default();
    let version = normalize_version(
        &find_version(&source).or_else(|| find_version(&name)).unwrap_or_default(),
    );
    Some(FirmwareFile {
        path: file.to_string_lossy().to_string(),
        name: name.clone(),
        kind: FirmwareFileKind::infer(&name),
        model,
        version,
        size: bytes.len() as u64,
        start_addr: decoded.start_addr,
        end_addr: decoded.end_addr,
        payload_len: decoded.payload_len as i64,
        tag: if decoded.ok { "HEY/SREC".into() } else { "HEY".into() },
        valid: decoded.ok,
        note: if decoded.ok {
            format!("S-record 校验通过：{} 条 / {} 字节", decoded.record_count, decoded.payload_len)
        } else {
            format!("校验失败：{}", decoded.reason)
        },
    })
}

fn parse_opaque_file(file: &Path) -> Option<FirmwareFile> {
    let name = file.file_name()?.to_string_lossy().to_string();
    let size = std::fs::metadata(file).ok()?.len();
    let ext = name.rsplit('.').next().unwrap_or("").to_uppercase();
    Some(FirmwareFile {
        path: file.to_string_lossy().to_string(),
        name: name.clone(),
        kind: FirmwareFileKind::infer(&name),
        model: find_model(&name).unwrap_or_default(),
        version: normalize_version(&find_version(&name).unwrap_or_default()),
        size,
        start_addr: -1,
        end_addr: -1,
        payload_len: -1,
        tag: ext,
        valid: size > 0,
        note: String::new(),
    })
}

/// 解析单个固件文件（内容识别；不抛异常）。
pub fn parse_firmware_file(file: &Path) -> Option<FirmwareFile> {
    let name = file.file_name()?.to_string_lossy().to_string();
    let kind = FirmwareFileKind::infer(&name);
    match kind {
        FirmwareFileKind::Font | FirmwareFileKind::Setting | FirmwareFileKind::Bmap => {
            parse_container_file(file).or_else(|| parse_opaque_file(file))
        }
        FirmwareFileKind::Main | FirmwareFileKind::Boot => match file.extension().and_then(|e| e.to_str()) {
            Some(ext) if ext.eq_ignore_ascii_case("hex") => parse_srecord_file(file),
            Some(ext) if ext.eq_ignore_ascii_case("hey") => parse_hey_file(file),
            _ => parse_opaque_file(file),
        },
        FirmwareFileKind::Unknown => parse_opaque_file(file),
    }
}

fn version_key(v: &str) -> i32 {
    let mut parts = v.split('.');
    let major: i32 = parts.next().and_then(|s| s.parse().ok()).unwrap_or(0);
    let minor: i32 = parts.next().and_then(|s| s.parse().ok()).unwrap_or(0);
    major * 100 + minor
}

pub fn build_package(name: &str, location: &str, files: Vec<FirmwareFile>) -> FirmwarePackage {
    // 型号取多数票
    let mut counts: HashMap<String, usize> = HashMap::new();
    for f in &files {
        if !f.model.is_empty() {
            *counts.entry(normalize_model(&f.model)).or_insert(0) += 1;
        }
    }
    let model = counts
        .into_iter()
        .max_by_key(|(_, c)| *c)
        .map(|(m, _)| m)
        .unwrap_or_default();
    let mains: Vec<&FirmwareFile> = files
        .iter()
        .filter(|f| f.kind == FirmwareFileKind::Main && !f.version.is_empty())
        .collect();
    let version = mains
        .iter()
        .max_by_key(|f| version_key(&f.version))
        .map(|f| f.version.clone())
        .or_else(|| files.iter().find(|f| !f.version.is_empty()).map(|f| f.version.clone()))
        .unwrap_or_default();

    let required = [
        FirmwareFileKind::Main,
        FirmwareFileKind::Font,
        FirmwareFileKind::Setting,
        FirmwareFileKind::Bmap,
    ];
    let count_of = |k: FirmwareFileKind| files.iter().filter(|f| f.kind == k).count();
    let missing: Vec<&FirmwareFileKind> = required.iter().filter(|&&k| count_of(k) == 0).collect();
    let duplicated: Vec<&FirmwareFileKind> = required.iter().filter(|&&k| count_of(k) > 1).collect();
    let mut warnings = Vec::new();
    if !missing.is_empty() {
        warnings.push(format!(
            "缺少：{}",
            missing.iter().map(|k| k.key()).collect::<Vec<_>>().join("、")
        ));
    }
    for k in &duplicated {
        warnings.push(format!("{} 有 {} 份，请核对版本", k.key(), count_of(**k)));
    }
    if count_of(FirmwareFileKind::Boot) == 0 {
        warnings.push("无引导程序（若秤端 boot 已是新版可忽略）".into());
    }
    for f in files.iter().filter(|f| !f.valid) {
        warnings.push(format!(
            "{}：{}",
            f.name,
            if f.note.is_empty() { "校验未通过" } else { &f.note }
        ));
    }
    let mut sorted = files.clone();
    sorted.sort_by(|a, b| {
        let oa = FLASH_ORDER.iter().position(|k| *k == a.kind).unwrap_or(99);
        let ob = FLASH_ORDER.iter().position(|k| *k == b.kind).unwrap_or(99);
        oa.cmp(&ob).then_with(|| a.name.cmp(&b.name))
    });
    let complete = missing.is_empty() && duplicated.is_empty() && files.iter().all(|f| f.valid);
    FirmwarePackage {
        name: name.to_string(),
        location: location.to_string(),
        model,
        version,
        files: sorted,
        complete,
        warnings,
    }
}

pub fn parse_zip_package(file: &Path) -> Option<FirmwarePackage> {
    let bytes = std::fs::read(file).ok()?;
    if !ziputil::is_zip(&bytes) {
        return None;
    }
    let stem = file.file_stem()?.to_string_lossy().to_string();
    let mut files = Vec::new();
    for entry in ziputil::zip_names(&bytes) {
        let base = entry.rsplit('/').next().unwrap_or(&entry).to_string();
        let kind = FirmwareFileKind::infer(&base);
        if kind == FirmwareFileKind::Unknown {
            continue;
        }
        let Ok(data) = ziputil::read_zip_entry(&bytes, &entry) else { continue };
        let path_display = format!("{}!/{}", file.display(), entry);
        let size = data.len() as u64;
        let container_like = matches!(
            kind,
            FirmwareFileKind::Font | FirmwareFileKind::Setting | FirmwareFileKind::Bmap
        );
        if container_like {
            if let Some(meta) = parse_container_header(&data, data.len().min(128), size) {
                let model = if meta.model.is_empty() {
                    find_model(&entry).unwrap_or_default()
                } else {
                    meta.model.clone()
                };
                let version_raw = if meta.version.is_empty() {
                    find_version(&entry).unwrap_or_default()
                } else {
                    meta.version.clone()
                };
                files.push(FirmwareFile {
                    path: path_display,
                    name: base.clone(),
                    kind,
                    model,
                    version: normalize_version(&version_raw),
                    size,
                    start_addr: meta.start as i64,
                    end_addr: meta.end as i64,
                    payload_len: meta.len as i64,
                    tag: meta.tag,
                    valid: meta.valid,
                    note: if meta.note.is_empty() {
                        format!("来自压缩包 {}", file.display())
                    } else {
                        format!("{}；来自压缩包 {}", meta.note, file.display())
                    },
                });
            } else {
                files.push(FirmwareFile {
                    path: path_display,
                    name: base.clone(),
                    kind,
                    model: find_model(&entry).unwrap_or_default(),
                    version: normalize_version(&find_version(&entry).unwrap_or_default()),
                    size,
                    start_addr: -1,
                    end_addr: -1,
                    payload_len: -1,
                    tag: base.rsplit('.').next().unwrap_or("").to_uppercase(),
                    valid: size > 0,
                    note: format!("裸镜像（无容器头），来自压缩包 {}", file.display()),
                });
            }
        } else if base.to_lowercase().ends_with(".hey") {
            let decoded = decode_hey(&data);
            let source = if decoded.header.is_empty() { base.clone() } else { decoded.header.clone() };
            files.push(FirmwareFile {
                path: path_display,
                name: base.clone(),
                kind,
                model: find_model(&source).or_else(|| find_model(&entry)).unwrap_or_default(),
                version: normalize_version(
                    &find_version(&source).or_else(|| find_version(&entry)).unwrap_or_default(),
                ),
                size,
                start_addr: decoded.start_addr,
                end_addr: decoded.end_addr,
                payload_len: decoded.payload_len as i64,
                tag: if decoded.ok { "HEY/SREC".into() } else { "HEY".into() },
                valid: decoded.ok,
                note: format!(
                    "{}；来自压缩包 {}",
                    if decoded.ok {
                        format!("S-record 校验通过：{} 条 / {} 字节", decoded.record_count, decoded.payload_len)
                    } else {
                        format!("校验失败：{}", decoded.reason)
                    },
                    file.display()
                ),
            });
        } else {
            files.push(FirmwareFile {
                path: path_display,
                name: base.clone(),
                kind,
                model: find_model(&entry).unwrap_or_default(),
                version: normalize_version(&find_version(&entry).unwrap_or_default()),
                size,
                start_addr: -1,
                end_addr: -1,
                payload_len: -1,
                tag: base.rsplit('.').next().unwrap_or("").to_uppercase(),
                valid: size > 0,
                note: format!("来自压缩包 {}", file.display()),
            });
        }
    }
    if files.is_empty() {
        return None;
    }
    Some(build_package(&stem, &file.to_string_lossy(), files))
}

fn is_firmware_name(name: &str) -> bool {
    name.to_lowercase().ends_with(".zip") || FirmwareFileKind::infer(name) != FirmwareFileKind::Unknown
}

fn dir_contains_firmware(dir: &Path, max_depth: usize) -> bool {
    if !dir.is_dir() {
        return false;
    }
    fn walk(dir: &Path, depth: usize, max_depth: usize) -> bool {
        let Ok(rd) = std::fs::read_dir(dir) else { return false };
        for e in rd.flatten() {
            let p = e.path();
            let name = e.file_name().to_string_lossy().to_string();
            if name.starts_with('.') {
                continue;
            }
            if p.is_file() && is_firmware_name(&name) {
                return true;
            }
            if p.is_dir() && depth < max_depth && walk(&p, depth + 1, max_depth) {
                return true;
            }
        }
        false
    }
    walk(dir, 0, max_depth)
}

/// 列出可作为扫描根的固件目录：root + 一级子目录中（任意深度≤4）含固件文件的。
pub fn firmware_groups(root: &Path) -> Vec<PathBuf> {
    if !root.is_dir() {
        return Vec::new();
    }
    let mut out = Vec::new();
    if dir_contains_firmware(root, 4) {
        out.push(root.to_path_buf());
    }
    if let Ok(rd) = std::fs::read_dir(root) {
        let mut subs: Vec<PathBuf> = rd
            .flatten()
            .map(|e| e.path())
            .filter(|p| p.is_dir())
            .collect();
        subs.sort();
        for s in subs {
            if dir_contains_firmware(&s, 4) {
                out.push(s);
            }
        }
    }
    out
}

/// 扫描根目录下的全部升级包（目录 + zip），按完整度、机型、版本排序。
pub fn scan_packages(root: &Path, max_depth: usize) -> Vec<FirmwarePackage> {
    if !root.is_dir() {
        return Vec::new();
    }
    let mut packages: Vec<FirmwarePackage> = Vec::new();
    let mut by_dir: Vec<(PathBuf, Vec<FirmwareFile>)> = Vec::new();

    fn walk(
        dir: &Path,
        depth: usize,
        max_depth: usize,
        packages: &mut Vec<FirmwarePackage>,
        by_dir: &mut Vec<(PathBuf, Vec<FirmwareFile>)>,
    ) {
        let Ok(rd) = std::fs::read_dir(dir) else { return };
        let mut entries: Vec<_> = rd.flatten().map(|e| e.path()).collect();
        entries.sort();
        for p in entries {
            let name = p.file_name().map(|s| s.to_string_lossy().to_string()).unwrap_or_default();
            if name.starts_with('.') || name == "node_modules" {
                continue;
            }
            if p.is_dir() {
                if depth < max_depth {
                    walk(&p, depth + 1, max_depth, packages, by_dir);
                }
                continue;
            }
            let lower = name.to_lowercase();
            if lower.ends_with(".zip") {
                if let Some(pkg) = parse_zip_package(&p) {
                    packages.push(pkg);
                }
            } else if FirmwareFileKind::infer(&name) != FirmwareFileKind::Unknown {
                if let Some(f) = parse_firmware_file(&p) {
                    let parent = p.parent().map(|x| x.to_path_buf()).unwrap_or_default();
                    if let Some((_, list)) = by_dir.iter_mut().find(|(d, _)| *d == parent) {
                        list.push(f);
                    } else {
                        by_dir.push((parent, vec![f]));
                    }
                }
            }
        }
    }
    walk(root, 0, max_depth, &mut packages, &mut by_dir);

    for (dir, files) in by_dir {
        let name = dir.file_name().map(|s| s.to_string_lossy().to_string()).unwrap_or_default();
        packages.push(build_package(&name, &dir.to_string_lossy(), files));
    }

    // 同内容签名去重（优先保留目录版本）
    let mut seen: HashMap<String, usize> = HashMap::new();
    let mut deduped: Vec<FirmwarePackage> = Vec::new();
    for pkg in packages {
        let sig = format!("{}|{}|{}|{}", normalize_model(&pkg.model), pkg.version, pkg.total_bytes(), pkg.files.len());
        if let Some(&idx) = seen.get(&sig) {
            if deduped[idx].location.to_lowercase().ends_with(".zip") && !pkg.location.to_lowercase().ends_with(".zip") {
                deduped[idx] = pkg;
            }
        } else {
            seen.insert(sig, deduped.len());
            deduped.push(pkg);
        }
    }
    deduped.sort_by(|a, b| {
        b.complete
            .cmp(&a.complete)
            .then_with(|| a.model.cmp(&b.model))
            .then_with(|| version_key(&b.version).cmp(&version_key(&a.version)))
            .then_with(|| a.name.cmp(&b.name))
    });
    deduped
}

// ===========================================================================
// 三、寺冈升级模式 FTP 刷写（DigiFtpFlasher）
// ===========================================================================

pub const PORT: u16 = 1321;
pub const SM100_PORT: u16 = 1021;
pub const SM100_DATA_PORT: u16 = 1020;
pub const MAX_PORT_COMMAND_PORT: u16 = 249 * 256 + 255;
pub const USER: &str = "ste";
pub const PASSWORD: &str = "digiscale";
const CONNECT_TIMEOUT_MS: u64 = 3000;
const READ_TIMEOUT_MS: u64 = 15000;
const WRITE_TIMEOUT_MS: u64 = 180_000;
const PORT_REPLY_TIMEOUT_MS: u64 = 400;
const PORT_TO_STOR_GAP_MS: u64 = 15;
const DATA_BLOCK_SIZE: usize = 1024;
const ROUND_LIMIT: usize = 3;
const ADDR_HEADER_SIZE: usize = 128;
const ADDR_HEADER_MAGIC: &[u8] = b"STARTADDRESSENDADDRESSFILELENGTH";

/// 按机型选择升级模式端口：SM100 系 1021，其余 1321。
pub fn port_for(model: &str) -> u16 {
    if normalize_model(model) == "SM100" {
        SM100_PORT
    } else {
        PORT
    }
}

/// 型号 → 虚拟路径前缀：`<sm101>`。
pub fn path_prefix(model: &str) -> String {
    format!("<{}>", normalize_model(model).to_lowercase())
}

/// 文件本身是不是 SM100 系固件包（`STE16…` 开头或含 `SM100`）。
pub fn is_sm100_file(name: &str) -> bool {
    let n = name.to_uppercase();
    n.starts_with("STE16") || n.contains("SM100")
}

fn find_hex_tag(file_name: &str) -> String {
    // 匹配 (?:FONT|const)_([A-Za-z0-9]{2,4})_
    let up = file_name.to_uppercase();
    for prefix in ["FONT_", "CONST_"] {
        if let Some(i) = up.find(prefix) {
            let rest = &file_name[i + prefix.len()..];
            let tag: String = rest.chars().take_while(|c| c.is_ascii_alphanumeric()).collect();
            if (2..=4).contains(&tag.len()) && rest.as_bytes().get(tag.len()) == Some(&b'_') {
                return tag;
            }
        }
    }
    String::new()
}

/// 按优先级列出某类型所有可能的 STOR 目标名。
pub fn candidate_targets(
    model: &str,
    kind: FirmwareFileKind,
    file_name: &str,
    slot: Option<i32>,
) -> Vec<String> {
    let p = path_prefix(model);
    let m = normalize_model(model);
    let base = m.to_lowercase();
    let ext = file_name.rsplit('.').next().unwrap_or("").to_lowercase();
    let ext = if file_name.contains('.') { ext } else { String::new() };
    let tag = find_hex_tag(file_name);
    let mut out: Vec<String> = Vec::new();
    match kind {
        FirmwareFileKind::Main | FirmwareFileKind::Boot => {
            let dir = if kind == FirmwareFileKind::Main { "main" } else { "boot" };
            let defaults: Vec<i32> = if m == "SM100" {
                if kind == FirmwareFileKind::Boot {
                    vec![1, 2, 3, 4]
                } else {
                    vec![3, 4, 1, 2]
                }
            } else {
                vec![5, 6]
            };
            let mut slots: Vec<i32> = Vec::new();
            if let Some(s) = slot {
                slots.push(s);
            }
            for d in defaults {
                if !slots.contains(&d) {
                    slots.push(d);
                }
            }
            for n in slots {
                out.push(format!("{p}{dir}/program{n}.hex"));
                out.push(format!("{p}{dir}/program{n}"));
            }
            out.push(format!("{p}{dir}/program"));
            out.push(format!("{p}{dir}/program.hex"));
            out.push(format!("{p}{dir}/program.bin"));
        }
        FirmwareFileKind::Font => {
            if m == "SM100" {
                out.push(format!("{base}font_0B0000.bin"));
            }
            out.push(format!("{base}font.bin"));
            if !tag.is_empty() {
                out.push(format!("{base}font_{tag}.bin"));
            }
            out.push(format!("{base}font"));
            out.push(format!("{base}font.{ext}"));
        }
        FirmwareFileKind::Setting => {
            out.push(format!("{base}const.txb"));
            if !tag.is_empty() {
                out.push(format!("{base}const_{tag}.txb"));
            }
            out.push(format!("{base}const"));
            out.push(format!("{base}const.{ext}"));
        }
        FirmwareFileKind::Bmap => {
            out.push(format!("{base}bmap.bap"));
            out.push(format!("{base}bmap"));
            out.push(format!("{base}bmap.{ext}"));
        }
        FirmwareFileKind::Unknown => {}
    }
    out.retain(|t| !t.ends_with('.'));
    let mut dedup = Vec::new();
    for t in out {
        if !dedup.contains(&t) {
            dedup.push(t);
        }
    }
    dedup
}

pub fn target_path(model: &str, kind: FirmwareFileKind) -> Option<String> {
    candidate_targets(model, kind, "", None).into_iter().next()
}

/// 组 FTP PORT 命令：`PORT 10,10,10,33,203,59`。
pub fn port_command(local_ip: &str, port: u16) -> String {
    format!(
        "PORT {},{},{}",
        local_ip.replace('.', ","),
        (port >> 8) & 0xFF,
        port & 0xFF
    )
}

/// 解析 227 应答里的被动模式端口。
pub fn parse_passive_port(reply: &str) -> Option<u16> {
    if !reply.starts_with("227") {
        return None;
    }
    let start = reply.find('(')?;
    let end = reply[start..].find(')')? + start;
    let nums: Vec<u16> = reply[start + 1..end]
        .split(',')
        .map(|s| s.trim().parse().ok())
        .collect::<Option<Vec<u16>>>()?;
    if nums.len() != 6 || nums[..4].iter().any(|v| *v > 255) || nums[4] > 255 || nums[5] > 255 {
        return None;
    }
    Some(nums[4] * 256 + nums[5])
}

/// 读取并校验 128 字节地址头：返回 (start, payload_len)。
pub fn read_addr_header(file: &Path) -> Option<(u32, u32)> {
    let mut f = std::fs::File::open(file).ok()?;
    let size = f.metadata().ok()?.len();
    if size <= ADDR_HEADER_SIZE as u64 {
        return None;
    }
    let mut head = [0u8; ADDR_HEADER_SIZE];
    f.read_exact(&mut head).ok()?;
    if &head[..ADDR_HEADER_MAGIC.len()] != ADDR_HEADER_MAGIC {
        return None;
    }
    let start = le_u32(&head, 0x20);
    let len = le_u32(&head, 0x28);
    if len == 0 || ADDR_HEADER_SIZE as u64 + len as u64 > size {
        return None;
    }
    Some((start, len))
}

/// 打开 PORT 主动模式数据监听口：优先控制口 +1..+8，兜底在 49152..=63999 主动挑。
pub fn open_data_listener(ctrl_port: u16) -> Result<std::net::TcpListener, String> {
    for delta in 1..=8u16 {
        let Some(cand) = ctrl_port.checked_add(delta) else { continue };
        if cand > MAX_PORT_COMMAND_PORT {
            continue;
        }
        if let Ok(l) = std::net::TcpListener::bind(("0.0.0.0", cand)) {
            return Ok(l);
        }
    }
    let lo: u16 = 49152;
    let hi: u16 = MAX_PORT_COMMAND_PORT;
    let span = (hi - lo + 1) as u64;
    let seed = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.subsec_nanos() as u64 + d.as_secs())
        .unwrap_or(0);
    let start = lo + (seed % span) as u16;
    for i in 0..(span as u32) {
        let p = lo + ((start as u32 - lo as u32 + i) % span as u32) as u16;
        if let Ok(l) = std::net::TcpListener::bind(("0.0.0.0", p)) {
            return Ok(l);
        }
    }
    Err(format!("找不到可用的数据监听端口（{lo}..{hi}）"))
}

// ---- FTP 控制通道（异步） ----

struct Ftp {
    reader: BufReader<TcpStream>,
    line_buf: Vec<u8>,
}

impl Ftp {
    fn new(stream: TcpStream) -> Self {
        Ftp {
            reader: BufReader::new(stream),
            line_buf: Vec::new(),
        }
    }

    async fn read_line_timeout(&mut self, timeout_ms: u64) -> Result<String, String> {
        self.line_buf.clear();
        let read = self.reader.read_until(b'\n', &mut self.line_buf);
        match tokio::time::timeout(Duration::from_millis(timeout_ms), read).await {
            Ok(Ok(0)) => Err("连接已关闭".into()),
            Ok(Ok(_)) => Ok(String::from_utf8_lossy(&self.line_buf)
                .trim_end_matches(['\r', '\n'])
                .to_string()),
            Ok(Err(e)) => Err(format!("读取失败：{e}")),
            Err(_) => Err(format!("读取应答超时（{timeout_ms}ms）")),
        }
    }

    async fn read_line(&mut self) -> String {
        self.read_line_timeout(READ_TIMEOUT_MS).await.unwrap_or_else(|_| "<EOF>".into())
    }

    async fn send(&mut self, line: &str) -> Result<(), String> {
        let stream = self.reader.get_mut();
        stream
            .write_all(format!("{line}\r\n").as_bytes())
            .await
            .map_err(|e| format!("发送失败：{e}"))?;
        stream.flush().await.map_err(|e| format!("发送失败：{e}"))
    }

    async fn command(&mut self, line: &str) -> Result<String, String> {
        self.send(line).await?;
        self.read_line_timeout(READ_TIMEOUT_MS).await
    }

    async fn close(&mut self) {
        let _ = self.send("QUIT").await;
    }
}

/// 连通性自检：220 → USER → PASS → QUIT（绝不发 PORT/STOR）。
pub async fn probe(ip: &str, model: Option<&str>) -> Result<String, String> {
    let ports: Vec<u16> = match model {
        Some(m) if !m.trim().is_empty() => vec![port_for(m)],
        _ => vec![PORT, SM100_PORT],
    };
    let mut last_err = String::new();
    for port in ports {
        let r = async {
            let stream = crate::net::tcp_connect(ip, port, CONNECT_TIMEOUT_MS).await?;
            let mut ftp = Ftp::new(stream);
            let greet = ftp.read_line().await;
            if !greet.starts_with("220") {
                return Err(format!("非 FTP 应答：{greet}"));
            }
            let u = ftp.command(&format!("USER {USER}")).await?;
            if !(u.starts_with("331") || u.starts_with("230")) {
                return Err(format!("用户名被拒：{u}"));
            }
            let p = ftp.command(&format!("PASS {PASSWORD}")).await?;
            if !p.starts_with("230") {
                return Err(format!("密码错误：{p}"));
            }
            let _ = ftp.command("QUIT").await;
            Ok::<String, String>(format!("{greet} | {u} | {p} | port={port}"))
        }
        .await;
        match r {
            Ok(msg) => return Ok(msg),
            Err(e) => last_err = e,
        }
    }
    Err(last_err)
}

#[derive(Debug, Clone)]
pub struct Progress {
    pub file: String,
    pub target: String,
    pub sent: u64,
    pub total: u64,
    pub stage: String,
}

#[derive(Debug, Clone, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FlashResult {
    pub ok: bool,
    pub written: i32,
    pub failed: i32,
    pub per_file: Vec<(String, String)>,
    pub error: String,
}

#[derive(Clone)]
struct Prepared {
    meta: FirmwareFile,
    disk: PathBuf,
    image: Option<Vec<u8>>,
    slot: Option<i32>,
    payload_offset: u64,
    payload_length: Option<u64>,
}

impl Prepared {
    fn length(&self) -> u64 {
        if let Some(img) = &self.image {
            img.len() as u64
        } else if let Some(l) = self.payload_length {
            l
        } else {
            std::fs::metadata(&self.disk).map(|m| m.len()).unwrap_or(0).saturating_sub(self.payload_offset)
        }
    }
}

/// 按官方顺序刷写一个固件包（`allow_hey` 必须显式为 true 才转换 .hey/.hex 主程序）。
pub async fn flash<F: FnMut(Progress)>(
    ip: &str,
    model: &str,
    pkg: &FirmwarePackage,
    skip_boot: bool,
    allow_hey: bool,
    mut on_progress: F,
) -> FlashResult {
    let port = port_for(model);
    let sm100_model = normalize_model(model) == "SM100";

    // 预过滤与准备
    let all: Vec<FirmwareFile> = pkg
        .ordered_files()
        .into_iter()
        .filter(|f| f.kind != FirmwareFileKind::Unknown)
        .filter(|f| !(skip_boot && f.kind == FirmwareFileKind::Boot))
        .collect();
    let has_hey = all.iter().any(|f| f.path.to_lowercase().ends_with(".hey"));
    let files: Vec<FirmwareFile> = if has_hey {
        all.into_iter().filter(|f| !f.path.to_lowercase().ends_with(".hex")).collect()
    } else {
        all
    };
    if files.is_empty() {
        return FlashResult {
            ok: false,
            error: "包内没有可下传的文件".into(),
            ..Default::default()
        };
    }
    let packed: Vec<&FirmwareFile> = files
        .iter()
        .filter(|f| {
            f.path.to_lowercase().ends_with(".hey")
                || (f.path.to_lowercase().ends_with(".hex")
                    && matches!(f.kind, FirmwareFileKind::Main | FirmwareFileKind::Boot))
        })
        .collect();
    if !packed.is_empty() && !allow_hey {
        return FlashResult {
            ok: false,
            written: 0,
            failed: packed.len() as i32,
            per_file: packed.iter().map(|f| (f.name.clone(), "需要显式启用内置转换".into())).collect(),
            error: format!(
                "包含 S-record 主程序（{} 个 .hey/.hex）：需在调用时显式启用内置转换（逐行校验 → 对应尺寸 Fast Format 镜像 → programN.hex）",
                packed.len()
            ),
        };
    }

    let mut prepared: Vec<Prepared> = Vec::new();
    let mut failed: i32 = 0;
    let mut per_file: Vec<(String, String)> = Vec::new();
    let mut fail_notes: Vec<String> = Vec::new();
    let mut fail = |failed: &mut i32, fail_notes: &mut Vec<String>, note: String| {
        *failed += 1;
        if fail_notes.len() < 3 {
            fail_notes.push(note);
        }
    };

    for f in &files {
        let sm100 = sm100_model || is_sm100_file(&f.name);
        let is_hey = f.path.to_lowercase().ends_with(".hey");
        let is_hex_image = f.path.to_lowercase().ends_with(".hex")
            && matches!(f.kind, FirmwareFileKind::Main | FirmwareFileKind::Boot);
        if sm100 && is_hex_image && f.kind == FirmwareFileKind::Boot {
            per_file.push((
                f.name.clone(),
                "跳过：SM100 引导程序(BOOT)镜像尺寸未 dump 验证，请用原厂工具刷写".into(),
            ));
            continue;
        }
        // zip 内条目（path 含 !/）暂不支持直接流式刷写
        let disk = PathBuf::from(&f.path);
        if !disk.is_file() {
            fail(&mut failed, &mut fail_notes, format!("{}: 本地文件不存在", f.name));
            per_file.push((f.name.clone(), format!("本地文件不存在：{}", f.path)));
            continue;
        }
        if !is_hey && !is_hex_image {
            if let Some((start, len)) = read_addr_header(&disk) {
                prepared.push(Prepared {
                    meta: f.clone(),
                    disk,
                    image: None,
                    slot: None,
                    payload_offset: ADDR_HEADER_SIZE as u64,
                    payload_length: Some(len as u64),
                });
                per_file.push((
                    f.name.clone(),
                    format!("带地址头：起始 0x{start:X}，发送 {len} B 数据（跳过 128 B 头）"),
                ));
            } else {
                prepared.push(Prepared {
                    meta: f.clone(),
                    disk,
                    image: None,
                    slot: None,
                    payload_offset: 0,
                    payload_length: None,
                });
            }
            continue;
        }
        let raw = match std::fs::read(&disk) {
            Ok(b) => b,
            Err(e) => {
                fail(&mut failed, &mut fail_notes, format!("{}: 读取固件失败：{e}", f.name));
                per_file.push((f.name.clone(), format!("读取固件失败：{e}")));
                continue;
            }
        };
        let decoded = if is_hey {
            decode_hey(&raw)
        } else {
            decode_text(&String::from_utf8_lossy(&raw))
        };
        if !decoded.ok {
            fail(
                &mut failed,
                &mut fail_notes,
                format!("{}: S-record 校验未通过：{}", f.name, decoded.reason),
            );
            per_file.push((
                f.name.clone(),
                format!("S-record 校验未通过：{}（禁止刷写）", decoded.reason),
            ));
            continue;
        }
        let img = if sm100 && f.kind == FirmwareFileKind::Main {
            if is_hey {
                hey_to_sm100_image(&raw)
            } else {
                hex_to_sm100_image(&raw)
            }
        } else if is_hey {
            to_fast_format_image(&raw, IMAGE_SIZE)
        } else {
            hex_to_fast_format_image(&raw, IMAGE_SIZE)
        };
        let Some(img) = img else {
            fail(&mut failed, &mut fail_notes, format!("{}: 无法生成 Fast Format 镜像（地址越界）", f.name));
            per_file.push((
                f.name.clone(),
                "无法生成 Fast Format 镜像（S-record 校验或地址越界，禁止刷写）".into(),
            ));
            continue;
        };
        let slot = program_slot(&decoded.header);
        let img_len = img.len();
        per_file.push((
            f.name.clone(),
            format!(
                "校验通过：{} 行 S-record / {} B 载荷 → {img_len} B Fast Format 镜像{}{}",
                decoded.record_count,
                decoded.payload_len,
                if sm100 && f.kind == FirmwareFileKind::Main { "（SM100 640K，基址 0x10000）" } else { "" },
                slot.map(|s| format!("，S0 槽号={s} → program{s}.hex")).unwrap_or_default()
            ),
        ));
        prepared.push(Prepared {
            meta: f.clone(),
            disk,
            image: Some(img),
            slot,
            payload_offset: 0,
            payload_length: None,
        });
    }
    if prepared.is_empty() {
        let only_skipped = per_file.iter().any(|(_, v)| v.starts_with("跳过"));
        return FlashResult {
            ok: false,
            written: 0,
            failed,
            per_file,
            error: if only_skipped {
                "本包仅有 SM100 引导程序(BOOT)，已跳过内置刷写；请用原厂工具刷 BOOT".into()
            } else {
                "没有可发送的文件（检查包内文件与校验结果）".into()
            },
        };
    }

    let mut written = 0i32;
    let mut pending: Vec<Prepared> = prepared;
    let mut reason_by_file: HashMap<String, String> = HashMap::new();
    let mut round = 0usize;

    while !pending.is_empty() && round < ROUND_LIMIT {
        round += 1;
        let items = std::mem::take(&mut pending);
        let mut retry: Vec<Prepared> = Vec::new();
        let mut seen_5xx = false;
        let mut succeeded: Vec<String> = Vec::new();

        let stream = match crate::net::tcp_connect(ip, port, CONNECT_TIMEOUT_MS).await {
            Ok(s) => s,
            Err(e) => {
                return FlashResult {
                    ok: false,
                    written,
                    failed: failed + retry.len() as i32 + (items.len() - succeeded.len()) as i32,
                    per_file,
                    error: e,
                };
            }
        };
        let local_ip = stream
            .local_addr()
            .map(|a| a.ip().to_string())
            .unwrap_or_else(|_| "127.0.0.1".into());
        let ctrl_port = stream.local_addr().map(|a| a.port()).unwrap_or(0);
        let std_listener = match open_data_listener(ctrl_port) {
            Ok(l) => l,
            Err(e) => {
                return FlashResult {
                    ok: false,
                    written,
                    failed: failed + items.len() as i32,
                    per_file,
                    error: e,
                };
            }
        };
        let data_port = std_listener.local_addr().map(|a| a.port()).unwrap_or(0);
        let _ = std_listener.set_nonblocking(true);
        let data_listener = match TcpListener::from_std(std_listener) {
            Ok(l) => l,
            Err(e) => {
                return FlashResult {
                    ok: false,
                    written,
                    failed: failed + items.len() as i32,
                    per_file,
                    error: format!("数据监听失败：{e}"),
                };
            }
        };

        let mut ftp = Ftp::new(stream);
        // 登录
        let login_result: Result<(), String> = async {
            let greet = ftp.read_line().await;
            if !greet.starts_with("220") {
                return Err(format!("非 FTP 应答：{greet}"));
            }
            let u = ftp.command(&format!("USER {USER}")).await?;
            if !(u.starts_with("331") || u.starts_with("230")) {
                return Err(format!("用户名被拒：{u}"));
            }
            let p = ftp.command(&format!("PASS {PASSWORD}")).await?;
            if !p.starts_with("230") {
                return Err(format!("密码错误：{p}"));
            }
            let t = ftp.command("TYPE I").await?;
            if !t.starts_with("200") {
                return Err(format!("TYPE I 被拒：{t}"));
            }
            Ok(())
        }
        .await;
        if let Err(e) = login_result {
            return FlashResult {
                ok: false,
                written,
                failed: failed + items.len() as i32,
                per_file,
                error: e,
            };
        }

        let mut fatal: Option<String> = None;
        for item in &items {
            if seen_5xx {
                retry.push(item.clone());
                continue;
            }
            let f = &item.meta;
            let sm100_file = sm100_model || is_sm100_file(&f.name);
            let mut targets: Vec<String> = Vec::new();
            if sm100_file && f.kind == FirmwareFileKind::Setting && !f.name.is_empty() {
                targets.push(f.name.clone());
            }
            for t in candidate_targets(model, f.kind, &f.name, item.slot) {
                if !targets.contains(&t) {
                    targets.push(t);
                }
            }
            let mut handled = false;
            let mut last_rejection = String::new();
            for target in &targets {
                // PORT → (400ms 消费应答) → 15ms → STOR
                if let Err(e) = ftp.send(&port_command(&local_ip, data_port as u16)).await {
                    fatal = Some(e);
                    break;
                }
                let port_reply = ftp.read_line_timeout(PORT_REPLY_TIMEOUT_MS).await.unwrap_or_default();
                if port_reply.starts_with('5') {
                    reason_by_file.insert(f.name.clone(), format!("PORT :{data_port} 被拒：{port_reply}"));
                    per_file.push((
                        f.name.clone(),
                        format!("[第{round}轮][PORT:{data_port}] PORT 被拒：{port_reply}"),
                    ));
                    handled = true;
                    break;
                }
                tokio::time::sleep(Duration::from_millis(PORT_TO_STOR_GAP_MS)).await;

                let stor_cmd = format!("STOR {target}");
                let stor_try = ftp.command(&stor_cmd).await;
                let mut resp = match stor_try {
                    Ok(r) => r,
                    Err(m) => {
                        reason_by_file.insert(
                            f.name.clone(),
                            format!("STOR {target} 无应答（{m}），秤可能仍在写 Flash/需要断电重启"),
                        );
                        per_file.push((
                            f.name.clone(),
                            format!("[第{round}轮][PORT:{data_port}] STOR {target} 无应答：{m}"),
                        ));
                        handled = true;
                        break;
                    }
                };
                let mut guard = 0;
                while guard < 3 && !resp.starts_with('1') && !resp.starts_with('5') {
                    resp = ftp.read_line().await;
                    guard += 1;
                }
                per_file.push((
                    f.name.clone(),
                    format!("[第{round}轮][PORT:{data_port}] STOR {target} -> {resp}"),
                ));
                if resp.starts_with('5') {
                    last_rejection = resp.clone();
                    seen_5xx = true;
                    reason_by_file.insert(f.name.clone(), format!("STOR {target} -> {resp}（会话失效）"));
                    break;
                }
                if !resp.starts_with('1') && !resp.starts_with('2') {
                    reason_by_file.insert(f.name.clone(), format!("STOR {target} 应答异常：{resp}"));
                    handled = true;
                    break;
                }
                // 等秤回连数据连接
                let accepted = tokio::time::timeout(
                    Duration::from_millis(WRITE_TIMEOUT_MS),
                    data_listener.accept(),
                )
                .await;
                let mut data_stream = match accepted {
                    Ok(Ok((s, _))) => s,
                    _ => {
                        per_file.push((
                            f.name.clone(),
                            format!("数据连接未建立：秤未回连本机 :{data_port}"),
                        ));
                        reason_by_file.insert(f.name.clone(), format!("秤未回连本机 :{data_port}"));
                        handled = true;
                        break;
                    }
                };
                // 读掉数据连接上的 banner（如 SM100boot V200）
                {
                    let mut b = [0u8; 64];
                    match tokio::time::timeout(Duration::from_millis(400), data_stream.read(&mut b)).await {
                        Ok(Ok(n)) if n > 0 => {
                            let text = String::from_utf8_lossy(&b[..n]).trim().to_string();
                            if !text.is_empty() {
                                per_file.push((f.name.clone(), format!("[第{round}轮] 数据连接 banner: {text}")));
                            }
                        }
                        _ => {}
                    }
                }
                let total = item.length();
                let mut sent: u64 = 0;
                let send_res: Result<(), String> = async {
                    if let Some(img) = &item.image {
                        for chunk in img.chunks(DATA_BLOCK_SIZE) {
                            data_stream
                                .write_all(chunk)
                                .await
                                .map_err(|e| format!("发送数据失败：{e}"))?;
                            data_stream.flush().await.map_err(|e| format!("发送数据失败：{e}"))?;
                            sent += chunk.len() as u64;
                            on_progress(Progress {
                                file: f.name.clone(),
                                target: target.clone(),
                                sent,
                                total,
                                stage: "sending".into(),
                            });
                        }
                    } else {
                        let mut file = tokio::fs::File::open(&item.disk)
                            .await
                            .map_err(|e| format!("打开固件失败：{e}"))?;
                        if item.payload_offset > 0 {
                            file.seek(SeekFrom::Start(item.payload_offset))
                                .await
                                .map_err(|e| format!("跳过地址头失败：{e}"))?;
                        }
                        let mut remaining = total;
                        let mut buf = [0u8; DATA_BLOCK_SIZE];
                        while remaining > 0 {
                            let want = remaining.min(DATA_BLOCK_SIZE as u64) as usize;
                            let n = file
                                .read(&mut buf[..want])
                                .await
                                .map_err(|e| format!("读取固件失败：{e}"))?;
                            if n == 0 {
                                break;
                            }
                            data_stream
                                .write_all(&buf[..n])
                                .await
                                .map_err(|e| format!("发送数据失败：{e}"))?;
                            data_stream.flush().await.map_err(|e| format!("发送数据失败：{e}"))?;
                            remaining -= n as u64;
                            sent += n as u64;
                            on_progress(Progress {
                                file: f.name.clone(),
                                target: target.clone(),
                                sent,
                                total,
                                stage: "sending".into(),
                            });
                        }
                    }
                    Ok(())
                }
                .await;
                if let Err(e) = send_res {
                    reason_by_file.insert(f.name.clone(), e.clone());
                    per_file.push((f.name.clone(), e));
                    handled = true;
                    break;
                }
                // 必须 shutdown(写) 而不是直接关闭
                let _ = data_stream.shutdown().await;
                let done = ftp.read_line_timeout(WRITE_TIMEOUT_MS).await.unwrap_or_else(|_| "<no-ack>".into());
                // 排空数据连接残留
                let _ = tokio::time::timeout(Duration::from_millis(500), async {
                    let mut tmp = [0u8; 1024];
                    loop {
                        match data_stream.read(&mut tmp).await {
                            Ok(0) | Err(_) => break,
                            Ok(_) => continue,
                        }
                    }
                })
                .await;
                drop(data_stream);
                per_file.push((f.name.clone(), format!("[第{round}轮] done -> {done}")));
                if done.starts_with('2') {
                    written += 1;
                    succeeded.push(f.name.clone());
                    reason_by_file.remove(&f.name);
                } else {
                    reason_by_file.insert(f.name.clone(), format!("未收到 226（实际：{done}）"));
                }
                on_progress(Progress {
                    file: f.name.clone(),
                    target: target.clone(),
                    sent,
                    total,
                    stage: "done".into(),
                });
                handled = true;
                break;
            }
            if let Some(e) = fatal.take() {
                return FlashResult {
                    ok: false,
                    written,
                    failed: failed + items.len() as i32,
                    per_file,
                    error: e,
                };
            }
            if !handled {
                if seen_5xx {
                    retry.push(item.clone());
                } else {
                    reason_by_file.insert(
                        f.name.clone(),
                        format!("所有候选目标名均被拒绝（最后应答：{last_rejection}）"),
                    );
                    per_file.push((
                        f.name.clone(),
                        format!(
                            "所有候选目标名均被拒绝（最后应答：{last_rejection}）。请确认秤已停在 `001 SCALE READY UPDATE` 升级模式"
                        ),
                    ));
                }
            }
        }
        if !seen_5xx {
            ftp.close().await;
        }
        // 未在 retry 里、但因 5xx 中断/未处理而未成功的文件也进下一轮
        if seen_5xx {
            for item in &items {
                if !succeeded.contains(&item.meta.name)
                    && !retry.iter().any(|r| r.meta.name == item.meta.name)
                {
                    retry.push(item.clone());
                }
            }
        }
        pending = retry;
    }

    for item in &pending {
        failed += 1;
        let reason = reason_by_file
            .get(&item.meta.name)
            .cloned()
            .unwrap_or_else(|| "未完成".into());
        if fail_notes.len() < 3 {
            fail_notes.push(format!("{}: {reason}", item.meta.name));
        }
    }

    let ok = failed == 0 && written > 0;
    eprintln!(
        "[digi flash] {ip} model={model} written={written} failed={failed} allowHey={allow_hey}"
    );
    if !per_file.is_empty() {
        let detail: Vec<String> = per_file.iter().map(|(k, v)| format!("{k}: {v}")).collect();
        eprintln!("[digi flash] {ip} 明细: {}", detail.join(" | "));
    }
    let error = if ok {
        String::new()
    } else {
        let notes = fail_notes.join("；");
        if !notes.is_empty() {
            notes
        } else {
            let tail: Vec<String> = per_file
                .iter()
                .rev()
                .take(2)
                .rev()
                .map(|(k, v)| format!("{k}: {v}"))
                .collect();
            if tail.is_empty() {
                format!("failed={failed}")
            } else {
                tail.join("；")
            }
        }
    };
    FlashResult {
        ok,
        written,
        failed,
        per_file,
        error,
    }
}

/// 把 [DriverError] 包成统一字符串（方便 service 层调用）。
pub fn to_err(e: DriverError) -> String {
    e.to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mot_srecord() -> (String, Vec<u8>) {
        // 构造一条合法 S0 + 两条 S1（地址 0x0000 起）+ S9 结束
        fn line(ty: char, addr: u16, data: &[u8]) -> String {
            let mut body = Vec::new();
            let addr_len = if ty == '1' { 2 } else { 0 };
            body.push((addr_len + data.len() + 1) as u8);
            if addr_len == 2 {
                body.extend_from_slice(&addr.to_be_bytes());
            }
            body.extend_from_slice(data);
            let sum: u32 = body.iter().map(|b| *b as u32).sum();
            body.push(((0xFFu32 - (sum & 0xFF)) & 0xFF) as u8);
            format!("S{ty}{}", body.iter().map(|b| format!("{b:02X}")).collect::<String>())
        }
        let mut text = String::new();
        // S0: 长度 = name.len()+3（1 长度 + name + 1 校验）
        let name = b"SM101_5_Mv308.out";
        let mut s0 = Vec::new();
        s0.push((name.len() + 2) as u8);
        s0.extend_from_slice(name);
        let sum: u32 = s0.iter().map(|b| *b as u32).sum();
        s0.push(((0xFFu32 - (sum & 0xFF)) & 0xFF) as u8);
        text.push_str(&format!(
            "S0{}\r\n",
            s0.iter().map(|b| format!("{b:02X}")).collect::<String>()
        ));
        text.push_str(&line('1', 0x0000, &[0x11, 0x22, 0x33, 0x44]));
        text.push_str("\r\n");
        text.push_str(&line('1', 0x0004, &[0x55, 0x66, 0x77, 0x88]));
        text.push_str("\r\n");
        // S9：长度 03 + 地址 0000 + 校验
        let mut s9 = vec![0x03u8, 0x00, 0x00];
        let sum9: u32 = s9.iter().map(|b| *b as u32).sum();
        s9.push(((0xFFu32 - (sum9 & 0xFF)) & 0xFF) as u8);
        text.push_str(&format!(
            "S9{}\r\n",
            s9.iter().map(|b| format!("{b:02X}")).collect::<String>()
        ));
        let _ = mot_srecord_unused;
        (text, s9)
    }
    fn mot_srecord_unused() {}

    fn hey_obfuscate(text: &[u8]) -> Vec<u8> {
        let mut out: Vec<u8> = text.iter().map(|b| *b ^ XOR_KEY).collect();
        out.reverse();
        out
    }

    #[test]
    fn srecord_validate_and_image() {
        let (text, _) = mot_srecord();
        let d = decode_text(&text);
        assert!(d.ok, "{}", d.reason);
        assert_eq!("SM101_5_Mv308.out", d.header);
        assert_eq!(8, d.payload_len);
        assert_eq!(0, d.start_addr);
        assert_eq!(7, d.end_addr);
        assert_eq!(Some(5), program_slot(&d.header));
        let img = srecord_to_image(&d.srecord, 1024, 0).unwrap();
        assert_eq!(&[0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77, 0x88], &img[..8]);
        assert_eq!(0xFF, img[8]);

        // .hey 混淆可逆
        let hey = hey_obfuscate(text.as_bytes());
        assert!(is_likely_hey(&hey));
        let d2 = decode_hey(&hey);
        assert!(d2.ok, "{}", d2.reason);
        assert_eq!(8, d2.payload_len);
        let img2 = to_fast_format_image(&hey, 1024).unwrap();
        assert_eq!(&img[..8], &img2[..8]);
        assert_eq!(Some(5), slot_of(&hey));
    }

    #[test]
    fn sm100_image_uses_base_bias() {
        let (text, _) = mot_srecord();
        // 把两条 S1 的地址改成 0x10000/0x10004
        let mut text2 = text.clone();
        text2 = text2.replace("S1120000", "S1130001"); // 占位防误用
        let _ = text2;
        // 重新构造地址 0x10000 起
        fn s1(addr: u32, data: &[u8]) -> String {
            let mut body = vec![(2 + data.len() + 1) as u8];
            body.extend_from_slice(&addr.to_be_bytes()[1..4]);
            body.extend_from_slice(data);
            let sum: u32 = body.iter().map(|b| *b as u32).sum();
            body.push(((0xFF - (sum & 0xFF)) & 0xFF) as u8);
            format!("S2{}", body.iter().map(|b| format!("{b:02X}")).collect::<String>())
        }
        let s2 = s1(0x10000, &[0xAA, 0xBB]) + "\r\n";
        let s9 = "S9030000FC\r\n";
        let hex = format!("{s2}{s9}");
        let img = hex_to_sm100_image(hex.as_bytes()).unwrap();
        assert_eq!(SM100_IMAGE_SIZE, img.len());
        assert_eq!(&[0xAA, 0xBB], &img[..2]);
        // 1024K 镜像会因为 0x10000 起点也能展开成功；关键看调用方按机型挑 640K
        assert!(srecord_to_image(&hex, IMAGE_SIZE, 0).is_some());
        // 地址低于基址基址的 640K 展开应失败
        let (text3, _) = mot_srecord();
        assert!(hex_to_sm100_image(text3.as_bytes()).is_none(), "0x0000 越界低于基址");
    }

    #[test]
    fn kind_inference_and_versions() {
        assert_eq!(FirmwareFileKind::Main, FirmwareFileKind::infer("SM101_5_Mv308.hey"));
        assert_eq!(FirmwareFileKind::Boot, FirmwareFileKind::infer("SM100_1_Bv200.hex"));
        assert_eq!(FirmwareFileKind::Boot, FirmwareFileKind::infer("SM110_boot.hex"));
        assert_eq!(FirmwareFileKind::Font, FirmwareFileKind::infer("sm101font.bin"));
        assert_eq!(FirmwareFileKind::Setting, FirmwareFileKind::infer("SM100const_CN_v216.txb"));
        assert_eq!(FirmwareFileKind::Bmap, FirmwareFileKind::infer("sm101bmap.bap"));
        assert_eq!(FirmwareFileKind::Unknown, FirmwareFileKind::infer("readme.txt"));
        assert_eq!("1.14", normalize_version("v114"));
        assert_eq!("2.16", normalize_version("Mv216"));
        assert_eq!("SM101", normalize_model("SM-101+"));
        assert_eq!("SM100", normalize_model("SM-100"));
        assert_eq!("STE16", family_of("STE16_STD_Mv271(SM100_SM110_SM80CS).hey"));
        assert_eq!("STE48", family_of("STE48_STD_FLASHv300(SM101+).bin"));
        assert_eq!("SM100+", family_of("SM100+package_STD_v202_ftp"));
    }

    #[test]
    fn candidate_targets_cover_sm101_and_sm100() {
        let t = candidate_targets("SM101", FirmwareFileKind::Main, "SM101_5_Mv308.hey", Some(5));
        assert_eq!("<sm101>main/program5.hex", t[0]);
        assert!(t.contains(&"<sm101>main/program6.hex".to_string()));
        let b = candidate_targets("SM100", FirmwareFileKind::Boot, "SM100_1_Bv200.hex", Some(1));
        assert_eq!("<sm100>boot/program1.hex", b[0]);
        let f = candidate_targets("SM100", FirmwareFileKind::Font, "SM100FONT_GB_V201.bin", None);
        assert!(f.contains(&"sm100font_0B0000.bin".to_string()));
        assert!(f.contains(&"sm100font.bin".to_string()));
        let s = candidate_targets("SM101", FirmwareFileKind::Setting, "SM100const_CN_v216.txb", None);
        assert_eq!("sm101const.txb", s[0]);
        assert!(s.contains(&"sm101const_CN.txb".to_string()));
        let bm = target_path("SM101", FirmwareFileKind::Bmap).unwrap();
        assert_eq!("sm101bmap.bap", bm);
        assert_eq!("PORT 10,10,10,33,203,91", port_command("10.10.10.33", 52059));
        assert_eq!("PORT 10,10,10,33,203,59", port_command("10.10.10.33", 52027));
        assert_eq!(Some(52125), parse_passive_port("227 Entering Passive Mode (10,10,10,33,203,157)."));
    }

    #[test]
    fn addr_header_detection() {
        let mut data = vec![0u8; 128 + 100];
        data[..ADDR_HEADER_MAGIC.len()].copy_from_slice(ADDR_HEADER_MAGIC);
        data[0x20..0x24].copy_from_slice(&0x001F0000u32.to_le_bytes());
        data[0x24..0x28].copy_from_slice(&0x001FFFFFu32.to_le_bytes());
        data[0x28..0x2C].copy_from_slice(&100u32.to_le_bytes());
        let f = std::env::temp_dir().join("scaleplex-addr-header-test.bin");
        std::fs::write(&f, &data).unwrap();
        let r = read_addr_header(&f);
        let _ = std::fs::remove_file(&f);
        assert_eq!(Some((0x001F0000, 100)), r);
    }

    #[test]
    fn container_header_parse() {
        // C 变体（老 SM100）：128B 头，len == size - 128
        let mut f = vec![0u8; 128 + 65536];
        let magic = b"STARTADDRESSENDADDRESSFILELENGTH";
        f[..magic.len()].copy_from_slice(magic);
        f[0x20..0x24].copy_from_slice(&0x001F0000u32.to_le_bytes());
        f[0x24..0x28].copy_from_slice(&0x001FFFFFu32.to_le_bytes());
        f[0x28..0x2C].copy_from_slice(&65536u32.to_le_bytes());
        let p = std::env::temp_dir().join("scaleplex-container-c-test.txb");
        std::fs::write(&p, &f).unwrap();
        let ff = parse_container_file(&p).unwrap();
        let _ = std::fs::remove_file(&p);
        assert_eq!(FirmwareFileKind::Setting, ff.kind);
        assert_eq!(0x001F0000, ff.start_addr);
        assert_eq!(0x001FFFFF, ff.end_addr);
        assert_eq!(65536, ff.payload_len);
        assert!(ff.valid, "{}", ff.note);
    }

    #[test]
    fn package_scan_and_model_match() {
        let dir = std::env::temp_dir().join(format!("scaleplex-fw-scan-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let (text, _) = mot_srecord();
        let hey = hey_obfuscate(text.as_bytes());
        std::fs::write(dir.join("SM101_5_Mv308.hey"), &hey).unwrap();
        // 字库/设置/位图（无地址头，裸文件）
        std::fs::write(dir.join("sm101font.bin"), vec![1u8; 64]).unwrap();
        std::fs::write(dir.join("sm101const.txb"), vec![2u8; 64]).unwrap();
        std::fs::write(dir.join("sm101bmap.bap"), vec![3u8; 64]).unwrap();
        let pkgs = scan_packages(&dir, 3);
        let _ = std::fs::remove_dir_all(&dir);
        assert_eq!(1, pkgs.len());
        let p = &pkgs[0];
        assert!(p.complete, "四件套齐全应完整：{:?}", p.warnings);
        assert_eq!("SM101", p.model);
        assert_eq!("3.08", p.version);
        assert!(p.matches_model("SM101"), "SM101 应匹配");
        assert!(p.ordered_files().first().unwrap().kind == FirmwareFileKind::Main);
    }

    #[tokio::test]
    async fn mock_sm100_ftp_flash_setting_uses_local_name() {
        // mock 升级模式 FTP（SM100 → 1021）：但 port_for 固定 1021，测试里直接起在 1021 可能被占用；
        // 这里通过本地 1021 监听（失败则跳过）验证「PORT → STOR 本地文件名 → 数据 → 226」。
        let listener = match tokio::net::TcpListener::bind(("127.0.0.1", SM100_PORT)).await {
            Ok(l) => l,
            Err(_) => return,
        };
        let commands: std::sync::Arc<std::sync::Mutex<Vec<String>>> =
            std::sync::Arc::new(std::sync::Mutex::new(Vec::new()));
        let cmds = commands.clone();
        let server = tokio::spawn(async move {
            let Ok((stream, _)) = listener.accept().await else { return };
            let (r, mut w) = stream.into_split();
            let mut reader = BufReader::new(r);
            let mut data_port = 0u16;
            let _ = w.write_all(b"220 Service ready for new user.\r\n").await;
            let mut line = String::new();
            loop {
                line.clear();
                let n = reader.read_line(&mut line).await.unwrap_or(0);
                if n == 0 {
                    break;
                }
                let cmd = line.trim_end_matches(['\r', '\n']).to_string();
                cmds.lock().unwrap().push(cmd.clone());
                if cmd.starts_with("USER") {
                    let _ = w.write_all(b"331 Password required.\r\n").await;
                } else if cmd.starts_with("PASS") {
                    let _ = w.write_all(b"230 Logged in.\r\n").await;
                } else if cmd.starts_with("TYPE") {
                    let _ = w.write_all(b"200 Type set to I.\r\n").await;
                } else if cmd.starts_with("PORT") {
                    // PORT h1,h2,h3,h4,p1,p2
                    let nums: Vec<u16> = cmd
                        .strip_prefix("PORT ")
                        .unwrap_or("")
                        .split(',')
                        .filter_map(|s| s.trim().parse().ok())
                        .collect();
                    if nums.len() == 6 {
                        data_port = nums[4] * 256 + nums[5];
                    }
                    // SM100 不回 200（原厂行为）
                } else if cmd.starts_with("STOR") {
                    let _ = w.write_all(b"150 open data connection.\r\n").await;
                    // 作为服务端主动连接 PC 的 data_port（模拟秤从 1020 回连）
                    let mut data = tokio::net::TcpStream::connect(("127.0.0.1", data_port)).await.unwrap();
                    let _ = data.write_all(b"SM100boot   V200\r").await;
                    let mut buf = [0u8; 2048];
                    loop {
                        match data.read(&mut buf).await {
                            Ok(0) => break,
                            Ok(_) => continue,
                            Err(_) => break,
                        }
                    }
                    let _ = w.write_all(b"226 Transfer complete.\r\n").await;
                } else if cmd.starts_with("QUIT") {
                    let _ = w.write_all(b"221 Bye.\r\n").await;
                    break;
                } else {
                    let _ = w.write_all(b"502 Command not implemented.\r\n").await;
                }
            }
        });
        // 构造一个只含设置文件的包（本地文件名 SM100const_CN_v216.txb），无地址头 → 原样发 64 字节
        let dir = std::env::temp_dir().join(format!("scaleplex-fw-flash-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let setting_path = dir.join("SM100const_CN_v216.txb");
        std::fs::write(&setting_path, vec![0xAB; 64]).unwrap();
        let pkg = FirmwarePackage {
            name: "pkg".into(),
            location: dir.to_string_lossy().to_string(),
            model: "SM100".into(),
            version: "2.16".into(),
            files: vec![FirmwareFile {
                path: setting_path.to_string_lossy().to_string(),
                name: "SM100const_CN_v216.txb".into(),
                kind: FirmwareFileKind::Setting,
                model: "SM100".into(),
                version: "2.16".into(),
                size: 64,
                start_addr: -1,
                end_addr: -1,
                payload_len: -1,
                tag: "TXB".into(),
                valid: true,
                note: String::new(),
            }],
            complete: false,
            warnings: vec![],
        };
        let mut progress = 0;
        let r = flash("127.0.0.1", "SM100", &pkg, false, true, |_| progress += 1).await;
        let _ = std::fs::remove_dir_all(&dir);
        server.abort();
        assert!(r.ok, "mock 刷写应成功：{}", r.error);
        assert_eq!(1, r.written);
        let all = commands.lock().unwrap().clone();
        assert!(
            all.iter().any(|c| c == "STOR SM100const_CN_v216.txb"),
            "SM100 设置文件应按本地文件名下发：{all:?}"
        );
        assert!(progress >= 1);
    }
}
