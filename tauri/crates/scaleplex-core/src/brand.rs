use serde::{Deserialize, Serialize};

/// 顶尖（Aclas）已知机型清单（原 Kotlin `DINGTOP_MODELS`）。
pub const DINGTOP_MODELS: &[&str] = &[
    "LS2X/LS3X标签秤",
    "LS2SX自助秤",
    "LH1X吊挂秤",
    "LS6X标签秤",
    "LS5SX自助秤",
    "LS5X有杆标签秤",
    "LS5X无杆标签秤",
    "LP1X标签打印机",
    "LP54标签打印机",
    "TSX触控秤",
    "BS7有线基站",
    "HT4手持终端机",
];

/// 佰伦斯 / 佰仕特机型清单。
pub const BAILUNSI_MODELS: &[&str] = &[
    "TLB150A",
    "TLB150",
    "BRS-LB150A",
    "LF1500TC",
    "TLC700",
    "TBS-6/15",
];

/// 寺冈 DIGI 机型清单。
pub const DIGI_MODELS: &[&str] = &["SM100", "SM101", "SM120", "RM40", "RM50", "RM60"];

/// 托利多（Mettler Toledo）ScaleKey 机型清单。
pub const METTLER_MODELS: &[&str] = &[
    "8442",
    "PC[Apollo]",
    "bCom",
    "bComS",
    "bHigh",
    "bMobile",
    "bPlus",
    "bPro",
    "bTwin",
    "Etica",
    "FreshBase",
    "I15",
    "RL00/RL00+",
];

/// 支持的秤品牌。
///
/// `#[serde(rename_all = "snake_case")]` 保证序列化值与旧库 `scale_device.brand`
/// 一字不差（`mettler_toledo`、`digi` …），新旧版本可共用同一个 SQLite 文件。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ScaleBrand {
    Digi,
    Dahua,
    Yousheng,
    Hihong,
    MettlerToledo,
    Cas,
    Rongta,
    Dingtop,
    Bailunsi,
    Ishida,
    Bizerba,
    Generic,
}

impl ScaleBrand {
    pub const ALL: &'static [ScaleBrand] = &[
        ScaleBrand::Digi,
        ScaleBrand::Dahua,
        ScaleBrand::Yousheng,
        ScaleBrand::Hihong,
        ScaleBrand::MettlerToledo,
        ScaleBrand::Cas,
        ScaleBrand::Rongta,
        ScaleBrand::Dingtop,
        ScaleBrand::Bailunsi,
        ScaleBrand::Ishida,
        ScaleBrand::Bizerba,
        ScaleBrand::Generic,
    ];

    /// 与旧库一致的品牌 id 字符串。
    pub fn id(&self) -> &'static str {
        match self {
            ScaleBrand::Digi => "digi",
            ScaleBrand::Dahua => "dahua",
            ScaleBrand::Yousheng => "yousheng",
            ScaleBrand::Hihong => "hihong",
            ScaleBrand::MettlerToledo => "mettler_toledo",
            ScaleBrand::Cas => "cas",
            ScaleBrand::Rongta => "rongta",
            ScaleBrand::Dingtop => "dingtop",
            ScaleBrand::Bailunsi => "bailunsi",
            ScaleBrand::Ishida => "ishida",
            ScaleBrand::Bizerba => "bizerba",
            ScaleBrand::Generic => "generic",
        }
    }

    pub fn from_id(id: &str) -> ScaleBrand {
        ScaleBrand::ALL
            .iter()
            .copied()
            .find(|b| b.id().eq_ignore_ascii_case(id))
            .unwrap_or(ScaleBrand::Generic)
    }

    pub fn display_name(&self) -> &'static str {
        match self {
            ScaleBrand::Digi => "DIGI 寺冈",
            ScaleBrand::Dahua => "大华 DAHUA",
            ScaleBrand::Yousheng => "友声 YouSheng",
            ScaleBrand::Hihong => "辉宏 HuiHong",
            ScaleBrand::MettlerToledo => "梅特勒-托利多 Mettler Toledo",
            ScaleBrand::Cas => "CAS 凯士",
            ScaleBrand::Rongta => "容大 Rongta",
            ScaleBrand::Dingtop => "顶尖 DingTop",
            ScaleBrand::Bailunsi => "佰伦斯 BLS / 佰仕特",
            ScaleBrand::Ishida => "石田 Ishida",
            ScaleBrand::Bizerba => "碧彩 Bizerba",
            ScaleBrand::Generic => "通用 / 其他",
        }
    }

    /// 各品牌网络传秤默认端口（与旧 `ScaleBrand.defaultPort` 一致）。
    pub fn default_port(&self) -> u16 {
        match self {
            ScaleBrand::Digi => 1,
            ScaleBrand::Dahua => 4001,
            ScaleBrand::Yousheng => 33581,
            ScaleBrand::Hihong => 1111,
            ScaleBrand::MettlerToledo => 3001,
            ScaleBrand::Cas => 20304,
            ScaleBrand::Rongta => 5001,
            ScaleBrand::Dingtop => 5002,
            ScaleBrand::Bailunsi => 5002,
            _ => 1111,
        }
    }

    pub fn models(&self) -> &'static [&'static str] {
        match self {
            ScaleBrand::Digi => DIGI_MODELS,
            ScaleBrand::Dingtop => DINGTOP_MODELS,
            ScaleBrand::MettlerToledo => METTLER_MODELS,
            ScaleBrand::Bailunsi => BAILUNSI_MODELS,
            _ => &[],
        }
    }
}

impl Default for ScaleBrand {
    fn default() -> Self {
        ScaleBrand::Generic
    }
}

impl std::fmt::Display for ScaleBrand {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(self.id())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn brand_ids_match_legacy_database() {
        // 旧库 scale_device.brand 存的就是这些串，不能变
        assert_eq!("mettler_toledo", ScaleBrand::MettlerToledo.id());
        assert_eq!("digi", ScaleBrand::Digi.id());
        assert_eq!("dahua", ScaleBrand::Dahua.id());
        assert_eq!("yousheng", ScaleBrand::Yousheng.id());
        assert_eq!(ScaleBrand::MettlerToledo, ScaleBrand::from_id("METTLER_TOLEDO"));
        assert_eq!(ScaleBrand::Generic, ScaleBrand::from_id("nope"));
        let json = serde_json::to_string(&ScaleBrand::MettlerToledo).unwrap();
        assert_eq!("\"mettler_toledo\"", json);
    }

    #[test]
    fn default_ports() {
        assert_eq!(3001, ScaleBrand::MettlerToledo.default_port());
        assert_eq!(4001, ScaleBrand::Dahua.default_port());
        assert_eq!(33581, ScaleBrand::Yousheng.default_port());
    }
}
