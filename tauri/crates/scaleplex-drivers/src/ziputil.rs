//! 极简 ZIP 读取（EOCD / 中央目录 / 本地文件头 + stored/deflate），供厂原厂 zip 整包解析使用。

use std::io::Read;

fn u16_le(b: &[u8], off: usize) -> u16 {
    u16::from_le_bytes([b[off], b[off + 1]])
}

fn u32_le(b: &[u8], off: usize) -> u32 {
    u32::from_le_bytes([b[off], b[off + 1], b[off + 2], b[off + 3]])
}

pub fn is_zip(bytes: &[u8]) -> bool {
    bytes.len() > 4 && bytes[0] == 0x50 && bytes[1] == 0x4B && (bytes[2] == 0x03 || bytes[2] == 0x05)
}

struct CentralEntry {
    name: String,
    method: u32,
    comp_size: u32,
    local_offset: u32,
}

fn central_entries(bytes: &[u8]) -> Vec<CentralEntry> {
    let mut out = Vec::new();
    // 找 EOCD
    if bytes.len() < 22 {
        return out;
    }
    let min_pos = bytes.len().saturating_sub(65_557);
    let mut eocd = None;
    let mut i = bytes.len() - 22;
    loop {
        if bytes[i] == 0x50 && bytes[i + 1] == 0x4B && bytes[i + 2] == 0x05 && bytes[i + 3] == 0x06 {
            eocd = Some(i);
            break;
        }
        if i == min_pos || i == 0 {
            break;
        }
        i -= 1;
    }
    let Some(eocd) = eocd else { return out };
    let total = u16_le(bytes, eocd + 10) as usize;
    let cd_offset = u32_le(bytes, eocd + 16) as usize;
    let mut off = cd_offset;
    for _ in 0..total {
        if off + 46 > bytes.len() {
            break;
        }
        if u32_le(bytes, off) != 0x02014b50 {
            break;
        }
        let method = u16_le(bytes, off + 10) as u32;
        let comp_size = u32_le(bytes, off + 20);
        let name_len = u16_le(bytes, off + 28) as usize;
        let extra_len = u16_le(bytes, off + 30) as usize;
        let comment_len = u16_le(bytes, off + 32) as usize;
        let local_offset = u32_le(bytes, off + 42);
        let name_end = off + 46 + name_len;
        if name_end > bytes.len() {
            break;
        }
        let name = String::from_utf8_lossy(&bytes[off + 46..name_end]).into_owned();
        out.push(CentralEntry { name, method, comp_size, local_offset });
        off = name_end + extra_len + comment_len;
    }
    out
}

/// zip 内所有条目名（目录以 `/` 结尾的也返回原始名，调用方按需过滤）。
pub fn zip_names(bytes: &[u8]) -> Vec<String> {
    central_entries(bytes)
        .into_iter()
        .filter(|e| !e.name.ends_with('/'))
        .map(|e| e.name)
        .collect()
}

/// 读取 zip 内指定条目（先精确匹配，再忽略大小写匹配）。
pub fn read_zip_entry(bytes: &[u8], entry: &str) -> Result<Vec<u8>, String> {
    let entries = central_entries(bytes);
    let found = entries
        .iter()
        .find(|e| e.name == entry)
        .or_else(|| entries.iter().find(|e| e.name.eq_ignore_ascii_case(entry)))
        .ok_or_else(|| format!("zip 内找不到 {entry}"))?;
    let lo = found.local_offset as usize;
    if lo + 30 > bytes.len() || u32_le(bytes, lo) != 0x04034b50 {
        return Err(format!("zip 本地文件头损坏: {entry}"));
    }
    let name_len = u16_le(bytes, lo + 26) as usize;
    let extra_len = u16_le(bytes, lo + 28) as usize;
    let data_start = lo + 30 + name_len + extra_len;
    let data_end = (data_start + found.comp_size as usize).min(bytes.len());
    if data_start > bytes.len() {
        return Err(format!("zip 数据越界: {entry}"));
    }
    let raw = &bytes[data_start..data_end];
    match found.method {
        0 => Ok(raw.to_vec()),
        8 => {
            let mut dec = flate2::read::DeflateDecoder::new(raw);
            let mut out = Vec::new();
            dec.read_to_end(&mut out)
                .map_err(|e| format!("zip 解压失败 {entry}: {e}"))?;
            Ok(out)
        }
        other => Err(format!("不支持的 zip 压缩方式 {other}: {entry}")),
    }
}

