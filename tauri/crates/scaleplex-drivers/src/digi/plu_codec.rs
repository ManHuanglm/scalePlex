//! 寺冈 b 族 LabelPLU 结构编解码（5284 字节，小端；移植自 Kotlin `DigiSm5100PluCodec`）。

use scaleplex_core::{PluItem, PluTextLine};

pub const STRUCT_SIZE: usize = 5284;
pub const DEFAULT_FONT: i32 = 15;

const OFF_PLU_NO: usize = 0;
const OFF_WEIGHT_UNIT: usize = 4;
const OFF_UPRICE_OVERRIDE: usize = 8;
const OFF_UPRICE: usize = 12;
const OFF_LABEL1: usize = 16;
const OFF_LABEL2: usize = 20;
const OFF_BAR_FORMAT: usize = 24;
const OFF_EAN_FLAGS: usize = 28;
const OFF_EAN_DATA: usize = 32;
const OFF_MG: usize = 52;
const OFF_SB_DATE: usize = 56;
const OFF_UB_DATE: usize = 60;
const OFF_COST: usize = 64;
const OFF_TARE: usize = 68;
const OFF_QTY: usize = 72;
const OFF_TAX_NO: usize = 76;
const OFF_COMMODITY: usize = 188;
const OFF_INGREDIENT: usize = 604;
const OFF_SP_MESSAGE: usize = 2164;
const TXT_ENTRY_SIZE: usize = 104;

fn put_int(b: &mut [u8], off: usize, v: i32) {
    b[off..off + 4].copy_from_slice(&v.to_le_bytes());
}

fn get_int(b: &[u8], off: usize) -> i32 {
    i32::from_le_bytes([b[off], b[off + 1], b[off + 2], b[off + 3]])
}

/// PluItem → LabelPLU 结构字节（[STRUCT_SIZE]）。
pub fn encode(p: &PluItem) -> Vec<u8> {
    let mut b = vec![0u8; STRUCT_SIZE];
    put_int(&mut b, OFF_PLU_NO, p.plu_no);
    // WeightUnit：0=计重 1=计数；PCS（计件）→1
    let count = p.weight_flag == 1 || p.unit == 4;
    put_int(&mut b, OFF_WEIGHT_UNIT, if count { 1 } else { 0 });
    put_int(&mut b, OFF_UPRICE_OVERRIDE, 1); // 允许秤端临时变价
    put_int(&mut b, OFF_UPRICE, p.unit_price.clamp(0, i32::MAX as i64) as i32);
    put_int(&mut b, OFF_LABEL1, p.label1_format);
    put_int(&mut b, OFF_LABEL2, p.label2_format);
    put_int(&mut b, OFF_BAR_FORMAT, p.barcode_format);
    put_int(&mut b, OFF_EAN_FLAGS, p.barcode_type);
    // EAN_Data：ItemCode char[10] + pad2 + BarCodeType + BarRightData
    let code = encoding_rs::GBK.encode(&p.ean_code).0;
    let n = code.len().min(10);
    b[OFF_EAN_DATA..OFF_EAN_DATA + n].copy_from_slice(&code[..n]);
    put_int(&mut b, OFF_EAN_DATA + 12, p.barcode_type);
    put_int(&mut b, OFF_EAN_DATA + 16, p.bar_right_data_type);
    put_int(&mut b, OFF_MG, p.main_group);
    put_int(&mut b, OFF_SB_DATE, p.sell_by_date.clamp(0, 999));
    put_int(&mut b, OFF_UB_DATE, p.effective_shelf_life_days().clamp(0, 999));
    put_int(&mut b, OFF_COST, p.cost.clamp(0, i32::MAX as i64) as i32);
    put_int(&mut b, OFF_TARE, p.tare.max(0));
    put_int(&mut b, OFF_QTY, p.qty.max(0));
    put_int(&mut b, OFF_TAX_NO, p.tax_rate_no);
    // 品名兜底：commodityLines 为空而 name 非空时，name 作为品名首行
    let fallback;
    let commodity: &[PluTextLine] = if !p.commodity_lines.is_empty() {
        &p.commodity_lines
    } else if !p.display_name().is_empty() {
        fallback = vec![PluTextLine {
            font_no: 0,
            text: p.display_name().to_string(),
        }];
        &fallback
    } else {
        &[]
    };
    put_text_entries(&mut b, OFF_COMMODITY, 4, commodity);
    put_text_entries(&mut b, OFF_INGREDIENT, 15, &p.ingredient_lines);
    put_text_entries(&mut b, OFF_SP_MESSAGE, 30, &p.special_msg_lines);
    b
}

fn put_text_entries(b: &mut [u8], base: usize, count: usize, lines: &[PluTextLine]) {
    for i in 0..count {
        let off = base + i * TXT_ENTRY_SIZE;
        let Some(line) = lines.get(i) else { continue };
        if line.text.trim().is_empty() {
            continue;
        }
        let font = if line.font_no > 0 { line.font_no } else { DEFAULT_FONT };
        put_int(b, off, font);
        let bytes = encoding_rs::GBK.encode(&line.text).0;
        let len = bytes.len().min(100);
        b[off + 4..off + 4 + len].copy_from_slice(&bytes[..len]);
    }
}

