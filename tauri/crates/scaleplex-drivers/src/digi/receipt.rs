//! 寺冈交易流水解析：
//! - 8442 族：TWS `RDFL 81` 明细文件（每行一条记录的 16 进制文本，字段表 `SM100_RTRECEIPT_DETAIL.dsc`）；
//! - b 族：`ReadReceiptDetail` 返回的 366 字节紧凑结构 `ReceiptDetail`（每 512 字节一条）。

use chrono::{NaiveDate, NaiveDateTime};
use scaleplex_core::TradeRecord;

// ---------------------------------------------------------------------------
// 8442 族：16 进制文本行解析（DigiReceiptParser）
// ---------------------------------------------------------------------------

pub const RECEIPT_DETAIL_FILE_NO: i32 = 0x51;

struct FieldDef {
    name: &'static str,
    bytes: usize,
}

const FIELDS: &[FieldDef] = &[
    FieldDef { name: "RECT_No", bytes: 2 },
    FieldDef { name: "ITEM_ID", bytes: 2 },
    FieldDef { name: "RECT_RecSize", bytes: 2 },
    FieldDef { name: "D_ItemST", bytes: 4 },
    FieldDef { name: "D_PLUNo", bytes: 4 },
    FieldDef { name: "D_MGNo", bytes: 4 },
    FieldDef { name: "D_QTY", bytes: 4 },
    FieldDef { name: "D_Weight", bytes: 4 },
    FieldDef { name: "D_UPrice", bytes: 4 },
    FieldDef { name: "D_UPriceADis", bytes: 4 },
    FieldDef { name: "D_UPDisAMT", bytes: 4 },
    FieldDef { name: "D_NPrice", bytes: 4 },
    FieldDef { name: "D_ACTPrice", bytes: 4 },
    FieldDef { name: "D_PriceAFDT", bytes: 4 },
    FieldDef { name: "D_PriceAFSUBTD", bytes: 4 },
    FieldDef { name: "D_PriceAFUPOV", bytes: 4 },
    FieldDef { name: "D_TPriceDISCAMT", bytes: 4 },
    FieldDef { name: "D_IPriceAFTRUND", bytes: 4 },
    FieldDef { name: "D_TAXRNo", bytes: 1 },
    FieldDef { name: "DUMMY", bytes: 1 },
    FieldDef { name: "D_TAXR", bytes: 2 },
    FieldDef { name: "D_TAXVAL", bytes: 4 },
    FieldDef { name: "D_TAXVALAFSUBTD", bytes: 4 },
    FieldDef { name: "D_SPPriceNo", bytes: 1 },
    FieldDef { name: "DUMMY1", bytes: 1 },
    FieldDef { name: "D_ScaleNo", bytes: 3 },
    FieldDef { name: "DUMMY2", bytes: 1 },
    FieldDef { name: "D_VALPoint1", bytes: 4 },
    FieldDef { name: "D_PricePoint1", bytes: 4 },
    FieldDef { name: "D_VALPoint2", bytes: 4 },
    FieldDef { name: "D_PricePoint2", bytes: 4 },
    FieldDef { name: "D_TareVAL", bytes: 4 },
    FieldDef { name: "D_SPDISCStat", bytes: 1 },
    FieldDef { name: "D_MDStat", bytes: 1 },
    FieldDef { name: "D_JINRecBWeight", bytes: 4 },
    FieldDef { name: "D_JINRecBStat", bytes: 2 },
    FieldDef { name: "D_PUBFWeight", bytes: 4 },
    FieldDef { name: "D_PUBBonusP", bytes: 4 },
    FieldDef { name: "D_PUBFQTY", bytes: 4 },
    FieldDef { name: "D_TRCBCNT", bytes: 2 },
    FieldDef { name: "D_TRFATCNT", bytes: 2 },
    FieldDef { name: "D_TRSLHouse", bytes: 2 },
    FieldDef { name: "D_TRSLCNT", bytes: 2 },
    FieldDef { name: "D_TRCutHall", bytes: 2 },
    FieldDef { name: "D_TRCutCNT", bytes: 2 },
];

