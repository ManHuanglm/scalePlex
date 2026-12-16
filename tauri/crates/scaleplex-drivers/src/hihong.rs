//! 辉宏 HIHONG HL 系列 UDP 驱动（移植自 Kotlin `HiHongUdpDriver` / `HiHongProtocol` /
//! `HiHongPluEncoder`）。
//!
//! 帧：`STX(0x02) + op + len(2 LE, op+body) + body + checksum(二补码低字节) + ETX(0x03)`。
//! 命令字与记录布局按行业通用设计（Kotlin 注释标注「待实体秤抓包校准」），这里保持一致。

use async_trait::async_trait;
use scaleplex_core::{
    BatchError, BatchResult, PluItem, ScaleBrand, ScaleDevice, ScaleStatus, TradeRecord,
};

use crate::net::udp_request;
use crate::{DriverError, ScaleDriver};

pub const OP_DOWNLOAD_PLU: u8 = 0x11;
pub const OP_DELETE_PLU: u8 = 0x12;
pub const OP_DELETE_ALL_PLU: u8 = 0x13;
pub const OP_SYNC_TIME: u8 = 0x14;
pub const OP_READ_STATUS: u8 = 0x15;
pub const OP_DOWNLOAD_LABEL: u8 = 0x16;
pub const OP_READ_TRADE: u8 = 0x17;
pub const OP_CLEAR_TRADE: u8 = 0x18;

pub const STX: u8 = 0x02;
pub const ETX: u8 = 0x03;
pub const ACK_OK: u8 = 0x06;
pub const ACK_NAK: u8 = 0x15;

const READ_TIMEOUT_MS: u64 = 2000;
const RETRIES: u32 = 3;

/// 应答解析结果。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Ack {
    Ok,
    Err(u8),
    NoReply,
}

/// 组帧：STX + op + len(2 LE) + body + checksum + ETX。
pub fn frame(op: u8, body: &[u8]) -> Vec<u8> {
    let len: u16 = (body.len() as u16) + 1;
    let mut out = Vec::with_capacity(body.len() + 7);
    out.push(STX);
    out.push(op);
    out.push((len & 0xFF) as u8);
    out.push(((len >> 8) & 0xFF) as u8);
    out.extend_from_slice(body);
    let mut sum: u32 = op as u32 + (len & 0xFF) as u32 + ((len >> 8) & 0xFF) as u32;
    for b in body {
        sum += *b as u32;
    }
    out.push((((!sum) + 1) & 0xFF) as u8);
    out.push(ETX);
    out
}

/// 解析应答：状态字节 ACK→Ok，NAK→Err，无数据→NoReply。
pub fn parse_ack(reply: Option<&[u8]>) -> Ack {
    let Some(r) = reply else {
        return Ack::NoReply;
    };
    if r.len() < 2 {
        return Ack::NoReply;
    }
    match r[1] {
        ACK_OK => Ack::Ok,
        _ => Ack::Err(r[1]),
    }
}

/// 辉宏 PLU 二进制记录编码：
/// `pluNo(4 LE) | flags(1, bit0=计件) | unitPrice(4 LE 分) | mainGroup(2 LE) |
///  label1Format(1) | tare(2 LE) | eanCode(定长13 ASCII) | 品名(len 1 + GBK)`。
pub fn encode_plu(plu: &PluItem) -> Vec<u8> {
    const MAX_NAME_BYTES: usize = 40;
    const EAN_FIELD_BYTES: usize = 13;
    let mut out = Vec::new();
    out.extend_from_slice(&plu.plu_no.to_le_bytes());
    out.push((plu.weight_flag & 0x01) as u8);
    let price = plu.unit_price.clamp(0, i32::MAX as i64) as i32;
    out.extend_from_slice(&price.to_le_bytes());
    out.extend_from_slice(&(plu.main_group as i16).to_le_bytes());
    out.push((plu.label1_format & 0xFF) as u8);
    out.extend_from_slice(&(plu.tare as i16).to_le_bytes());
    let mut ean = [0u8; EAN_FIELD_BYTES];
    let raw_ean = plu.ean_code.as_bytes();
    for (i, b) in raw_ean.iter().take(EAN_FIELD_BYTES).enumerate() {
        ean[i] = *b;
    }
    out.extend_from_slice(&ean);
    let name_src = if plu.name.trim().is_empty() {
        &plu.name_en
    } else {
        &plu.name
    };
    let gbk = encoding_rs::GBK.encode(name_src).0;
    let n = gbk.len().min(MAX_NAME_BYTES);
    out.push(n as u8);
    out.extend_from_slice(&gbk[..n]);
    out
}

pub struct HiHongDriver;

impl HiHongDriver {
    async fn request(
        &self,
        device: &ScaleDevice,
        op: u8,
        body: &[u8],
    ) -> Result<Vec<u8>, DriverError> {
        let f = frame(op, body);
        let port = device.effective_port();
        match udp_request(&device.ip, port, &f, READ_TIMEOUT_MS, RETRIES).await {
            Some(r) => Ok(r),
            None => Err(DriverError::Timeout(format!(
                "命令 0x{op:02x} 无应答（UDP {ip}:{port}）",
                ip = device.ip
            ))),
        }
    }

