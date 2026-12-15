//! 大华 TMA_07 条码秤 TCP 驱动（真机抓包标定 2026-11-28 @192.168.0.150:4001）。
//!
//! 协议为 ASCII 文本帧（CRLF 结尾，秤端应答以 ETX `0x03` 结尾），逐字移植自
//! Kotlin 版 `DahuaProto` / `DahuaTcpDriver`：
//! - PLU 下发 `!0V{号}A{73 位数字段}{条码段}` → 应答 `0v{号}a…`（ACK 不区分成败，
//!   单价/代码非法由 `encode_digits` 前置拒绝）；
//! - PLU 回收 `!0U{号}A` → `0u{号}A{数据}` / `0u{号}Anoplu`（空槽）；
//! - 流水回收 `!0J{记录}A`，结束标志 `0j{号}ac`；清空 `!0HA` → `0h…`；
//! - 校时 `!0P{yyMMddHHmm}` → `0p…`（无读时命令）；
//! - 标签格式表 `!0L{页}A{23×4 位格式号}` → `0l…`。
//!
//! 秤端在会话活跃期间拒绝一切新 TCP 连接，且外来连接会干扰应答，因此用「忙表」
//! 做互斥：会话中 `status` 直接视为在线、不再连秤。

use async_trait::async_trait;
use chrono::{Datelike, Local, NaiveDate, Timelike};
use scaleplex_core::{
    BatchError, BatchResult, PluItem, ScaleBrand, ScaleDevice, ScaleStatus, TradeRecord,
};
use std::collections::HashSet;
use std::sync::{Mutex, OnceLock};
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

use crate::{DriverError, ScaleDriver};

/// PLU 号合法范围（doc：0001~4000）。
pub const PLU_NO_MAX: i32 = 4000;
/// 回收扫描上界（官方软件全量回收 0001~0999）。
pub const UPLOAD_SCAN_MAX: i32 = 999;
/// 标签格式表 4 页 × 23 格 = 92。
pub const LABEL_TABLE_SIZE: i32 = 92;
const LABEL_PER_PAGE: i32 = 23;
const ETX: u8 = 0x03;
const MAX_RESPONSE: usize = 4096;
const TRADE_SCAN_MAX: i32 = 5000;
const DEFAULT_SHOP_NO: i32 = 1;

// ---------------------------------------------------------------------------
// 协议编解码（对齐 Kotlin [DahuaProto]）
// ---------------------------------------------------------------------------

fn plu4(no: i32) -> String {
    format!("{:04}", no.clamp(1, PLU_NO_MAX))
}

pub fn plu_query_frame(plu_no: i32) -> Vec<u8> {
    format!("!0U{}A\r\n", plu4(plu_no)).into_bytes()
}

pub fn plu_write_frame(plu_no: i32, digits: &str, barcode_segment: &str) -> Vec<u8> {
    format!("!0V{}A{}{}\r\n", plu4(plu_no), digits, barcode_segment).into_bytes()
}

pub fn label_table_frames() -> Vec<Vec<u8>> {
    (0..4)
        .map(|page| {
            let numbers: String = (1 + page * LABEL_PER_PAGE..=page * LABEL_PER_PAGE + LABEL_PER_PAGE)
                .map(|n| format!("{n:04}"))
                .collect();
            format!("!0L{:02}A{}\r\n", page, numbers).into_bytes()
        })
        .collect()
}

pub fn trade_query_frame(record_no: i32) -> Vec<u8> {
    format!("!0J{:04}A\r\n", record_no).into_bytes()
}

pub fn trade_clear_frame() -> Vec<u8> {
    b"!0HA\r\n".to_vec()
}

/// 73 位 PLU 数字段（布局见旧 `DahuaProto` 注释）。
pub fn encode_digits(plu: &PluItem, shop_no: i32) -> Result<String, DriverError> {
    if plu.unit_price <= 0 {
        return Err(DriverError::Protocol(
            "大华秤拒收单价为 0 的商品（协议层校验不通过）".into(),
        ));
    }
    let code = format!("{:07}", plu.plu_no.clamp(0, 9_999_999));
    let price = format!("{:06}", plu.unit_price.clamp(0, 999_999));
    let mode = if plu.weight_flag == 1 { '1' } else { '0' };
    let used_by = format!("{:03}", plu.used_by_date.clamp(0, 999));
    let dept = format!("{:02}", plu.main_group.clamp(0, 99));
    let shop = format!("{:02}", shop_no.clamp(0, 99));
    let digits = format!(
        "{code}{price}{mode}000000{used_by}{shop}{dept}0000000000000{}{}{}{}",
        "00000", "00", "00", "000000000000000000000000"
    );
    debug_assert_eq!(73, digits.len());
    Ok(digits)
}