/// 16 进制文本 → 字节数组；非法返回 None。
pub fn hex_to_bytes(line: &str) -> Option<Vec<u8>> {
    let b = line.as_bytes();
    if b.is_empty() || b.len() % 2 != 0 {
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

/// BCD 大端 → 数字（每半字节一位）；非法半字节返回 None。
pub fn bcd(bytes: &[u8]) -> Option<i64> {
    let mut v: i64 = 0;
    for b in bytes {
        let hi = ((b >> 4) & 0x0F) as i64;
        let lo = (b & 0x0F) as i64;
        if hi > 9 || lo > 9 {
            return None;
        }
        v = v * 100 + hi * 10 + lo;
    }
    Some(v)
}

pub fn big_endian(bytes: &[u8]) -> i64 {
    let mut v: i64 = 0;
    for b in bytes {
        v = (v << 8) | (*b as i64);
    }
    v
}

pub fn parse_lines(lines: &[String], device_id: i64, plu_names: &std::collections::HashMap<i32, String>) -> Vec<TradeRecord> {
    lines
        .iter()
        .map(|s| s.trim())
        .filter(|s| s.len() >= 16)
        .filter_map(|line| parse_line(line, device_id, plu_names))
        .collect()
}

pub fn parse_line(
    line: &str,
    device_id: i64,
    plu_names: &std::collections::HashMap<i32, String>,
) -> Option<TradeRecord> {
    let bytes = hex_to_bytes(line)?;
    let mut offset = 0usize;
    let mut rect_no: i64 = 0;
    let mut item_id: i64 = 0;
    let mut plu_no = 0i32;
    let mut qty = 0i64;
    let mut weight = 0i32;
    let mut unit_price = 0i64;
    let mut act_price = 0i64;
    let mut date = String::new();
    let mut time = String::new();
    for f in FIELDS {
        if offset + f.bytes > bytes.len() {
            return None;
        }
        let chunk = &bytes[offset..offset + f.bytes];
        match f.name {
            "RECT_No" => rect_no = bcd(chunk).unwrap_or(0),
            "ITEM_ID" => item_id = bcd(chunk).unwrap_or(0),
            "D_PLUNo" => plu_no = bcd(chunk).unwrap_or(0) as i32,
            "D_QTY" => qty = big_endian(chunk),
            "D_Weight" => weight = big_endian(chunk) as i32,
            "D_UPrice" => unit_price = big_endian(chunk),
            "D_ACTPrice" => act_price = big_endian(chunk),
            "D_JINRecBWeight" => date = chunk.iter().map(|b| format!("{b:02x}")).collect(),
            "D_JINRecBStat" => time = bcd_time_text(chunk),
            _ => {}
        }
        offset += f.bytes;
    }
    let amount = if act_price > 0 {
        act_price
    } else {
        unit_price * if qty > 0 { qty } else { 1 }
    };
    let ts = parse_date_time(&date, &time);
    Some(TradeRecord {
        device_id,
        record_no: if rect_no > 0 { rect_no } else { item_id },
        ts,
        plu_no,
        plu_name: plu_names.get(&plu_no).cloned().unwrap_or_default(),
        weight,
        unit_price,
        amount,
        ..Default::default()
    })
}

fn parse_date_time(date: &str, time: &str) -> Option<String> {
    if date.len() != 8 || time.len() != 8 {
        return None;
    }
    let y: i32 = date[0..4].parse().ok()?;
    let mo: u32 = date[4..6].parse().ok()?;
    let d: u32 = date[6..8].parse().ok()?;
    let h: u32 = time[0..2].parse().ok()?;
    let mi: u32 = time[3..5].parse().ok()?;
    let s: u32 = time[6..8].parse().ok()?;
    NaiveDate::from_ymd_opt(y, mo, d)
        .and_then(|dd| dd.and_hms_opt(h, mi, s))
        .map(|t| t.format("%Y-%m-%dT%H:%M:%S").to_string())
}

/// BCD 日期 4 字节 → 8 位十六进制文本。
fn bcd_hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}

fn bcd_time_text(bytes: &[u8]) -> String {
    let s = bcd_hex(bytes);
    match s.len() {
        4 => format!("{}:{}:00", &s[0..2], &s[2..4]),
        6 => format!("{}:{}:{}", &s[0..2], &s[2..4], &s[4..6]),
        _ => s,
    }
}

// ---------------------------------------------------------------------------
// b 族：ReceiptDetail 366 字节结构（DigiReceiptDetailCodec）
// ---------------------------------------------------------------------------

pub const RECEIPT_STRUCT_SIZE: usize = 366;
pub const RECEIPT_BUFFER_SIZE: usize = 512;

struct DetailField {
    name: &'static str,
    size: usize,
}

const DETAIL_FIELDS: &[DetailField] = &[
    DetailField { name: "RecordNo", size: 4 },
    DetailField { name: "RecordSize", size: 2 },
    DetailField { name: "ItemStatus", size: 4 },
    DetailField { name: "PluNo", size: 4 },
    DetailField { name: "MG", size: 4 },
    DetailField { name: "QTY", size: 4 },
    DetailField { name: "Weight", size: 4 },
    DetailField { name: "Uprice", size: 4 },
    DetailField { name: "UpriceAfDisc", size: 4 },
    DetailField { name: "UPDiscAmt", size: 4 },
    DetailField { name: "NPrice", size: 4 },
    DetailField { name: "ActPrice", size: 4 },
    DetailField { name: "PriceAfDiscTax", size: 4 },
    DetailField { name: "PriceAfSTTLDisc", size: 4 },
    DetailField { name: "PriceAfUPOV", size: 4 },
    DetailField { name: "TTLPriceDiscAmt", size: 4 },
    DetailField { name: "ItPriceAFTTLRD", size: 4 },
    DetailField { name: "TaxRtNo", size: 1 },
    DetailField { name: "Dummy1", size: 1 },
    DetailField { name: "TaxRt", size: 2 },
    DetailField { name: "TaxVal", size: 4 },
    DetailField { name: "TaxValAfSTTLDisc", size: 4 },
    DetailField { name: "SPPriceNo", size: 1 },
    DetailField { name: "Dummy2", size: 1 },
    DetailField { name: "ScaleNo", size: 3 },
    DetailField { name: "Dummy3", size: 1 },
    DetailField { name: "ValOfPoint1", size: 4 },
    DetailField { name: "PriceOfPoint1", size: 4 },
    DetailField { name: "ValOfPoint2", size: 4 },
    DetailField { name: "PriceOfPoint2", size: 4 },
    DetailField { name: "TareVal", size: 4 },
    DetailField { name: "StPointDiscStat", size: 1 },
    DetailField { name: "MarkdStat", size: 1 },
    DetailField { name: "SaleDate", size: 4 },
    DetailField { name: "SaleTime", size: 2 },
    DetailField { name: "PublicFreeWT", size: 4 },
    DetailField { name: "PublicBonus", size: 4 },
    DetailField { name: "PublicFreeQTY", size: 4 },
    DetailField { name: "BornCountry", size: 2 },
    DetailField { name: "FatCountry", size: 2 },
    DetailField { name: "SlaugHouse", size: 2 },
    DetailField { name: "SlaugCountry", size: 2 },
    DetailField { name: "CutHall", size: 2 },
    DetailField { name: "CutCountry", size: 2 },
    DetailField { name: "ReferDate", size: 4 },
    DetailField { name: "OriginCountry", size: 2 },
    DetailField { name: "ReferCode", size: 20 },
    DetailField { name: "ReferType", size: 1 },
    DetailField { name: "ReferSet", size: 1 },
    DetailField { name: "PayTTLNo", size: 1 },
    DetailField { name: "Dummy4", size: 1 },
    DetailField { name: "PayNo1", size: 2 },
    DetailField { name: "PayQTY1", size: 4 },
    DetailField { name: "PayAmt1", size: 4 },
    DetailField { name: "PayAmtEuro1", size: 4 },
    DetailField { name: "Reserve1", size: 2 },
    DetailField { name: "PayNo2", size: 2 },
    DetailField { name: "PayQTY2", size: 4 },
    DetailField { name: "PayAmt2", size: 4 },
    DetailField { name: "PayAmtEuro2", size: 4 },
    DetailField { name: "Reserve2", size: 2 },
    DetailField { name: "PayNo3", size: 2 },
    DetailField { name: "PayQTY3", size: 4 },
    DetailField { name: "PayAmt3", size: 4 },
    DetailField { name: "PayAmtEuro3", size: 4 },
    DetailField { name: "Reserve3", size: 2 },
    DetailField { name: "Gtin", size: 14 },
    DetailField { name: "Kind", size: 2 },
    DetailField { name: "Category", size: 2 },
    DetailField { name: "Breed", size: 2 },
    DetailField { name: "LotNo", size: 30 },
    DetailField { name: "ContactRef", size: 10 },
    DetailField { name: "EatDate", size: 4 },
    DetailField { name: "TraceWT", size: 4 },
    DetailField { name: "TraceID", size: 4 },
    DetailField { name: "PriceBfDisc", size: 4 },
    DetailField { name: "ItemCode", size: 7 },
    DetailField { name: "IPAddrTail", size: 1 },
    DetailField { name: "ItemName", size: 50 },
    DetailField { name: "SellDate", size: 4 },
    DetailField { name: "PluEan", size: 7 },
    DetailField { name: "ScalePtNo", size: 1 },
    DetailField { name: "Dummy5", size: 2 },
    DetailField { name: "ClerkNo", size: 4 },
];

fn detail_offset(name: &str) -> Option<usize> {
    let mut offset = 0usize;
    for f in DETAIL_FIELDS {
        if f.name == name {
            return Some(offset);
        }
        offset += f.size;
    }
    None
}

fn detail_size(name: &str) -> usize {
    DETAIL_FIELDS.iter().find(|f| f.name == name).map(|f| f.size).unwrap_or(0)
}

fn detail_bcd(rec: &[u8], field: &str) -> Option<i64> {
    let off = detail_offset(field)?;
    let size = detail_size(field);
    bcd(&rec[off..off + size])
}

fn detail_le(rec: &[u8], field: &str) -> i64 {
    let Some(off) = detail_offset(field) else { return 0 };
    let size = detail_size(field);
    let mut v: i64 = 0;
    for i in 0..size {
        v |= (rec[off + i] as i64) << (8 * i);
    }
    v
}

fn detail_text(rec: &[u8], field: &str) -> String {
    let Some(off) = detail_offset(field) else { return String::new() };
    let size = detail_size(field);
    let raw: Vec<u8> = rec[off..off + size]
        .iter()
        .copied()
        .take_while(|&b| b != 0)
        .collect();
    if raw.is_empty() {
        return String::new();
    }
    let gbk = encoding_rs::GBK.decode(&raw);
    let text = if gbk.2 {
        encoding_rs::SHIFT_JIS.decode(&raw).0.into_owned()
    } else {
        gbk.0.into_owned()
    };
    text.trim().trim_matches('\0').to_string()
}

fn build_detail_time(rec: &[u8]) -> Option<NaiveDateTime> {
    let date_off = detail_offset("SaleDate")?;
    let hhmm = detail_bcd(rec, "SaleTime").unwrap_or(0);
    let hour = hhmm / 100;
    let minute = hhmm % 100;
    if hour > 23 || minute > 59 {
        return None;
    }
    let date_bytes = &rec[date_off..date_off + 4];
    let mut digits = String::new();
    for b in date_bytes {
        let hi = b >> 4;
        let lo = b & 0x0F;
        if hi > 9 || lo > 9 {
            continue;
        }
        digits.push_str(&format!("{hi}{lo}"));
    }
    let (year, month, day) = if digits.len() == 8 {
        (
            digits[0..4].parse::<i32>().ok()?,
            digits[4..6].parse::<u32>().ok()?,
            digits[6..8].parse::<u32>().ok()?,
        )
    } else if digits.len() >= 6 {
        (
            2000 + digits[0..2].parse::<i32>().ok()?,
            digits[2..4].parse::<u32>().ok()?,
            digits[4..6].parse::<u32>().ok()?,
        )
    } else {
        return None;
    };
    if !(2000..=2100).contains(&year) || !(1..=12).contains(&month) || !(1..=31).contains(&day) {
        return None;
    }
    NaiveDate::from_ymd_opt(year, month, day)
        .and_then(|d| d.and_hms_opt(hour as u32, minute as u32, 0))
}

/// 解析一条 ReceiptDetail 记录。
pub fn parse_detail(record: &[u8], device_id: i64) -> Option<TradeRecord> {
    if record.len() < RECEIPT_STRUCT_SIZE {
        return None;
    }
    let record_no = detail_bcd(record, "RecordNo").unwrap_or(0);
    let plu_no = detail_bcd(record, "PluNo")?;
    if plu_no <= 0 {
        return None;
    }
    let weight = detail_le(record, "Weight") as i32;
    let unit_price = detail_le(record, "Uprice");
    let act_price = detail_le(record, "ActPrice");
    let nominal = detail_le(record, "NPrice");
    let amount = if act_price > 0 {
        act_price
    } else if nominal > 0 {
        nominal
    } else {
        unit_price * weight as i64 / 1000
    };
    let ts = build_detail_time(record).map(|t| t.format("%Y-%m-%dT%H:%M:%S").to_string());
    let clerk = detail_bcd(record, "ClerkNo").unwrap_or(0);
    Some(TradeRecord {
        device_id,
        record_no,
        ts,
        plu_no: plu_no as i32,
        plu_name: detail_text(record, "ItemName"),
        weight,
        unit_price,
        amount,
        operator: if clerk != 0 { clerk.to_string() } else { String::new() },
        ..Default::default()
    })
}

/// 解析全部记录（每 [RECEIPT_BUFFER_SIZE] 字节一条，跳过全零空槽）。
pub fn parse_detail_all(bytes: &[u8], device_id: i64) -> Vec<TradeRecord> {
    let mut out = Vec::new();
    let mut off = 0usize;
    while off + RECEIPT_STRUCT_SIZE <= bytes.len() {
        let rec = &bytes[off..off + RECEIPT_STRUCT_SIZE];
        if rec.iter().any(|&b| b != 0) {
            if let Some(t) = parse_detail(rec, device_id) {
                out.push(t);
            }
        }
        off += RECEIPT_BUFFER_SIZE;
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn detail_fields_sum_to_366() {
        let total: usize = DETAIL_FIELDS.iter().map(|f| f.size).sum();
        assert_eq!(RECEIPT_STRUCT_SIZE, total, "ReceiptDetail 字段累加应等于 366");
    }

    #[test]
    fn parse_8442_receipt_line() {
        // 构造一条：RECT_No=0001, ITEM_ID=0001, RecSize=0000, ItemST=0, PLUNo=00000025,
        // MGNo=0003, QTY=00000002, Weight=00000100, UPrice=000007D0(2000分),
        // ACTPrice=00000FA0(4000分) … 其余填 0（总长按字段表）
        let mut bytes = vec![0u8; FIELDS.iter().map(|f| f.bytes).sum()];
        let mut off = 0;
        for f in FIELDS {
            match f.name {
                "RECT_No" => bytes[off..off + 2].copy_from_slice(&[0x00, 0x01]),
                "ITEM_ID" => bytes[off..off + 2].copy_from_slice(&[0x00, 0x01]),
                "D_PLUNo" => bytes[off..off + 4].copy_from_slice(&[0x00, 0x00, 0x00, 0x25]),
                "D_MGNo" => bytes[off..off + 4].copy_from_slice(&[0x00, 0x00, 0x00, 0x03]),
                "D_QTY" => bytes[off..off + 4].copy_from_slice(&[0, 0, 0, 2]),
                "D_Weight" => bytes[off..off + 4].copy_from_slice(&100u32.to_be_bytes()),
                "D_UPrice" => bytes[off..off + 4].copy_from_slice(&2000u32.to_be_bytes()),
                "D_ACTPrice" => bytes[off..off + 4].copy_from_slice(&4000u32.to_be_bytes()),
                "D_JINRecBWeight" => bytes[off..off + 4].copy_from_slice(&[0x20, 0x26, 0x12, 0x16]),
                "D_JINRecBStat" => bytes[off..off + 2].copy_from_slice(&[0x09, 0x30]),
                _ => {}
            }
            off += f.bytes;
        }
        let hex: String = bytes.iter().map(|b| format!("{b:02x}")).collect();
        let rec = parse_line(&hex, 9, &std::collections::HashMap::new()).unwrap();
        assert_eq!(9, rec.device_id);
        assert_eq!(1, rec.record_no);
        assert_eq!(25, rec.plu_no);
        assert_eq!(100, rec.weight);
        assert_eq!(2000, rec.unit_price);
        assert_eq!(4000, rec.amount);
        assert_eq!(Some("2026-12-16T09:30:00".to_string()), rec.ts);
    }

    #[test]
    fn parse_detail_record() {
        let mut rec = vec![0u8; RECEIPT_STRUCT_SIZE];
        // RecordNo(4) = BCD 00000012
        rec[0..4].copy_from_slice(&[0x00, 0x00, 0x00, 0x12]);
        // PluNo at offset 4+2+4 = 10
        let plu_off = detail_offset("PluNo").unwrap();
        rec[plu_off..plu_off + 4].copy_from_slice(&[0x00, 0x00, 0x00, 0x07]);
        let w_off = detail_offset("Weight").unwrap();
        rec[w_off..w_off + 4].copy_from_slice(&500i32.to_le_bytes());
        let up_off = detail_offset("Uprice").unwrap();
        rec[up_off..up_off + 4].copy_from_slice(&2680i32.to_le_bytes());
        let ap_off = detail_offset("ActPrice").unwrap();
        rec[ap_off..ap_off + 4].copy_from_slice(&1340i32.to_le_bytes());
        let sd_off = detail_offset("SaleDate").unwrap();
        rec[sd_off..sd_off + 4].copy_from_slice(&[0x20, 0x26, 0x12, 0x16]);
        let st_off = detail_offset("SaleTime").unwrap();
        rec[st_off..st_off + 2].copy_from_slice(&[0x09, 0x30]);
        let name_off = detail_offset("ItemName").unwrap();
        let name = encoding_rs::GBK.encode("鲜肉").0;
        rec[name_off..name_off + name.len()].copy_from_slice(&name);
        let clerk_off = detail_offset("ClerkNo").unwrap();
        rec[clerk_off..clerk_off + 4].copy_from_slice(&[0x00, 0x00, 0x00, 0x02]);

        let t = parse_detail(&rec, 5).unwrap();
        assert_eq!(5, t.device_id);
        assert_eq!(12, t.record_no);
        assert_eq!(7, t.plu_no);
        assert_eq!("鲜肉", t.plu_name);
        assert_eq!(500, t.weight);
        assert_eq!(2680, t.unit_price);
        assert_eq!(1340, t.amount);
        assert_eq!(Some("2026-12-16T09:30:00".to_string()), t.ts);
        assert_eq!("2", t.operator);

        // parse_detail_all 按 512 步长
        let mut all = vec![0u8; 512 * 2];
        all[..RECEIPT_STRUCT_SIZE].copy_from_slice(&rec);
        let list = parse_detail_all(&all, 5);
        assert_eq!(1, list.len());
    }
}
