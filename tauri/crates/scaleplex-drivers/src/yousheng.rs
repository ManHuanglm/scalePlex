//! 友声 YouSheng 条码秤驱动 —— **原生 TXT 协议**（零 DLL 依赖，TCP 默认 33581）。
//!
//! 逐项移植自 Kotlin `YouShengDriver` / `YouShengTxtProtocol` / `YouShengTxtSession`
//! （2026-11-30 真机抓包标定）：
//! - 帧：TAB 分隔字段，命令帧以 `TAB CRLF` 结尾，数据行以 CRLF 结尾；
//! - 数值是 `<整数>,<小数位数>`（`555,2` = 5.55，`25,3` = 0.025kg），**逗号后不是小数部分**；
//! - 下发/删除/校时协议**无 ACK**，所以每次写后都回读校验（真实握手，不再假成功）；
//! - 字符集由握手 `INA` 声明（UTF-8 / GBK），逐行容错解码兼容秤内历史 GBK 数据；
//! - 固件只允许单连接，每次操作新建短连接、用完即关。

use async_trait::async_trait;
use chrono::{Datelike, Local, NaiveDateTime, Timelike};
use scaleplex_core::{
    BatchError, BatchResult, PluItem, ScaleBrand, ScaleDevice, ScaleStatus, TradeRecord,
};
use std::time::{Duration, Instant};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

use crate::{DriverError, ScaleDriver};

// ---------------------------------------------------------------------------
// 协议常量 / 帧构造
// ---------------------------------------------------------------------------

const UPL: &str = "UPL";
const DWL: &str = "DWL";
const CLR: &str = "CLR";
const END: &str = "END";
const INF: &str = "INF";
const TIM: &str = "TIM";
const PLU: &str = "PLU";
const REP: &str = "REP";

const UNIT_WEIGH: i32 = 1;
const UNIT_COUNT: i32 = 0;

/// 握手超时。
const HANDSHAKE_TIMEOUT_MS: u64 = 5000;
/// 单条查询超时。
const READ_TIMEOUT_MS: u64 = 8000;
/// PLU / 流水批量读取超时。
const BULK_TIMEOUT_MS: u64 = 60_000;
/// 回读校验用的大批量阈值（≥ 24 条走一次全量读取）。
const BULK_VERIFY_THRESHOLD: usize = 24;
/// 校时成功容差（秒）。
const TIME_TOLERANCE_SEC: i64 = 120;

/// 命令帧：字段 TAB 连接，以 `TAB CRLF` 结尾。
pub fn frame(fields: &[&str]) -> String {
    let mut s = fields.join("\t");
    s.push_str("\t\r\n");
    s
}

/// 数据行：字段 TAB 连接，仅 CRLF 结尾。
pub fn data_line(fields: &[String]) -> String {
    let mut s = fields.join("\t");
    s.push_str("\r\n");
    s
}

pub fn end_frame(kind: &str) -> String {
    frame(&[END, kind])
}

// ---------------------------------------------------------------------------
// 文本解码（UTF-8 / GBK 容错）
// ---------------------------------------------------------------------------

/// 统计 UTF-8 非法字节数（非法序列只记 1，避免一处断裂触发整行回退）。
pub fn invalid_utf8_bytes(bytes: &[u8]) -> usize {
    let mut i = 0;
    let mut bad = 0;
    while i < bytes.len() {
        let b = bytes[i];
        if b < 0x80 {
            i += 1;
            continue;
        }
        let need: i32 = if b & 0xE0 == 0xC0 {
            1
        } else if b & 0xF0 == 0xE0 {
            2
        } else if b & 0xF8 == 0xF0 {
            3
        } else {
            -1
        };
        if need < 0 {
            bad += 1;
            i += 1;
            continue;
        }
        let need = need as usize;
        let mut ok = i + need < bytes.len();
        if ok {
            for k in 1..=need {
                if bytes[i + k] & 0xC0 != 0x80 {
                    ok = false;
                    break;
                }
            }
        }
        if ok {
            i += need + 1;
        } else {
            bad += 1;
            i += 1;
        }
    }
    bad
}

