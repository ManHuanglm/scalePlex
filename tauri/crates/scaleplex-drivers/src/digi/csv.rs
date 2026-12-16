//! 寺冈 CSV 编解码：
//! - [`crate::digi::csv::plu_csv`]：8442 族官方 `PLU_Demo1.csv` 格式（SMScale.dll 下发/回收）；
//! - [`crate::digi::csv::etp_csv`]：ETP 族（SM-120）`plu0uall.csv` 全量 CSV 解析。
//!
//! 移植自 Kotlin `DigiPluCsvCodec` / `DigiEtpCsvCodec`。

use scaleplex_core::{display_to_minor, minor_to_display, PluItem, PluTextLine};

/// 引号感知 CSV 分割（支持 `""` 转义）。
pub fn split_csv(line: &str) -> Vec<String> {
    let mut cols = Vec::new();
    let mut sb = String::new();
    let mut in_quotes = false;
    let chars: Vec<char> = line.chars().collect();
    let mut i = 0;
    while i < chars.len() {
        let ch = chars[i];
        if in_quotes && ch == '"' && i + 1 < chars.len() && chars[i + 1] == '"' {
            sb.push('"');
            i += 1;
        } else if ch == '"' {
            in_quotes = !in_quotes;
        } else if ch == ',' && !in_quotes {
            cols.push(std::mem::take(&mut sb));
        } else {
            sb.push(ch);
        }
        i += 1;
    }
    cols.push(sb);
    cols
}

fn escape_csv(v: &str) -> String {
    if v.contains(',') || v.contains('"') || v.contains('\n') {
        format!("\"{}\"", v.replace('"', "\"\""))
    } else {
        v.to_string()
    }
}

/// 8442 族 `PLU_Demo1.csv` 编解码。
pub mod plu_csv {
    use super::*;

    pub const HEADER: &[&str] = &[
        "PLU_No", "Weight_Flag", "MG_Code", "Unit_Price", "Cost",
        "Barcode_Format", "Flag_data", "Right_side_data_of_item_barcode", "EAN_Code",
        "Used_By_Date", "Commodity_line1_no", "Commodity_line1_character_size", "Commodity_line1_name",
        "Commodity_line2_no", "Commodity_line2_character_size", "Commodity_line2_name",
        "PLU_Tare", "Label1_Format", "Label2_Format", "Place_No", "Tax_rate_no",
        "Quantity", "Quantity_Symbol_Type", "Sell_By_Date", "Sell_By_Time", "Used_by_time",
        "Packed_Date", "Packed_Time", "Special_Message_no", "Ingredient_no",
        "Special_Message_line1_no", "Special_Message_line1_character_size", "Special_Message_line1_name",
        "Special_Message_line2_no", "Special_Message_line2_character_size", "Special_Message_line2_name",
        "Special_Message_line3_no", "Special_Message_line3_character_size", "Special_Message_line3_name",
        "Special_Message_line4_no", "Special_Message_line4_character_size", "Special_Message_line4_name",
        "Special_Message_line5_no", "Special_Message_line5_character_size", "Special_Message_line5_name",
        "Ingedients_line1_no", "Ingedients_line1_character_size", "Ingedients_line1_name",
        "Ingedients_line2_no", "Ingedients_line2_character_size", "Ingedients_line2_name",
        "Ingedients_line3_no", "Ingedients_line3_character_size", "Ingedients_line3_name",
        "Ingedients_line4_no", "Ingedients_line4_character_size", "Ingedients_line4_name",
        "Ingedients_line5_no", "Ingedients_line5_character_size", "Ingedients_line5_name",
    ];

    /// 解析 PLU_Demo1 格式 CSV（可带表头）。
    pub fn parse(lines: &[String], price_decimals: u32) -> Vec<PluItem> {
        let mut result = Vec::new();
        let mut header_skipped = false;
        for raw in lines {
            let line = raw.trim_end_matches(['\r', '\n']);
            if line.trim().is_empty() {
                continue;
            }
            if !header_skipped {
                header_skipped = true;
                if line.to_lowercase().starts_with("plu_no") {
                    continue;
                }
            }
            let cols = split_csv(line);
            if cols.is_empty() || cols[0].trim().is_empty() {
                continue;
            }
            result.push(from_columns(&cols, price_decimals));
        }
        result
    }

