use serde::{Deserialize, Serialize};

use crate::brand::ScaleBrand;

/// 与秤的传输方式（旧库 `comm_type`：`tcp` / `udp` / `serial`）。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "lowercase")]
pub enum CommType {
    #[default]
    Tcp,
    Udp,
    Serial,
}

impl CommType {
    pub fn id(&self) -> &'static str {
        match self {
            CommType::Tcp => "tcp",
            CommType::Udp => "udp",
            CommType::Serial => "serial",
        }
    }
    pub fn from_id(id: &str) -> CommType {
        match id.to_ascii_lowercase().as_str() {
            "udp" => CommType::Udp,
            "serial" => CommType::Serial,
            _ => CommType::Tcp,
        }
    }
}

/// 一台注册在系统里的秤（与 `scale_device` 表一一对应）。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ScaleDevice {
    pub id: i64,
    pub name: String,
    pub brand: ScaleBrand,
    #[serde(default)]
    pub model: String,
    #[serde(default)]
    pub comm_type: CommType,
    #[serde(default)]
    pub ip: String,
    #[serde(default)]
    pub port: u16,
    #[serde(default = "default_serial_port")]
    pub serial_port: String,
    #[serde(default = "default_baud")]
    pub baud: i32,
    #[serde(default = "default_data_bits")]
    pub data_bits: i32,
    #[serde(default)]
    pub parity: i32,
    #[serde(default = "default_stop_bits")]
    pub stop_bits: i32,
    #[serde(default = "default_connect_timeout")]
    pub connect_timeout: i32,
    #[serde(default = "default_read_timeout")]
    pub read_timeout: i32,
    #[serde(default = "default_retries")]
    pub retries: i32,
    #[serde(default)]
    pub group_id: i64,
    #[serde(default = "default_enabled")]
    pub enabled: bool,
    #[serde(default)]
    pub note: String,
}

fn default_serial_port() -> String {
    "COM1".into()
}
fn default_baud() -> i32 {
    9600
}
fn default_data_bits() -> i32 {
    8
}
fn default_stop_bits() -> i32 {
    1
}
fn default_connect_timeout() -> i32 {
    3000
}
fn default_read_timeout() -> i32 {
    2000
}
fn default_retries() -> i32 {
    3
}
fn default_enabled() -> bool {
    true
}

impl ScaleDevice {
    /// 实际通讯端口：旧数据里端口还是占位 1111 时按品牌默认口归一化。
    pub fn effective_port(&self) -> u16 {
        if self.port == 0 {
            self.brand.default_port()
        } else if self.port == 1111 && self.brand.default_port() != 1111 {
            self.brand.default_port()
        } else {
            self.port
        }
    }
}

impl Default for ScaleDevice {
    fn default() -> Self {
        ScaleDevice {
            id: 0,
            name: String::new(),
            brand: ScaleBrand::Generic,
            model: String::new(),
            comm_type: CommType::Tcp,
            ip: String::new(),
            port: 0,
            serial_port: default_serial_port(),
            baud: default_baud(),
            data_bits: default_data_bits(),
            parity: 0,
            stop_bits: default_stop_bits(),
            connect_timeout: default_connect_timeout(),
            read_timeout: default_read_timeout(),
            retries: default_retries(),
            group_id: 0,
            enabled: true,
            note: String::new(),
        }
    }
}

/// 商品（PLU）一条文字行（品名/成分/特殊信息）。
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct PluTextLine {
    #[serde(default)]
    pub font_no: i32,
    #[serde(default)]
    pub text: String,
}