fn decode_gbk(bytes: &[u8]) -> String {
    encoding_rs::GBK.decode(bytes).0.into_owned()
}

/// 单行字节 → 字符串，按行容错解码（见 Kotlin 注释：UTF-8 优先，非法占比高退 GBK）。
pub fn decode_line(bytes: &[u8], declared_utf8: bool) -> String {
    if !declared_utf8 {
        return decode_gbk(bytes);
    }
    let bad = invalid_utf8_bytes(bytes);
    if bad == 0 {
        return String::from_utf8_lossy(bytes).into_owned();
    }
    let non_ascii = bytes.iter().filter(|&&b| b >= 0x80).count();
    if bad * 5 <= non_ascii {
        return String::from_utf8_lossy(bytes).into_owned();
    }
    let gbk = decode_gbk(bytes);
    if gbk.contains('\u{FFFD}') {
        String::from_utf8_lossy(bytes).into_owned()
    } else {
        gbk
    }
}

// ---------------------------------------------------------------------------
// 数值
// ---------------------------------------------------------------------------

/// 解析 `<整数>,<小数位数>` → f64（无逗号按普通整数）。
pub fn parse_scaled(raw: &str) -> f64 {
    let s = raw.trim();
    if s.is_empty() {
        return 0.0;
    }
    match s.rfind(',') {
        None => s.parse::<f64>().unwrap_or(0.0),
        Some(i) => {
            let int_part = s[..i].trim();
            let int_part = if int_part.is_empty() { "0" } else { int_part };
            let digits: i32 = s[i + 1..].trim().parse().unwrap_or(0);
            let base: f64 = int_part.parse().unwrap_or(0.0);
            if digits <= 0 {
                base
            } else {
                base / 10f64.powi(digits)
            }
        }
    }
}

pub fn decimals_of(raw: &str) -> i32 {
    match raw.rfind(',') {
        None => 0,
        Some(i) => raw[i + 1..].trim().parse().unwrap_or(0),
    }
}

/// 金额（分）→ 协议值：0 写 `0,0`，其余 `<分>,2`。
pub fn money(minor: i64) -> String {
    if minor == 0 {
        "0,0".into()
    } else {
        format!("{minor},2")
    }
}

/// 克 → 千克协议值：`25` 克 → `25,3` = 0.025kg；0 写 `0,0`。
pub fn grams(g: i32) -> String {
    if g == 0 {
        "0,0".into()
    } else {
        format!("{g},3")
    }
}

/// 协议值 → 分。
pub fn to_minor(raw: &str) -> i64 {
    (parse_scaled(raw) * 100.0).round() as i64
}

// ---------------------------------------------------------------------------
// PLU 编解码
// ---------------------------------------------------------------------------

/// [PluItem] → `PLU` 数据行（63 字段，与真机下发帧逐字段对齐）。
pub fn encode_plu(plu: &PluItem) -> String {
    let mut f: Vec<String> = Vec::with_capacity(63);
    f.push(PLU.into());
    f.push(plu.plu_no.to_string());
    f.push("0".into()); // Remark
    f.push(plu.ean_code.trim().to_string()); // Index（条码）
    f.push(if plu.weight_flag == 1 {
        UNIT_COUNT.to_string()
    } else {
        UNIT_WEIGH.to_string()
    });
    f.push(money(plu.unit_price));
    f.push(money(plu.cost));
    f.push(grams(plu.tare));
    f.push("1".into()); // Label1
    for _ in 0..5 {
        f.push("0".into()); // BarT1 BarF1 Label2 BarT2 BarF2
    }
    f.push(plu.main_group.to_string()); // Class
    f.push(plu.name.clone()); // Text1
    for _ in 0..7 {
        f.push(String::new()); // Text2..Text8
    }
    f.push("1".into()); // PS_SD
    for _ in 0..4 {
        f.push("0".into()); // PS_ST PS_PD PS_PT PS_UD
    }
    for _ in 0..5 {
        f.push("0".into()); // PC_SD..PC_UD
    }
    f.push("0".into()); // DF_D
    f.push("0".into()); // DF_U
    f.push("0,0".into()); // DF_DN
    f.push("0,0".into()); // DF_UN
    for _ in 0..4 {
        f.push("0".into()); // Sort
        f.push("0".into()); // Day
        f.push("0,0".into()); // Dn
        f.push("0,0".into()); // Up
        f.push("0,0".into()); // Num
    }
    f.push("0".into()); // TaxSort
    f.push("0".into()); // TaxData
    for _ in 0..4 {
        f.push("0".into()); // SspValue[4]
    }
    debug_assert_eq!(63, f.len());
    data_line(&f)
}