    fn from_columns(c: &[String], price_decimals: u32) -> PluItem {
        let s = |i: usize| -> String { c.get(i).map(|v| v.trim().to_string()).unwrap_or_default() };
        let n = |i: usize| -> i32 { s(i).parse().unwrap_or(0) };
        let mut commodity = Vec::new();
        let l1 = s(12);
        if !l1.is_empty() {
            commodity.push(PluTextLine { font_no: n(11), text: l1 });
        }
        let l2 = s(15);
        if !l2.is_empty() {
            commodity.push(PluTextLine { font_no: n(14), text: l2 });
        }
        let mut special = Vec::new();
        for k in 0..5 {
            let name_col = 32 + k * 3;
            let text = s(name_col);
            if !text.is_empty() {
                special.push(PluTextLine { font_no: n(name_col - 1), text });
            }
        }
        let mut ingredients = Vec::new();
        for k in 0..5 {
            let name_col = 47 + k * 3;
            let text = s(name_col);
            if !text.is_empty() {
                ingredients.push(PluTextLine { font_no: n(name_col - 1), text });
            }
        }
        PluItem {
            plu_no: n(0),
            weight_flag: n(1),
            main_group: s(2).parse().unwrap_or(997),
            unit_price: display_to_minor(&s(3), price_decimals),
            cost: display_to_minor(&s(4), price_decimals),
            barcode_format: n(5),
            flag_data: s(6),
            bar_right_data_type: n(7),
            ean_code: s(8),
            used_by_date: n(9),
            commodity_lines: commodity,
            tare: n(16),
            label1_format: n(17),
            label2_format: n(18),
            place_no: n(19),
            tax_rate_no: n(20),
            qty: n(21),
            sell_by_date: n(23),
            packed_date: n(26),
            special_msg_lines: special,
            ingredient_lines: ingredients,
            ..Default::default()
        }
    }

    /// 生成 PLU_Demo1 格式 CSV 行（含表头）。
    pub fn write_plus(items: &[PluItem], price_decimals: u32, header: bool) -> Vec<String> {
        let mut out = Vec::new();
        if header {
            out.push(HEADER.join(","));
        }
        for p in items {
            let mut c: Vec<String> = vec![String::new(); HEADER.len()];
            c[0] = p.plu_no.to_string();
            c[1] = p.weight_flag.to_string();
            c[2] = p.main_group.to_string();
            c[3] = minor_to_display(p.unit_price, price_decimals);
            c[4] = minor_to_display(p.cost, price_decimals);
            c[5] = p.barcode_format.to_string();
            c[6] = p.flag_data.clone();
            c[7] = p.bar_right_data_type.to_string();
            c[8] = p.ean_code.clone();
            c[9] = p.effective_shelf_life_days().to_string();
            let cl = &p.commodity_lines;
            if !cl.is_empty() {
                c[10] = "1".into();
                c[11] = cl[0].font_no.to_string();
                c[12] = cl[0].text.clone();
            }
            if cl.len() > 1 {
                c[13] = "1".into();
                c[14] = cl[1].font_no.to_string();
                c[15] = cl[1].text.clone();
            }
            c[16] = p.tare.to_string();
            c[17] = p.label1_format.to_string();
            c[18] = p.label2_format.to_string();
            c[19] = p.place_no.to_string();
            c[20] = p.tax_rate_no.to_string();
            c[21] = p.qty.to_string();
            c[23] = p.sell_by_date.to_string();
            c[26] = p.packed_date.to_string();
            // 表头列：Special_Message_lineN_{no,size,name} 从 30 起；Ingedients_lineN 从 45 起。
            // （Kotlin 版 write 曾整体错位 1 列，这里按表头/parse 的列位对齐，保证写-读可往返）
            for (n, line) in p.special_msg_lines.iter().take(5).enumerate() {
                c[30 + n * 3] = (n + 1).to_string();
                c[31 + n * 3] = line.font_no.to_string();
                c[32 + n * 3] = line.text.clone();
            }
            for (n, line) in p.ingredient_lines.iter().take(5).enumerate() {
                c[45 + n * 3] = (n + 1).to_string();
                c[46 + n * 3] = line.font_no.to_string();
                c[47 + n * 3] = line.text.clone();
            }
            out.push(c.iter().map(|v| escape_csv(v)).collect::<Vec<_>>().join(","));
        }
        out
    }
}

/// ETP 族（SM-120）`plu0uall.csv` 解析（138 列 GBK CSV，无表头）。
pub mod etp_csv {
    use super::*;

