//! 寺冈 SM-100 PLU 文件（25H）解析 —— 依据《PLU_FILE.TXT》二进制布局。
//!
//! 输入为 TWS `RDF 25` 下载的 `IP.25.DAT`（每行一条记录的 16 进制文本）。
//! 移植自 Kotlin `DigiPluFileParser`。

use scaleplex_core::{PluItem, PluTextLine};

use super::receipt::{bcd, hex_to_bytes};

/// 解析 16 进制文本行列表。
pub fn parse_lines(lines: &[String]) -> Vec<PluItem> {
    lines
        .iter()
        .map(|s| s.trim())
        .filter(|s| s.len() >= 20)
        .filter_map(parse_line)
        .collect()
}

/// 解析并返回 (TWS 记录号, PLU)。记录号 = 过滤后非空行的 1-based 行号。
pub fn parse_lines_indexed(lines: &[String]) -> Vec<(usize, PluItem)> {
    lines
        .iter()
        .map(|s| s.trim())
        .filter(|s| s.len() >= 20)
        .enumerate()
        .filter_map(|(index, line)| parse_line(line).map(|p| (index + 1, p)))
        .collect()
}

fn big_endian(bytes: &[u8], offset: usize, len: usize) -> i64 {
    let mut v: i64 = 0;
    for i in 0..len {
        v = (v << 8) | (bytes[offset + i] as i64);
    }
    v
}

fn bcd_days(bytes: &[u8], offset: usize) -> i32 {
    match bcd(&bytes[offset..offset + 2]) {
        Some(v) => v.min(999) as i32,
        None => 0,
    }
}

/// 提取 GBK 可打印文本段（ASCII 可打印、CJK 统一表意文字、CJK 标点），长度 ≥ 2 字符。
fn printable_runs(text: &str) -> Vec<String> {
    let is_printable = |c: char| -> bool {
        (' '..='~').contains(&c)
            || ('\u{4E00}'..='\u{9FFF}').contains(&c)
            || ('\u{3000}'..='\u{303F}').contains(&c)
    };
    let mut runs = Vec::new();
    let mut cur = String::new();
    for ch in text.chars() {
        if is_printable(ch) {
            cur.push(ch);
        } else {
            if cur.chars().count() >= 2 {
                let t = cur.trim().to_string();
                if t.chars().count() >= 2 {
                    runs.push(t);
                }
            }
            cur.clear();
        }
    }
    if cur.chars().count() >= 2 {
        let t = cur.trim().to_string();
        if t.chars().count() >= 2 {
            runs.push(t);
        }
    }
    runs
}