/// `PLU` 数据行 → [PluItem]；非 PLU 行返回 None。
pub fn parse_plu(line: &str) -> Option<PluItem> {
    if !line.starts_with("PLU\t") {
        return None;
    }
    let f: Vec<&str> = line.split('\t').collect();
    if f.len() < 23 {
        return None;
    }
    let id: i32 = f[1].trim().parse().ok()?;
    let unit: i32 = f[4].trim().parse().unwrap_or(UNIT_WEIGH);
    // 商品编码位置因固件而异：Index 优先，Remark（整型）兜底
    let mut index = f[3].trim().to_string();
    if index.is_empty() {
        let remark = f[2].trim();
        if remark != "0" {
            index = remark.to_string();
        }
    }
    Some(PluItem {
        plu_no: id,
        name: f[15].to_string(),
        ean_code: index,
        weight_flag: if unit == UNIT_COUNT { 1 } else { 0 },
        main_group: f[14].trim().parse().unwrap_or(0),
        unit_price: to_minor(f[5]),
        cost: to_minor(f[6]),
        tare: (parse_scaled(f[7]) * 1000.0).round() as i32,
        ..Default::default()
    })
}

// ---------------------------------------------------------------------------
// 握手信息
// ---------------------------------------------------------------------------

/// 握手读到的设备信息。
#[derive(Debug, Clone, Default)]
pub struct YsInfo {
    pub model: String,
    pub firmware: String,
    pub charset: String,
    pub shop_name: String,
    pub machine_name: String,
    pub machine_no: String,
    pub serial: String,
    pub max_plu: i32,
    pub max_report: i32,
}

impl YsInfo {
    /// 声明 UTF-8 用 UTF-8，其余（老机型）按 GBK。
    pub fn declared_utf8(&self) -> bool {
        self.charset.to_uppercase().contains("UTF")
    }
}

pub fn parse_info(lines: &[String]) -> YsInfo {
    let mut info = YsInfo::default();
    for line in lines {
        let f: Vec<&str> = line.split('\t').collect();
        match f.first().copied() {
            Some("INA") => {
                info.charset = f.get(2).map(|s| s.trim().to_string()).unwrap_or_default();
                info.max_plu = f.get(4).and_then(|s| s.trim().parse().ok()).unwrap_or(0);
                info.max_report = f.get(5).and_then(|s| s.trim().parse().ok()).unwrap_or(0);
            }
            Some("INM") => {
                info.serial = f.get(1).map(|s| s.trim().to_string()).unwrap_or_default();
                info.machine_no = f.get(3).map(|s| s.trim().to_string()).unwrap_or_default();
            }
            Some(INF) => {
                info.shop_name = f.get(1).map(|s| s.trim().to_string()).unwrap_or_default();
                info.machine_name = f.get(2).map(|s| s.trim().to_string()).unwrap_or_default();
                let mn = f.get(3).map(|s| s.trim().to_string()).unwrap_or_default();
                if !mn.is_empty() {
                    info.machine_no = mn;
                }
                info.model = f.get(4).map(|s| s.trim().to_string()).unwrap_or_default();
            }
            _ => {}
        }
    }
    info
}

// ---------------------------------------------------------------------------
// 时间
// ---------------------------------------------------------------------------