pub struct DecodedPlu {
    pub item_code: String,
    pub unit_price: i64,
    pub weight_flag: i32,
    pub used_by_date: i32,
    pub shop_no: i32,
    pub dept_no: i32,
}

pub fn decode_digits(digits: &str) -> Result<DecodedPlu, DriverError> {
    if digits.len() < 73 {
        return Err(DriverError::Protocol(format!(
            "PLU 数字段长度异常: {}",
            digits.len()
        )));
    }
    let b = digits.as_bytes();
    Ok(DecodedPlu {
        item_code: digits[0..7].to_string(),
        unit_price: digits[7..13].parse().unwrap_or(0),
        weight_flag: if b[13] == b'1' { 1 } else { 0 },
        used_by_date: digits[20..23].parse().unwrap_or(0),
        shop_no: digits[23..25].parse().unwrap_or(0),
        dept_no: digits[25..27].parse().unwrap_or(0),
    })
}

pub fn barcode_segment(ean_code: &str) -> String {
    let t = ean_code.trim();
    if t.is_empty() {
        "B00C00D00E".into()
    } else {
        format!("B{t}CDE")
    }
}

pub struct ParsedPlu {
    pub digits: String,
    pub barcode_segment: String,
}

/// 回收应答解析：`noplu` = 空槽；否则拆出数字段 + 条码段。
pub fn parse_plu_response(resp: &str, expect_no: i32) -> Option<ParsedPlu> {
    if resp.contains("noplu") {
        return None;
    }
    let prefix = format!("0u{}A", plu4(expect_no));
    let body = resp.strip_prefix(&prefix)?;
    let body = body
        .split('\u{3}')
        .next()
        .unwrap_or("")
        .trim_end_matches(['\r', '\n']);
    let b_idx = body.find('B')?;
    Some(ParsedPlu {
        digits: body[..b_idx].to_string(),
        barcode_segment: body[b_idx..].to_string(),
    })
}

/// 条码段解析：`B{码}C…D…E`，"00" 视为空。
pub fn parse_barcode(segment: &str) -> String {
    let Some(b) = segment.find('B') else { return String::new() };
    let Some(c) = segment.find('C') else { return String::new() };
    if c < b {
        return String::new();
    }
    let code = &segment[b + 1..c];
    if code == "00" || code.chars().all(|ch| ch == '0') {
        String::new()
    } else {
        code.to_string()
    }
}

/// 流水应答：`0j{号}a{数据}`；结束标志 `0j{号}ac` 返回 None。
pub fn parse_trade_response(resp: &str, expect_no: i32) -> Option<String> {
    let prefix = format!("0j{:04}a", expect_no);
    let body = resp.strip_prefix(&prefix)?;
    let body = body
        .split('\u{3}')
        .next()
        .unwrap_or("")
        .trim_end_matches(['\r', '\n']);
    if body == "c" {
        None
    } else {
        Some(body.to_string())
    }
}

/// 流水数据解析（真机标定 2026-11-28）：
/// `[0:10]` yy MM dd HH mm（月份>16 时 −16）；`[10:14]` 店号；`[14:18]` PLU；
/// `[18:24]` 重量(0.1g)；`[24:30]` 单价(0.1 分)；`[30:36]` 总价(分)。
pub fn parse_trade_data(device_id: i64, record_no: i32, data: &str) -> TradeRecord {
    let mut d = data.to_string();
    if d.len() < 54 {
        d.push_str(&"0".repeat(54 - d.len()));
    }
    let num = |range: std::ops::Range<usize>| -> i64 { d[range].trim().parse().unwrap_or(0) };
    let yy = num(0..2);
    let month_raw = num(2..4);
    let month = if month_raw > 16 { month_raw - 16 } else { month_raw };
    let day = num(4..6);
    let hour = num(6..8);
    let minute = num(8..10);
    let year = 2000 + yy as i32;
    let ts = NaiveDate::from_ymd_opt(year, month as u32, day as u32).and_then(|date| {
        date.and_hms_opt(hour as u32, minute as u32, 0)
    });
    TradeRecord {
        device_id,
        record_no: record_no as i64,
        ts: ts.map(|t| t.format("%Y-%m-%dT%H:%M:%S").to_string()),
        plu_no: num(14..18) as i32,
        weight: (num(18..24) / 10) as i32,
        unit_price: num(24..30) / 10,
        amount: num(30..36),
        operator: d[10..14].to_string(),
        ..Default::default()
    }
}