fn read_text_entries(b: &[u8], base: usize, count: usize) -> Vec<PluTextLine> {
    let mut out = Vec::new();
    for i in 0..count {
        let off = base + i * TXT_ENTRY_SIZE;
        let font = get_int(b, off);
        let mut end = off + 4;
        let stop = off + TXT_ENTRY_SIZE;
        while end < stop && b[end] != 0 {
            end += 1;
        }
        let text = encoding_rs::GBK.decode(&b[off + 4..end]).0.into_owned();
        if !text.trim().is_empty() {
            out.push(PluTextLine { font_no: font, text });
        }
    }
    out
}

/// LabelPLU 结构字节 → PluItem（PLU 回收）。
pub fn parse(data: &[u8]) -> Option<PluItem> {
    if data.len() < STRUCT_SIZE {
        return None;
    }
    let plu_no = get_int(data, OFF_PLU_NO);
    if plu_no <= 0 || plu_no >= 999_900 {
        return None;
    }
    let commodity = read_text_entries(data, OFF_COMMODITY, 4);
    let ingredients = read_text_entries(data, OFF_INGREDIENT, 15);
    let sp_messages = read_text_entries(data, OFF_SP_MESSAGE, 30);
    let weight_unit = get_int(data, OFF_WEIGHT_UNIT);
    let item_code_raw = encoding_rs::GBK.decode(&data[OFF_EAN_DATA..OFF_EAN_DATA + 10]).0.into_owned();
    let item_code = item_code_raw.trim_end_matches(['\0', ' ']).to_string();
    // 空闲槽/系统标记记录过滤
    if commodity.iter().all(|l| l.text.trim().is_empty()) && item_code.trim().is_empty() {
        return None;
    }
    let unit_price = get_int(data, OFF_UPRICE).max(0) as i64;
    let cost = get_int(data, OFF_COST).max(0) as i64;
    Some(PluItem {
        plu_no,
        weight_flag: if weight_unit == 1 { 1 } else { 0 },
        unit: if weight_unit == 1 { 4 } else { 0 },
        unit_price,
        label1_format: get_int(data, OFF_LABEL1),
        label2_format: get_int(data, OFF_LABEL2),
        barcode_format: get_int(data, OFF_BAR_FORMAT),
        barcode_type: get_int(data, OFF_EAN_DATA + 12),
        bar_right_data_type: get_int(data, OFF_EAN_DATA + 16),
        ean_code: item_code,
        main_group: get_int(data, OFF_MG),
        sell_by_date: get_int(data, OFF_SB_DATE),
        used_by_date: get_int(data, OFF_UB_DATE),
        cost,
        tare: get_int(data, OFF_TARE),
        qty: get_int(data, OFF_QTY),
        tax_rate_no: get_int(data, OFF_TAX_NO),
        name: commodity.first().map(|l| l.text.clone()).unwrap_or_default(),
        commodity_lines: commodity.into_iter().filter(|l| !l.text.trim().is_empty()).collect(),
        ingredient_lines: ingredients.into_iter().filter(|l| !l.text.trim().is_empty()).collect(),
        special_msg_lines: sp_messages.into_iter().filter(|l| !l.text.trim().is_empty()).collect(),
        ..Default::default()
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_label_plu() {
        let p = PluItem {
            plu_no: 7,
            name: "鲜肉".into(),
            name_en: "pork".into(),
            ean_code: "123456".into(),
            weight_flag: 0,
            unit: 0,
            main_group: 3,
            unit_price: 2680,
            cost: 2000,
            tare: 5,
            qty: 1,
            sell_by_date: 2,
            used_by_date: 7,
            label1_format: 1,
            label2_format: 2,
            barcode_format: 3,
            barcode_type: 9,
            bar_right_data_type: 2,
            tax_rate_no: 1,
            ..Default::default()
        };
        let b = encode(&p);
        assert_eq!(STRUCT_SIZE, b.len());
        let back = parse(&b).expect("应能解析");
        assert_eq!(7, back.plu_no);
        assert_eq!(0, back.weight_flag);
        assert_eq!(2680, back.unit_price);
        assert_eq!(2000, back.cost);
        assert_eq!(3, back.main_group);
        assert_eq!(5, back.tare);
        assert_eq!(2, back.sell_by_date);
        assert_eq!(7, back.used_by_date);
        assert_eq!("123456", back.ean_code);
        assert_eq!("鲜肉", back.name);
        assert_eq!(9, back.barcode_type);
        assert_eq!(2, back.bar_right_data_type);
    }

    #[test]
    fn skips_empty_slot_marker() {
        let mut b = vec![0u8; STRUCT_SIZE];
        put_int(&mut b, OFF_PLU_NO, 999_997);
        put_int(&mut b, OFF_UPRICE, 100);
        assert!(parse(&b).is_none());
    }

    #[test]
    fn rejects_blank_record() {
        let mut b = vec![0u8; STRUCT_SIZE];
        put_int(&mut b, OFF_PLU_NO, 5);
        assert!(parse(&b).is_none());
    }
}