/// `TIM` 行 → (年, 月, 日, 时, 分, 秒)。
pub fn parse_time(line: &str) -> Option<[i32; 6]> {
    let f: Vec<&str> = line.split('\t').collect();
    if f.first() != Some(&TIM) || f.len() < 7 {
        return None;
    }
    let mut out = [0i32; 6];
    for i in 0..6 {
        out[i] = f[i + 1].trim().parse().ok()?;
    }
    out[0] += 2000;
    Some(out)
}

/// 当前时间 → `TIM` 数据行（两位年份，**必须以制表符结尾**）。
pub fn encode_time(now: &NaiveDateTime) -> String {
    let yy = format!("{:02}", now.year() % 100);
    let mm = format!("{:02}", now.month());
    let dd = format!("{:02}", now.day());
    let hh = format!("{:02}", now.hour());
    let mi = format!("{:02}", now.minute());
    let ss = format!("{:02}", now.second());
    frame(&[TIM, &yy, &mm, &dd, &hh, &mi, &ss])
}

// ---------------------------------------------------------------------------
// 流水
// ---------------------------------------------------------------------------

/// `REP`（头）+ `RES`（明细）成对行 → [TradeRecord] 列表。
pub fn parse_trade_records(device_id: i64, lines: &[String]) -> Vec<TradeRecord> {
    let mut out = Vec::new();
    let mut head: Option<Vec<&str>> = None;
    for line in lines {
        let f: Vec<&str> = line.split('\t').collect();
        match f.first().copied() {
            Some(REP) => head = Some(f),
            Some("RES") => {
                if let Some(h) = head.take() {
                    out.push(build_trade(device_id, &h, &f));
                }
            }
            _ => {}
        }
    }
    out
}

fn build_trade(device_id: i64, h: &[&str], r: &[&str]) -> TradeRecord {
    let iv = |f: &[&str], i: usize, def: i32| -> i32 {
        f.get(i).and_then(|s| s.trim().parse::<i32>().ok()).unwrap_or(def)
    };
    let yy = iv(h, 1, 0);
    let mo = iv(h, 2, 1);
    let dd = iv(h, 3, 1);
    let hh = iv(h, 4, 0);
    let mi = iv(h, 5, 0);
    let ss = iv(h, 6, 0);
    let count_raw = r.get(7).copied().unwrap_or("");
    let weight_grams = if decimals_of(count_raw) >= 3 {
        (parse_scaled(count_raw) * 1000.0).round() as i32
    } else {
        0
    };
    let ts = chrono::NaiveDate::from_ymd_opt(2000 + yy, mo.max(1) as u32, dd.max(1) as u32)
        .and_then(|d| d.and_hms_opt(hh.max(0) as u32, mi.max(0) as u32, ss.max(0) as u32))
        .map(|t| t.format("%Y-%m-%dT%H:%M:%S").to_string());
    TradeRecord {
        device_id,
        record_no: h
            .get(7)
            .and_then(|s| s.trim().parse::<i64>().ok())
            .unwrap_or(0),
        ts,
        plu_no: iv(r, 3, 0),
        plu_name: r.get(17).map(|s| s.trim().to_string()).unwrap_or_default(),
        weight: weight_grams,
        unit_price: to_minor(r.get(15).copied().unwrap_or("")),
        amount: to_minor(r.get(2).copied().unwrap_or("")),
        operator: h.get(8).map(|s| s.trim().to_string()).unwrap_or_default(),
        ..Default::default()
    }
}

// ---------------------------------------------------------------------------
// 会话
// ---------------------------------------------------------------------------

fn index_of(hay: &[u8], needle: &[u8]) -> Option<usize> {
    if needle.is_empty() || hay.len() < needle.len() {
        return None;
    }
    hay.windows(needle.len()).position(|w| w == needle)
}

fn split_crlf(block: &[u8]) -> Vec<Vec<u8>> {
    let mut out = Vec::new();
    let mut start = 0;
    let mut i = 0;
    while i + 1 < block.len() {
        if block[i] == b'\r' && block[i + 1] == b'\n' {
            if i > start {
                out.push(block[start..i].to_vec());
            }
            i += 2;
            start = i;
        } else {
            i += 1;
        }
    }
    if start < block.len() {
        out.push(block[start..].to_vec());
    }
    out
}