// ---------------------------------------------------------------------------
// 会话
// ---------------------------------------------------------------------------

struct Session {
    stream: TcpStream,
    read_ms: u64,
}

impl Session {
    async fn open(device: &ScaleDevice) -> Result<Session, DriverError> {
        let port = device.effective_port();
        let connect_ms = if device.connect_timeout > 0 { device.connect_timeout as u64 } else { 3000 };
        let read_ms = if device.read_timeout > 0 { device.read_timeout.max(2500) as u64 } else { 2500 };
        let addr = format!("{}:{}", device.ip.trim(), port);
        let stream = tokio::time::timeout(
            Duration::from_millis(connect_ms),
            TcpStream::connect(&addr),
        )
        .await
        .map_err(|_| DriverError::Timeout(format!("连接 {addr} 超时")))?
        .map_err(|e| DriverError::Connect(format!("{addr}: {e}")))?;
        let _ = stream.set_nodelay(true);
        Ok(Session { stream, read_ms })
    }

    /// 发一帧并读至 ETX（或读超时）；无任何应答返回 None。
    async fn request(&mut self, frame: &[u8]) -> Result<Option<String>, DriverError> {
        self.stream
            .write_all(frame)
            .await
            .map_err(|e| DriverError::Io(e.to_string()))?;
        let _ = self.stream.flush().await;

        let mut buf: Vec<u8> = Vec::with_capacity(256);
        let mut tmp = [0u8; 1024];
        let deadline = tokio::time::Instant::now() + Duration::from_millis(self.read_ms);
        loop {
            let remain = deadline.saturating_duration_since(tokio::time::Instant::now());
            if remain.is_zero() {
                break;
            }
            match tokio::time::timeout(remain, self.stream.read(&mut tmp)).await {
                Err(_) => break,
                Ok(Ok(0)) => break,
                Ok(Ok(n)) => {
                    buf.extend_from_slice(&tmp[..n]);
                    if buf.last() == Some(&ETX) || buf.len() >= MAX_RESPONSE {
                        break;
                    }
                }
                Ok(Err(e)) => return Err(DriverError::Io(e.to_string())),
            }
        }
        if buf.is_empty() {
            return Ok(None);
        }
        Ok(Some(String::from_utf8_lossy(&buf).into_owned()))
    }
}

// ---------------------------------------------------------------------------
// 忙表：同一时刻只允许一个操作连接某台秤
// ---------------------------------------------------------------------------

fn busy_set() -> &'static Mutex<HashSet<i64>> {
    static BUSY: OnceLock<Mutex<HashSet<i64>>> = OnceLock::new();
    BUSY.get_or_init(|| Mutex::new(HashSet::new()))
}

fn busy_key(device: &ScaleDevice) -> i64 {
    if device.id != 0 {
        device.id
    } else {
        // 未入库设备用 IP 的简单哈希做键
        device.ip.bytes().fold(0i64, |a, b| a.wrapping_mul(31).wrapping_add(b as i64))
    }
}

fn is_busy(key: i64) -> bool {
    busy_set().lock().map(|s| s.contains(&key)).unwrap_or(false)
}

fn mark_busy(key: i64) -> Result<(), DriverError> {
    let mut s = busy_set().lock().map_err(|_| DriverError::Io("busy lock".into()))?;
    if !s.insert(key) {
        return Err(DriverError::Protocol("大华秤操作进行中，请稍后再试".into()));
    }
    Ok(())
}

fn unmark_busy(key: i64) {
    if let Ok(mut s) = busy_set().lock() {
        s.remove(&key);
    }
}

async fn with_session<T, F, Fut>(device: &ScaleDevice, f: F) -> Result<T, DriverError>
where
    F: FnOnce(Session) -> Fut,
    Fut: std::future::Future<Output = Result<T, DriverError>>,
{
    let key = busy_key(device);
    mark_busy(key)?;
    let res = async {
        let ses = Session::open(device).await?;
        f(ses).await
    }
    .await;
    unmark_busy(key);
    res
}