    const COL_PLU_NO: usize = 0;
    const COL_LABEL1: usize = 19;
    const COL_BAR_FORMAT: usize = 21;
    const COL_BARCODE: usize = 23;
    const COL_MAIN_GROUP: usize = 27;
    const COL_NAME: usize = 102;

    pub fn parse(csv: &str) -> Vec<PluItem> {
        csv.split('\n').filter_map(parse_line).collect()
    }

    pub fn parse_line(line: &str) -> Option<PluItem> {
        if line.trim().is_empty() {
            return None;
        }
        let cols = split_csv(line.trim_end_matches('\r'));
        let plu_no: i32 = cols.get(COL_PLU_NO)?.trim().parse().ok()?;
        let raw_name = cols.get(COL_NAME).map(|s| s.trim()).unwrap_or("");
        let name = raw_name
            .strip_prefix('"')
            .and_then(|s| s.strip_suffix('"'))
            .unwrap_or(raw_name)
            .trim()
            .to_string();
        if name.is_empty() {
            return None;
        }
        let field = |i: usize| -> i32 {
            cols.get(i).and_then(|s| s.trim().parse().ok()).unwrap_or(0)
        };
        Some(PluItem {
            plu_no,
            name,
            ean_code: cols.get(COL_BARCODE).map(|s| s.trim().to_string()).unwrap_or_default(),
            main_group: field(COL_MAIN_GROUP),
            label1_format: field(COL_LABEL1),
            barcode_format: field(COL_BAR_FORMAT),
            // 单价小数位约定待与秤端对照校准，暂不下发错误价格
            unit_price: 0,
            ..Default::default()
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn header_has_60_columns() {
        assert_eq!(60, plu_csv::HEADER.len());
    }

    #[test]
    fn write_and_parse_roundtrip() {
        let p = PluItem {
            plu_no: 12,
            weight_flag: 0,
            main_group: 3,
            unit_price: 1990,
            cost: 1200,
            barcode_format: 2,
            bar_right_data_type: 1,
            ean_code: "6901".into(),
            used_by_date: 5,
            commodity_lines: vec![PluTextLine { font_no: 15, text: "苹果".into() }],
            tare: 5,
            label1_format: 1,
            label2_format: 2,
            place_no: 4,
            tax_rate_no: 1,
            qty: 1,
            sell_by_date: 2,
            packed_date: 0,
            special_msg_lines: vec![PluTextLine { font_no: 15, text: "特价".into() }],
            ingredient_lines: vec![PluTextLine { font_no: 15, text: "成分".into() }],
            ..Default::default()
        };
        let lines = plu_csv::write_plus(&[p.clone()], 2, true);
        let back = plu_csv::parse(&lines, 2);
        assert_eq!(1, back.len());
        let b = &back[0];
        assert_eq!(12, b.plu_no);
        assert_eq!(1990, b.unit_price);
        assert_eq!(1200, b.cost);
        assert_eq!("苹果", b.commodity_lines[0].text);
        assert_eq!(15, b.commodity_lines[0].font_no);
        assert_eq!("特价", b.special_msg_lines[0].text);
        assert_eq!("成分", b.ingredient_lines[0].text);
        assert_eq!(2, b.sell_by_date);
        assert_eq!(5, b.used_by_date);
    }

    #[test]
    fn etp_csv_parses_named_columns() {
        // 138 列里 0=PLU、18=单价、19=标签1、21=条码格式、23=条码、27=部门、102=品名
        let mut cols = vec![String::new(); 138];
        cols[0] = "5".into();
        cols[19] = "2".into();
        cols[21] = "3".into();
        cols[23] = "6901234567".into();
        cols[27] = "4".into();
        cols[102] = "\"鲜肉,精选\"".into();
        let line = cols.join(",");
        let p = etp_csv::parse_line(&line).unwrap();
        assert_eq!(5, p.plu_no);
        assert_eq!("鲜肉,精选", p.name);
        assert_eq!("6901234567", p.ean_code);
        assert_eq!(4, p.main_group);
        assert_eq!(2, p.label1_format);
        assert_eq!(3, p.barcode_format);
        assert_eq!(0, p.unit_price);
        // 空品名（空闲槽）跳过
        let mut empty = vec![String::new(); 138];
        empty[0] = "999997".into();
        assert!(etp_csv::parse_line(&empty.join(",")).is_none());
    }
}