/// 一次性 TCP 会话（握手 + 操作）。
pub struct YsSession {
    stream: TcpStream,
    pending: Vec<u8>,
    pub info: YsInfo,
    tmp: [u8; 16 * 1024],
}

impl YsSession {
    /// 建连 + `UPL INF` 握手。
    pub async fn open(host: &str, port: u16) -> Result<Self, DriverError> {
        let stream = tokio::time::timeout(
            Duration::from_millis(3000),
            TcpStream::connect((host, port)),
        )
        .await
        .map_err(|_| DriverError::Connect(format!("连接 {host}:{port} 超时")))?
        .map_err(|e| DriverError::Connect(format!("连接 {host}:{port} 失败：{e}")))?;
        let _ = stream.set_nodelay(true);
        let mut s = YsSession {
            stream,
            pending: Vec::new(),
            info: YsInfo::default(),
            tmp: [0u8; 16 * 1024],
        };
        s.send(&frame(&[UPL, INF])).await?;
        let block = s.read_block("END\tINF\t\r\n", HANDSHAKE_TIMEOUT_MS).await?;
        s.info = parse_info(&s.decode_lines(&block));
        s.send(&end_frame(INF)).await?;
        Ok(s)
    }

    fn charset_send(&self, text: &str) -> Vec<u8> {
        if self.info.declared_utf8() || self.info.charset.is_empty() {
            text.as_bytes().to_vec()
        } else {
            encoding_rs::GBK.encode(text).0.into_owned()
        }
    }

    fn decode_lines(&self, block: &[u8]) -> Vec<String> {
        let utf8 = self.info.declared_utf8();
        split_crlf(block)
            .iter()
            .map(|line| decode_line(line, utf8))
            .filter(|s| !s.trim().is_empty())
            .collect()
    }

    async fn send(&mut self, text: &str) -> Result<(), DriverError> {
        let bytes = self.charset_send(text);
        self.stream
            .write_all(&bytes)
            .await
            .map_err(|e| DriverError::Io(e.to_string()))?;
        self.stream
            .flush()
            .await
            .map_err(|e| DriverError::Io(e.to_string()))?;
        Ok(())
    }

    /// 读到 `marker` 为止（返回包含 marker 的整块字节）。
    async fn read_block(&mut self, marker: &str, timeout_ms: u64) -> Result<Vec<u8>, DriverError> {
        let mark = marker.as_bytes();
        let deadline = Instant::now() + Duration::from_millis(timeout_ms);
        loop {
            if let Some(idx) = index_of(&self.pending, mark) {
                let end = idx + mark.len();
                let block = self.pending[..end].to_vec();
                self.pending.drain(..end);
                return Ok(block);
            }
            if Instant::now() >= deadline {
                return Err(DriverError::Timeout(format!(
                    "友声秤未在 {timeout_ms}ms 内应答 {marker:?}（已收 {} 字节）",
                    self.pending.len()
                )));
            }
            let remain = deadline.saturating_duration_since(Instant::now());
            let wait = remain.min(Duration::from_millis(500));
            match tokio::time::timeout(wait, self.stream.read(&mut self.tmp)).await {
                Ok(Ok(0)) => {
                    return Err(DriverError::Io("友声秤关闭了连接".into()));
                }
                Ok(Ok(n)) => self.pending.extend_from_slice(&self.tmp[..n]),
                Ok(Err(e)) => return Err(DriverError::Io(e.to_string())),
                Err(_) => { /* 单次等待超时，继续按总 deadline 循环 */ }
            }
        }
    }

    pub async fn read_time(&mut self, timeout_ms: u64) -> Result<Option<[i32; 6]>, DriverError> {
        self.send(&frame(&[UPL, TIM])).await?;
        let block = self.read_block("END\tTIM\t\r\n", timeout_ms).await?;
        self.send(&end_frame(TIM)).await?;
        Ok(self.decode_lines(&block).iter().find_map(|l| parse_time(l)))
    }