// ---------------------------------------------------------------------------
// 驱动
// ---------------------------------------------------------------------------

#[derive(Default)]
pub struct DahuaDriver;

#[async_trait]
impl ScaleDriver for DahuaDriver {
    fn brand(&self) -> ScaleBrand {
        ScaleBrand::Dahua
    }

    async fn status(&self, device: &ScaleDevice) -> Result<ScaleStatus, DriverError> {
        let port = device.effective_port();
        if is_busy(busy_key(device)) {
            return Ok(ScaleStatus {
                online: true,
                model: device.model.clone(),
                channel: format!("TCP:{port}(会话中)"),
                channel_detail: "下发/回收会话进行中，跳过端口探测".into(),
                version: String::new(),
            });
        }
        let connect_ms = if device.connect_timeout > 0 { device.connect_timeout as u64 } else { 3000 };
        let addr = format!("{}:{}", device.ip.trim(), port);
        match tokio::time::timeout(Duration::from_millis(connect_ms), TcpStream::connect(&addr)).await {
            Ok(Ok(_)) => Ok(ScaleStatus {
                online: true,
                model: device.model.clone(),
                channel: format!("TCP:{port}"),
                channel_detail: format!("{port} 端口可连"),
                version: String::new(),
            }),
            Ok(Err(e)) => Err(DriverError::Connect(format!("{addr}: {e}"))),
            Err(_) => Err(DriverError::Timeout(format!("连接 {addr} 超时"))),
        }
    }

    async fn download_batch(
        &self,
        device: &ScaleDevice,
        plus: &[PluItem],
    ) -> Result<BatchResult, DriverError> {
        let mut success = 0usize;
        let mut errors: Vec<BatchError> = Vec::new();
        for plu in plus {
            let res = with_session(device, |mut ses| {
                let plu = plu;
                async move {
                    let digits = encode_digits(plu, DEFAULT_SHOP_NO)?;
                    let frame = plu_write_frame(
                        plu.plu_no,
                        &digits,
                        &barcode_segment(&plu.ean_code),
                    );
                    let resp = ses
                        .request(&frame)
                        .await?
                        .ok_or_else(|| DriverError::Timeout(format!("大华下发无应答 (PLU {})", plu.plu_no)))?;
                    let expect = format!("0v{:04}a", plu.plu_no.clamp(1, PLU_NO_MAX));
                    if !resp.starts_with(&expect) {
                        return Err(DriverError::Protocol(format!(
                            "大华下发烧录应答异常 (PLU {}): {resp}",
                            plu.plu_no
                        )));
                    }
                    Ok(())
                }
            })
            .await;
            match res {
                Ok(()) => success += 1,
                Err(e) => errors.push(BatchError {
                    device_id: device.id,
                    plu_no: Some(plu.plu_no),
                    message: e.to_string(),
                }),
            }
        }
        Ok(BatchResult {
            total: plus.len(),
            success,
            failed: plus.len() - success,
            errors,
        })
    }

    async fn upload_plu(&self, device: &ScaleDevice) -> Result<Vec<PluItem>, DriverError> {
        with_session(device, |mut ses| async move {
            let mut items = Vec::new();
            for no in 1..=UPLOAD_SCAN_MAX {
                let resp = ses
                    .request(&plu_query_frame(no))
                    .await?
                    .ok_or_else(|| DriverError::Timeout(format!("大华回收无应答 (PLU {no})")))?;
                let Some(parsed) = parse_plu_response(&resp, no) else {
                    continue;
                };
                let d = decode_digits(&parsed.digits)?;
                items.push(PluItem {
                    plu_no: no,
                    unit_price: d.unit_price,
                    weight_flag: d.weight_flag,
                    used_by_date: d.used_by_date,
                    main_group: d.dept_no,
                    ean_code: parse_barcode(&parsed.barcode_segment),
                    ..Default::default()
                });
            }
            Ok(items)
        })
        .await
    }

    async fn read_trade_log(&self, device: &ScaleDevice) -> Result<Vec<TradeRecord>, DriverError> {
        with_session(device, |mut ses| async move {
            let mut records = Vec::new();
            for no in 1..=TRADE_SCAN_MAX {
                let resp = ses.request(&trade_query_frame(no)).await?;
                let Some(resp) = resp else { break };
                let Some(data) = parse_trade_response(&resp, no) else {
                    break;
                };
                records.push(parse_trade_data(device.id, no, &data));
            }
            Ok(records)
        })
        .await
    }