/// 单体商品（PLU）。字段与旧 `PluItem` / `plu` 表对齐，金额一律整数分。
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PluItem {
    #[serde(default)]
    pub id: i64,
    pub plu_no: i32,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub name_en: String,
    /// 0 = 计重, 1 = 计件
    #[serde(default)]
    pub weight_flag: i32,
    /// 计价单位（0 kg / 1 g / 2 lb / 3 500g / 4 PCS）
    #[serde(default)]
    pub unit: i32,
    #[serde(default = "default_main_group")]
    pub main_group: i32,
    /// 单价（整数分）
    #[serde(default)]
    pub unit_price: i64,
    #[serde(default)]
    pub member_price: i64,
    #[serde(default)]
    pub special_price: i64,
    #[serde(default)]
    pub cost: i64,
    #[serde(default)]
    pub tare: i32,
    #[serde(default)]
    pub qty: i32,
    #[serde(default)]
    pub barcode_type: i32,
    #[serde(default)]
    pub barcode_format: i32,
    #[serde(default)]
    pub flag_data: String,
    #[serde(default)]
    pub bar_right_data_type: i32,
    #[serde(default)]
    pub ean_code: String,
    #[serde(default)]
    pub multi_barcode: String,
    #[serde(default)]
    pub used_by_date: i32,
    /// 0 天 / 1 月 / 2 小时
    #[serde(default)]
    pub shelf_life_unit: i32,
    #[serde(default)]
    pub sell_by_date: i32,
    #[serde(default)]
    pub packed_date: i32,
    #[serde(default)]
    pub allow_markdown: bool,
    #[serde(default)]
    pub allow_discount: bool,
    #[serde(default)]
    pub tare_price_flag: bool,
    #[serde(default)]
    pub extra_text_no: i32,
    #[serde(default)]
    pub packed_date_print_flag: bool,
    #[serde(default)]
    pub packed_date_unit: i32,
    #[serde(default)]
    pub print_packed_date: bool,
    #[serde(default)]
    pub shelf_life_print_flag: bool,
    #[serde(default)]
    pub print_shelf_life_date: bool,
    #[serde(default)]
    pub label1_format: i32,
    #[serde(default)]
    pub label2_format: i32,
    #[serde(default)]
    pub place_no: i32,
    #[serde(default)]
    pub tax_rate_no: i32,
    #[serde(default)]
    pub commodity_lines: Vec<PluTextLine>,
    #[serde(default)]
    pub ingredient_lines: Vec<PluTextLine>,
    #[serde(default)]
    pub special_msg_lines: Vec<PluTextLine>,
    #[serde(default)]
    pub label_template_id: Option<i64>,
    #[serde(default)]
    pub hot_key: i32,
    #[serde(default = "default_enabled")]
    pub enabled: bool,
    #[serde(default)]
    pub updated_at: i64,
}

fn default_main_group() -> i32 {
    997
}

impl PluItem {
    pub fn display_name(&self) -> &str {
        if self.name.trim().is_empty() {
            &self.name_en
        } else {
            &self.name
        }
    }

    /// 保质期换算为天（月×30、小时÷24 向上取整至少 1；0 保持 0）——与旧实现一致。
    pub fn effective_shelf_life_days(&self) -> i32 {
        if self.used_by_date <= 0 {
            return 0;
        }
        match self.shelf_life_unit {
            1 => self.used_by_date * 30,
            2 => (self.used_by_date + 23) / 24,
            _ => self.used_by_date,
        }
    }
}

/// 本地缓存的交易流水一条（`trade_log_local`）。
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TradeRecord {
    #[serde(default)]
    pub id: i64,
    pub device_id: i64,
    #[serde(default)]
    pub record_no: i64,
    /// ISO 时间（`YYYY-MM-DDTHH:MM:SS`）；秤端未校时可能为空
    #[serde(default)]
    pub ts: Option<String>,
    #[serde(default)]
    pub plu_no: i32,
    #[serde(default)]
    pub plu_name: String,
    /// 重量（克）
    #[serde(default)]
    pub weight: i32,
    /// 单价（分）
    #[serde(default)]
    pub unit_price: i64,
    /// 金额（分）
    #[serde(default)]
    pub amount: i64,
    #[serde(default)]
    pub operator: String,
}

/// 批量操作单条失败。
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BatchError {
    pub device_id: i64,
    pub plu_no: Option<i32>,
    pub message: String,
}

/// 批量操作结果。
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BatchResult {
    pub total: usize,
    pub success: usize,
    pub failed: usize,
    pub errors: Vec<BatchError>,
}

impl BatchResult {
    pub fn ok(&self) -> bool {
        self.failed == 0 && self.success == self.total && self.total > 0
    }
}

/// 设备在线检测结果。
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ScaleStatus {
    pub online: bool,
    #[serde(default)]
    pub model: String,
    #[serde(default)]
    pub channel: String,
    #[serde(default)]
    pub channel_detail: String,
    #[serde(default)]
    pub version: String,
}

/// 商品类别（`category` 表）。
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct Category {
    pub no: i32,
    pub name: String,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn plu_camel_case_roundtrip() {
        let p = PluItem {
            plu_no: 1,
            name: "苹果".into(),
            unit_price: 1990,
            ..Default::default()
        };
        let v = serde_json::to_value(&p).unwrap();
        assert_eq!(1990, v["unitPrice"]);
        assert_eq!(1, v["pluNo"]);
        let back: PluItem = serde_json::from_value(v).unwrap();
        assert_eq!("苹果", back.name);
    }

    #[test]
    fn shelf_life_conversion() {
        let mut p = PluItem { used_by_date: 2, shelf_life_unit: 1, ..Default::default() };
        assert_eq!(60, p.effective_shelf_life_days());
        p.shelf_life_unit = 2;
        p.used_by_date = 25;
        assert_eq!(2, p.effective_shelf_life_days());
        p.used_by_date = 0;
        assert_eq!(0, p.effective_shelf_life_days());
    }

    #[test]
    fn effective_port_normalizes_legacy_placeholder() {
        let mut d = ScaleDevice { brand: ScaleBrand::Dahua, port: 1111, ..Default::default() };
        assert_eq!(4001, d.effective_port());
        d.port = 4100;
        assert_eq!(4100, d.effective_port());
    }
}