    pub async fn write_time(&mut self, now: &NaiveDateTime) -> Result<(), DriverError> {
        self.send(&frame(&[DWL, TIM])).await?;
        self.send(&encode_time(now)).await?;
        self.send(&end_frame(TIM)).await?;
        Ok(())
    }

    /// 回收 PLU：`plu_no = 0` 全量。
    pub async fn read_plus(
        &mut self,
        plu_no: i32,
        timeout_ms: u64,
    ) -> Result<Vec<PluItem>, DriverError> {
        self.send(&frame(&[UPL, PLU, &plu_no.to_string()])).await?;
        let block = self.read_block("END\tPLU\t\r\n", timeout_ms).await?;
        self.send(&end_frame(PLU)).await?;
        Ok(self
            .decode_lines(&block)
            .iter()
            .filter_map(|l| parse_plu(l))
            .collect())
    }

    pub async fn write_plus(&mut self, lines: &[String]) -> Result<(), DriverError> {
        if lines.is_empty() {
            return Ok(());
        }
        self.send(&frame(&[DWL, PLU])).await?;
        for line in lines {
            self.send(line).await?;
        }
        self.send(&end_frame(PLU)).await?;
        Ok(())
    }

    pub async fn delete_plu(&mut self, plu_no: i32) -> Result<(), DriverError> {
        self.send(&frame(&[CLR, PLU, &plu_no.to_string()])).await?;
        self.send(&frame(&[CLR, END])).await?;
        Ok(())
    }

    pub async fn read_reports(&mut self, timeout_ms: u64) -> Result<Vec<String>, DriverError> {
        self.send(&frame(&[UPL, REP, "1"])).await?;
        let block = self.read_block("END\tREP\t\r\n", timeout_ms).await?;
        self.send(&end_frame(REP)).await?;
        Ok(self.decode_lines(&block))
    }

    pub async fn clear_reports(&mut self) -> Result<(), DriverError> {
        self.send(&frame(&[CLR, REP, "0"])).await?;
        self.send(&frame(&[CLR, END])).await?;
        Ok(())
    }
}

// ---------------------------------------------------------------------------
// 驱动
// ---------------------------------------------------------------------------

pub struct YouShengDriver;

#[async_trait]
impl ScaleDriver for YouShengDriver {
    fn brand(&self) -> ScaleBrand {
        ScaleBrand::Yousheng
    }

    async fn status(&self, device: &ScaleDevice) -> Result<ScaleStatus, DriverError> {
        let s = YsSession::open(&device.ip, device.effective_port()).await?;
        let info = s.info.clone();
        Ok(ScaleStatus {
            online: true,
            model: if info.model.is_empty() {
                device.model.clone()
            } else {
                info.model.clone()
            },
            channel: format!("TXT:{}", device.effective_port()),
            channel_detail: "原生 TXT 协议 info 握手成功".into(),
            version: info.firmware,
        })
    }

    async fn download_batch(
        &self,
        device: &ScaleDevice,
        plus: &[PluItem],
    ) -> Result<BatchResult, DriverError> {
        if plus.is_empty() {
            return Ok(BatchResult::default());
        }
        let lines: Vec<String> = plus.iter().map(encode_plu).collect();
        // 下发（协议无 ACK）
        let s = YsSession::open(&device.ip, device.effective_port()).await?;
        let mut s = s;
        s.write_plus(&lines).await?;

        // 回读校验：小批量逐条按货号读回，大批量一次全量读回
        let found: std::collections::HashSet<i32> = if plus.len() >= BULK_VERIFY_THRESHOLD {
            let mut s2 = YsSession::open(&device.ip, device.effective_port()).await?;
            s2.read_plus(0, BULK_TIMEOUT_MS)
                .await?
                .into_iter()
                .map(|p| p.plu_no)
                .collect()
        } else {
            let mut s2 = YsSession::open(&device.ip, device.effective_port()).await?;
            let mut set = std::collections::HashSet::new();
            for p in plus {
                for got in s2.read_plus(p.plu_no, READ_TIMEOUT_MS).await? {
                    set.insert(got.plu_no);
                }
            }
            set
        };
        let missing: Vec<&PluItem> = plus.iter().filter(|p| !found.contains(&p.plu_no)).collect();
        if missing.is_empty() {
            Ok(BatchResult {
                total: plus.len(),
                success: plus.len(),
                failed: 0,
                errors: Vec::new(),
            })
        } else {
            Ok(BatchResult {
                total: plus.len(),
                success: plus.len() - missing.len(),
                failed: missing.len(),
                errors: missing
                    .iter()
                    .map(|p| BatchError {
                        device_id: device.id,
                        plu_no: Some(p.plu_no),
                        message: "秤内回读不到该货号（下发未落库）".into(),
                    })
                    .collect(),
            })
        }
    }