    async fn require_ack(
        &self,
        device: &ScaleDevice,
        op: u8,
        body: &[u8],
        plu_no: Option<i32>,
    ) -> Result<(), DriverError> {
        let reply = udp_request(
            &device.ip,
            device.effective_port(),
            &frame(op, body),
            READ_TIMEOUT_MS,
            RETRIES,
        )
        .await;
        let desc = match plu_no {
            Some(no) => format!("Command 0x{op:02x} (PLU {no})"),
            None => format!("Command 0x{op:02x}"),
        };
        match parse_ack(reply.as_deref()) {
            Ack::Ok => Ok(()),
            Ack::Err(code) => Err(DriverError::Protocol(format!(
                "{desc} failed (NAK 0x{code:02x})"
            ))),
            Ack::NoReply => Err(DriverError::Timeout(format!("{desc} got no ACK"))),
        }
    }
}

#[async_trait]
impl ScaleDriver for HiHongDriver {
    fn brand(&self) -> ScaleBrand {
        ScaleBrand::Hihong
    }

    async fn status(&self, device: &ScaleDevice) -> Result<ScaleStatus, DriverError> {
        let reply = udp_request(
            &device.ip,
            device.effective_port(),
            &frame(OP_READ_STATUS, &[]),
            READ_TIMEOUT_MS,
            RETRIES,
        )
        .await;
        let ok = parse_ack(reply.as_deref()) == Ack::Ok;
        Ok(ScaleStatus {
            online: ok,
            model: device.model.clone(),
            channel: if ok {
                format!("UDP:{}", device.effective_port())
            } else {
                String::new()
            },
            channel_detail: "READ_STATUS 帧 ACK".into(),
            version: String::new(),
        })
    }

    async fn download_batch(
        &self,
        device: &ScaleDevice,
        plus: &[PluItem],
    ) -> Result<BatchResult, DriverError> {
        let mut success = 0usize;
        let mut errors = Vec::new();
        for plu in plus {
            let body = encode_plu(plu);
            let reply = udp_request(
                &device.ip,
                device.effective_port(),
                &frame(OP_DOWNLOAD_PLU, &body),
                READ_TIMEOUT_MS,
                RETRIES,
            )
            .await;
            match parse_ack(reply.as_deref()) {
                Ack::Ok => success += 1,
                ack => errors.push(BatchError {
                    device_id: device.id,
                    plu_no: Some(plu.plu_no),
                    message: ack_message(&ack),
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

    async fn upload_plu(&self, _device: &ScaleDevice) -> Result<Vec<PluItem>, DriverError> {
        Err(DriverError::Unsupported(
            "辉宏 uploadPlu 未实现（协议待实体秤联调校准）".into(),
        ))
    }

    async fn read_trade_log(&self, device: &ScaleDevice) -> Result<Vec<TradeRecord>, DriverError> {
        // 流水记录解析待实体秤联调校准；先发送读命令确认通道
        let _ = self.request(device, OP_READ_TRADE, &[]).await;
        Ok(Vec::new())
    }

    async fn sync_time(&self, device: &ScaleDevice) -> Result<(), DriverError> {
        let body = chrono::Local::now().format("%y%m%d%H%M%S").to_string();
        self.require_ack(device, OP_SYNC_TIME, body.as_bytes(), None)
            .await
    }
}

fn ack_message(ack: &Ack) -> String {
    match ack {
        Ack::Err(code) => format!("NAK 0x{code:02x}"),
        Ack::NoReply => "No ACK".into(),
        Ack::Ok => "ok".into(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn frame_layout_and_checksum() {
        let f = frame(OP_READ_STATUS, &[]);
        assert_eq!(vec![0x02, 0x15, 0x01, 0x00, 0xEA, 0x03], f);
        // checksum = (~(0x15 + 0x01 + 0x00) + 1) & 0xFF
        let sum: u32 = 0x15 + 0x01;
        assert_eq!((((!sum) + 1) & 0xFF) as u8, f[4]);
    }

    #[test]
    fn ack_parse() {
        assert_eq!(Ack::Ok, parse_ack(Some(&[0x06, 0x06])));
        assert_eq!(Ack::Err(0x15), parse_ack(Some(&[0x06, 0x15])));
        assert_eq!(Ack::NoReply, parse_ack(None));
        assert_eq!(Ack::NoReply, parse_ack(Some(&[0x06])));
    }

    #[test]
    fn plu_record_layout() {
        let plu = PluItem {
            plu_no: 7,
            name: "苹果".into(),
            weight_flag: 1,
            unit_price: 1500,
            main_group: 2,
            label1_format: 1,
            tare: 3,
            ean_code: "1234567890123".into(),
            ..Default::default()
        };
        let b = encode_plu(&plu);
        assert_eq!(0x07, b[0]);
        assert_eq!(1, b[4]);
        assert_eq!(1500i32.to_le_bytes(), &b[5..9]);
        assert_eq!(2i16.to_le_bytes(), &b[9..11]);
        assert_eq!(1, b[11]);
        assert_eq!(3i16.to_le_bytes(), &b[12..14]);
        assert_eq!(b"1234567890123", &b[14..27]);
        // 品名长度 = GBK 字节数
        let gbk = encoding_rs::GBK.encode("苹果").0;
        assert_eq!(gbk.len() as u8, b[27]);
    }
}