/// 解析单条 25H 记录（16 进制文本行）。
pub fn parse_line(line: &str) -> Option<PluItem> {
    let bytes = hex_to_bytes(line)?;
    if bytes.len() < 35 {
        return None;
    }
    let mut pos = 0usize;
    let plu_no = bcd(&bytes[0..4]).unwrap_or(0) as i32;
    pos += 4;
    let record_size = big_endian(&bytes, pos, 2) as usize;
    pos += 2;
    let body_end = bytes.len().min(pos + record_size);
    let body = &bytes[pos..body_end];
    if body.len() < 33 {
        return None;
    }
    let mut p = 0usize;
    let status1 = big_endian(body, p, 2);
    p += 2;
    let _status2 = big_endian(body, p, 3);
    p += 3;
    let price = bcd(&body[p..p + 4]).unwrap_or(0);
    p += 4;
    let label1 = body[p] as i32;
    p += 1;
    let label2 = body[p] as i32;
    p += 1;
    let bar_format = body[p] as i32;
    p += 1;
    let f1f2 = format!("{:02X}", body[p]);
    p += 1;
    let item_code: String = body[p..p + 5].iter().map(|b| format!("{b:02X}")).collect();
    p += 5;
    let ean_last = body[p] as i32;
    p += 1;
    let barcode_type = (ean_last >> 4) & 0x0F;
    let bar_right = ean_last & 0x0F;
    let main_group = bcd(&body[p..p + 2]).unwrap_or(0) as i32;
    p += 2;
    let sell_by = bcd_days(body, p);
    p += 2;
    let use_by = bcd_days(body, p);
    p += 2;
    let packed = bcd_days(body, p);
    p += 2;
    p += 30; // Discount 块
    if p > body.len() {
        return None;
    }
    let text_area = encoding_rs::GBK.decode(&body[p..]).0.into_owned();
    let runs = printable_runs(&text_area);
    let name = runs.first().cloned().unwrap_or_default();
    let commodity = if !name.is_empty() {
        vec![PluTextLine { font_no: 0, text: name.clone() }]
    } else {
        Vec::new()
    };
    let ingredients = runs
        .get(1)
        .map(|t| vec![PluTextLine { font_no: 0, text: t.clone() }])
        .unwrap_or_default();
    let special = runs
        .get(2)
        .map(|t| vec![PluTextLine { font_no: 0, text: t.clone() }])
        .unwrap_or_default();
    Some(PluItem {
        plu_no,
        name,
        weight_flag: if status1 & 0x01 == 0x01 { 1 } else { 0 },
        main_group,
        unit_price: price,
        barcode_type: if barcode_type == 9 { 9 } else { 0 },
        barcode_format: bar_format,
        flag_data: f1f2,
        bar_right_data_type: bar_right,
        ean_code: item_code.trim_start_matches('0').to_string(),
        used_by_date: use_by,
        sell_by_date: sell_by,
        packed_date: packed,
        label1_format: label1,
        label2_format: label2,
        commodity_lines: commodity,
        ingredient_lines: ingredients,
        special_msg_lines: special,
        ..Default::default()
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn build_line() -> String {
        // PLU 12 = 00000012；RecordSize = body 长度（放 35 字节 body 后补零）
        let mut body = vec![0u8; 33 + 30]; // 33 头 + 30 discount
        // status1 = 计件 bit0
        body[0] = 0;
        body[1] = 1;
        // price 19.90 → BCD 1990 = 00 00 19 90（4B）
        body[5..9].copy_from_slice(&[0x00, 0x00, 0x19, 0x90]);
        body[9] = 1; // label1
        body[10] = 2; // label2
        body[11] = 3; // bar format
        body[12] = 0x00; // F1F2
        body[13..18].copy_from_slice(&[0x00, 0x06, 0x90, 0x12, 0x34]); // item code 0006901234
        body[18] = 0x91; // EAN(9) + right(1)
        body[19..21].copy_from_slice(&[0x00, 0x03]); // main group 3
        body[21..23].copy_from_slice(&[0x00, 0x05]); // sell by 5
        body[23..25].copy_from_slice(&[0x00, 0x07]); // used by 7
        body[25..27].copy_from_slice(&[0x00, 0x02]); // packed 2
        // 文本区：字体字节 15 + "苹果"（GBK，0x0C 是分隔）
        let mut tail = vec![15u8];
        tail.extend_from_slice(&encoding_rs::GBK.encode("苹果").0);
        tail.push(0x0C);
        tail.push(15);
        tail.extend_from_slice(&encoding_rs::GBK.encode("配料").0);
        let mut body_full = body;
        body_full.extend_from_slice(&tail);
        let rec_size = body_full.len() as u16;
        let mut all = Vec::new();
        all.extend_from_slice(&[0x00, 0x00, 0x00, 0x12]); // plu 12 BCD
        all.extend_from_slice(&rec_size.to_be_bytes());
        all.extend_from_slice(&body_full);
        all.iter().map(|b| format!("{b:02x}")).collect()
    }

    #[test]
    fn parse_hex_record() {
        let line = build_line();
        let p = parse_line(&line).expect("应能解析");
        assert_eq!(12, p.plu_no);
        assert_eq!(1, p.weight_flag);
        assert_eq!(1990, p.unit_price);
        assert_eq!(3, p.main_group);
        assert_eq!(5, p.sell_by_date);
        assert_eq!(7, p.used_by_date);
        assert_eq!(2, p.packed_date);
        assert_eq!(1, p.label1_format);
        assert_eq!(2, p.label2_format);
        assert_eq!(3, p.barcode_format);
        assert_eq!(9, p.barcode_type);
        assert_eq!(1, p.bar_right_data_type);
        assert_eq!("6901234", p.ean_code); // trimStart('0')
        assert_eq!("苹果", p.name);
        assert_eq!("配料", p.ingredient_lines[0].text);
    }

    #[test]
    fn indexed_lines() {
        let line = build_line();
        let lines = vec!["".to_string(), line.clone(), "zz".into(), line];
        let indexed = parse_lines_indexed(&lines);
        assert_eq!(2, indexed.len());
        assert_eq!(1, indexed[0].0);
        assert_eq!(2, indexed[1].0);
    }
}