#[cfg(test)]
pub mod testutil {
    /// 构造 stored（不压缩）的最小 zip，供测试用（无需外部 crate）。
    pub fn build_stored_zip(entries: &[(&str, &[u8])]) -> Vec<u8> {
        let mut out = Vec::new();
        let mut central = Vec::new();
        for (name, data) in entries {
            let offset = out.len() as u32;
            // local header
            out.extend_from_slice(&0x04034b50u32.to_le_bytes());
            out.extend_from_slice(&20u16.to_le_bytes()); // version
            out.extend_from_slice(&0u16.to_le_bytes()); // flags
            out.extend_from_slice(&0u16.to_le_bytes()); // method store
            out.extend_from_slice(&0u16.to_le_bytes()); // time
            out.extend_from_slice(&0u16.to_le_bytes()); // date
            out.extend_from_slice(&0u32.to_le_bytes()); // crc (ignored)
            out.extend_from_slice(&(data.len() as u32).to_le_bytes());
            out.extend_from_slice(&(data.len() as u32).to_le_bytes());
            out.extend_from_slice(&(name.len() as u16).to_le_bytes());
            out.extend_from_slice(&0u16.to_le_bytes());
            out.extend_from_slice(name.as_bytes());
            out.extend_from_slice(data);
            // central entry
            let mut c = Vec::new();
            c.extend_from_slice(&0x02014b50u32.to_le_bytes());
            c.extend_from_slice(&20u16.to_le_bytes());
            c.extend_from_slice(&20u16.to_le_bytes());
            c.extend_from_slice(&0u16.to_le_bytes());
            c.extend_from_slice(&0u16.to_le_bytes());
            c.extend_from_slice(&0u16.to_le_bytes());
            c.extend_from_slice(&0u16.to_le_bytes());
            c.extend_from_slice(&0u32.to_le_bytes());
            c.extend_from_slice(&(data.len() as u32).to_le_bytes());
            c.extend_from_slice(&(data.len() as u32).to_le_bytes());
            c.extend_from_slice(&(name.len() as u16).to_le_bytes());
            c.extend_from_slice(&0u16.to_le_bytes()); // extra
            c.extend_from_slice(&0u16.to_le_bytes()); // comment
            c.extend_from_slice(&0u16.to_le_bytes()); // disk
            c.extend_from_slice(&0u16.to_le_bytes()); // int attr
            c.extend_from_slice(&0u32.to_le_bytes()); // ext attr
            c.extend_from_slice(&offset.to_le_bytes());
            c.extend_from_slice(name.as_bytes());
            central.extend_from_slice(&c);
        }
        let cd_offset = out.len() as u32;
        let cd_size = central.len() as u32;
        out.extend_from_slice(&central);
        // EOCD
        out.extend_from_slice(&0x06054b50u32.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&(entries.len() as u16).to_le_bytes());
        out.extend_from_slice(&(entries.len() as u16).to_le_bytes());
        out.extend_from_slice(&cd_size.to_le_bytes());
        out.extend_from_slice(&cd_offset.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_stored_entries() {
        let zip = testutil::build_stored_zip(&[
            ("Firmware/CaesarApp.mot", b"$Firmware for X\r\n"),
            (".Config/ImageVersion", b"bPlus_CN_SEG_190218"),
        ]);
        assert!(is_zip(&zip));
        assert_eq!(
            vec!["Firmware/CaesarApp.mot".to_string(), ".Config/ImageVersion".to_string()],
            zip_names(&zip)
        );
        assert_eq!(
            b"$Firmware for X\r\n".to_vec(),
            read_zip_entry(&zip, "Firmware/CaesarApp.mot").unwrap()
        );
        assert!(read_zip_entry(&zip, "nope").is_err());
    }
}