    async fn upload_plu(&self, device: &ScaleDevice) -> Result<Vec<PluItem>, DriverError> {
        let mut s = YsSession::open(&device.ip, device.effective_port()).await?;
        s.read_plus(0, BULK_TIMEOUT_MS).await
    }

    async fn read_trade_log(&self, device: &ScaleDevice) -> Result<Vec<TradeRecord>, DriverError> {
        let mut s = YsSession::open(&device.ip, device.effective_port()).await?;
        let lines = s.read_reports(BULK_TIMEOUT_MS).await?;
        Ok(parse_trade_records(device.id, &lines))
    }

    async fn sync_time(&self, device: &ScaleDevice) -> Result<(), DriverError> {
        let now = Local::now().naive_local();
        let mut s = YsSession::open(&device.ip, device.effective_port()).await?;
        s.write_time(&now).await?;
        let read_back = s
            .read_time(READ_TIMEOUT_MS)
            .await?
            .ok_or_else(|| DriverError::Protocol("校时后回读时间为空".into()))?;
        let scale_time = chrono::NaiveDate::from_ymd_opt(
            read_back[0],
            read_back[1].clamp(1, 12) as u32,
            read_back[2].clamp(1, 31) as u32,
        )
        .and_then(|d| {
            d.and_hms_opt(
                read_back[3].clamp(0, 23) as u32,
                read_back[4].clamp(0, 59) as u32,
                read_back[5].clamp(0, 59) as u32,
            )
        })
        .ok_or_else(|| DriverError::Protocol(format!("校时回读时间非法：{read_back:?}")))?;
        let diff = (scale_time - now).num_seconds().abs();
        if diff > TIME_TOLERANCE_SEC {
            return Err(DriverError::Protocol(format!(
                "校时回读偏差过大：秤端 {scale_time}，本机 {now}"
            )));
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn scaled_numbers() {
        assert!((parse_scaled("555,2") - 5.55).abs() < 1e-9);
        assert!((parse_scaled("25,3") - 0.025).abs() < 1e-9);
        assert!((parse_scaled("1,0") - 1.0).abs() < 1e-9);
        assert_eq!(100, to_minor("100,2"));
        assert_eq!("0,0", money(0));
        assert_eq!("1234,2", money(1234));
        assert_eq!("25,3", grams(25));
        assert_eq!(3, decimals_of("25,3"));
    }

    #[test]
    fn plu_roundtrip_has_63_fields() {
        let p = PluItem {
            plu_no: 12,
            name: "大白菜".into(),
            ean_code: "6901234567890".into(),
            weight_flag: 0,
            main_group: 3,
            unit_price: 1990,
            cost: 1200,
            tare: 5,
            ..Default::default()
        };
        let line = encode_plu(&p);
        assert_eq!(63, line.split('\t').count());
        let back = parse_plu(&line).expect("应能解析");
        assert_eq!(12, back.plu_no);
        assert_eq!("大白菜", back.name);
        assert_eq!("6901234567890", back.ean_code);
        assert_eq!(0, back.weight_flag);
        assert_eq!(3, back.main_group);
        assert_eq!(1990, back.unit_price);
        assert_eq!(1200, back.cost);
        assert_eq!(5, back.tare);
    }

    #[test]
    fn time_parse_and_format() {
        let line = "TIM\t26\t11\t30\t09\t05\t07\t";
        assert_eq!(Some([2026, 11, 30, 9, 5, 7]), parse_time(line));
        let now = chrono::NaiveDate::from_ymd_opt(2026, 12, 16)
            .unwrap()
            .and_hms_opt(8, 30, 5)
            .unwrap();
        assert_eq!("TIM\t26\t12\t16\t08\t30\t05\t\r\n", encode_time(&now));
    }

    #[test]
    fn trade_records_pairing() {
        let lines: Vec<String> = vec![
            "REP\t26\t11\t30\t10\t20\t30\t7\t02\t1".into(),
            "RES\t1\t1234,2\t9\t1\t1\t500,2\t25,3\t1\t0\t0\tA\tB\tC\tD\t500,2\t0\t鲜肉".into(),
        ];
        let rs = parse_trade_records(3, &lines);
        assert_eq!(1, rs.len());
        assert_eq!(3, rs[0].device_id);
        assert_eq!(7, rs[0].record_no);
        assert_eq!(9, rs[0].plu_no);
        assert_eq!(25, rs[0].weight);
        assert_eq!(500, rs[0].unit_price);
        assert_eq!(1234, rs[0].amount);
        assert_eq!("鲜肉", rs[0].plu_name);
        assert_eq!("02", rs[0].operator);
        assert_eq!(Some("2026-11-30T10:20:30".to_string()), rs[0].ts);
    }

    #[test]
    fn info_parse() {
        let lines = vec![
            "INA\t1\tUTF-8\t3\t500\t2000".to_string(),
            "INM\tSN123\t0\tM1".to_string(),
            "INF\t店名\t机名\tM1\tYS-500".to_string(),
        ];
        let info = parse_info(&lines);
        assert!(info.declared_utf8());
        assert_eq!(500, info.max_plu);
        assert_eq!("SN123", info.serial);
        assert_eq!("YS-500", info.model);
    }

    #[test]
    fn utf8_fallback_to_gbk() {
        // GBK 的 "大白菜" = B4 F3 B0 D7 B2 CB
        let gbk = [0xB4u8, 0xF3, 0xB0, 0xD7, 0xB2, 0xCB];
        assert_eq!("大白菜", decode_line(&gbk, true));
        let utf8 = "大白菜".as_bytes();
        assert_eq!("大白菜", decode_line(utf8, true));
    }

    #[tokio::test]
    async fn handshake_and_read_plu_mock() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let port = listener.local_addr().unwrap().port();
        let server = tokio::spawn(async move {
            let (mut s, _) = listener.accept().await.unwrap();
            let mut buf = [0u8; 1024];
            loop {
                let n = s.read(&mut buf).await.unwrap();
                if n == 0 {
                    break;
                }
                let got = String::from_utf8_lossy(&buf[..n]);
                if got.contains("UPL\tINF\t") {
                    let reply = "DWL\tINF\t\r\nINA\t1\tUTF-8\t3\t500\t2000\r\nINF\tSHOP\tM\tM1\tYS-500\r\nEND\tINF\t\r\n";
                    s.write_all(reply.as_bytes()).await.unwrap();
                } else if got.contains("UPL\tPLU\t0\t") {
                    let line = encode_plu(&PluItem {
                        plu_no: 5,
                        name: "香蕉".into(),
                        unit_price: 990,
                        ..Default::default()
                    });
                    let reply = format!("DWL\tPLU\t\r\n{line}END\tPLU\t\r\n");
                    s.write_all(reply.as_bytes()).await.unwrap();
                }
            }
        });
        let mut s = YsSession::open("127.0.0.1", port).await.unwrap();
        assert_eq!("YS-500", s.info.model);
        let items = s.read_plus(0, 3000).await.unwrap();
        assert_eq!(1, items.len());
        assert_eq!(5, items[0].plu_no);
        assert_eq!("香蕉", items[0].name);
        server.abort();
    }
}