    async fn sync_time(&self, device: &ScaleDevice) -> Result<(), DriverError> {
        with_session(device, |mut ses| async move {
            let now = Local::now();
            let frame = format!(
                "!0P{:02}{:02}{:02}{:02}{:02}\r\n",
                now.year() % 100,
                now.month(),
                now.day(),
                now.hour(),
                now.minute()
            );
            let resp = ses
                .request(frame.as_bytes())
                .await?
                .ok_or_else(|| DriverError::Timeout("大华校时无应答".into()))?;
            if !resp.starts_with("0p") {
                return Err(DriverError::Protocol(format!("大华校时应答异常: {resp}")));
            }
            Ok(())
        })
        .await
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encode_digits_is_73_chars_with_fields_in_place() {
        let p = PluItem {
            plu_no: 12,
            unit_price: 1990,
            weight_flag: 0,
            used_by_date: 5,
            main_group: 7,
            ..Default::default()
        };
        let d = encode_digits(&p, 1).unwrap();
        assert_eq!(73, d.len());
        assert_eq!("0000012", &d[0..7]);
        assert_eq!("001990", &d[7..13]);
        assert_eq!("0", &d[13..14]);
        assert_eq!("005", &d[20..23]);
        assert_eq!("01", &d[23..25], "店号");
        assert_eq!("07", &d[25..27], "部门");
    }

    #[test]
    fn rejects_zero_price() {
        let p = PluItem { plu_no: 1, unit_price: 0, ..Default::default() };
        assert!(encode_digits(&p, 1).is_err());
    }

    #[test]
    fn frames_match_legacy_bytes() {
        assert_eq!(b"!0U0001A\r\n".to_vec(), plu_query_frame(1));
        assert_eq!(b"!0HA\r\n".to_vec(), trade_clear_frame());
        assert_eq!(b"!0J0007A\r\n".to_vec(), trade_query_frame(7));
        let tables = label_table_frames();
        assert_eq!(4, tables.len());
        let first = String::from_utf8(tables[0].clone()).unwrap();
        assert!(first.starts_with("!0L00A00010002"));
        assert!(first.ends_with("0022 0023".trim()) || first.contains("0023"));
    }

    #[test]
    fn barcode_segment_variants() {
        assert_eq!("B00C00D00E", barcode_segment(""));
        assert_eq!("B6912345678901CDE", barcode_segment(" 6912345678901 "));
        assert_eq!("", parse_barcode("B00C00D00E"));
        assert_eq!("6912345678901", parse_barcode("B6912345678901CDE"));
    }

    #[test]
    fn parses_upload_response() {
        let digits = "0000012".to_string() + &"0".repeat(66);
        let resp = format!("0u0012A{digits}B6912345678901CDE\u{3}");
        let p = parse_plu_response(&resp, 12).expect("应解析");
        assert_eq!(73, p.digits.len());
        assert_eq!("6912345678901", parse_barcode(&p.barcode_segment));
        assert!(parse_plu_response("0u0012Anoplu\u{3}", 12).is_none());
    }

    #[test]
    fn parses_trade_end_marker() {
        assert!(parse_trade_response("0j0003ac\u{3}", 3).is_none());
        assert_eq!(
            Some("2610281230000190012".to_string()),
            parse_trade_response("0j0002a2610281230000190012\u{3}", 2)
        );
    }

    #[test]
    fn trade_time_uses_legacy_month_encoding() {
        // 10 月被秤端编码为 26（0x10+10），11 月为 27
        // [0:10] yyMMddHHmm | [10:14] 店号 0001 | [14:18] PLU 1234 | [18:24] 重量 005000 |
        // [24:30] 单价 001000 | [30:36] 金额 001050 | 其余补 0（总长 54）
        let data = "261026123000011234005000001000001050000000000000000000";
        let r = parse_trade_data(1, 1, data);
        assert_eq!(Some("2026-10-26T12:30:00".to_string()), r.ts);
        assert_eq!(1234, r.plu_no);
        assert_eq!(500, r.weight, "5000 * 0.1g = 500g");
        assert_eq!(100, r.unit_price, "1000 * 0.1分 = 100 分");
        assert_eq!(1050, r.amount);
    }
}
