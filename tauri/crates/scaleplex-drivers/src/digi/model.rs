//! 寺冈 DIGI 机型族划分（移植自 Kotlin `DigiModelFamily`）。

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DigiModelFamily {
    /// 8442 族（SM-80/SM-100/SM-110 STE47-）：TWS.exe + SMScale.dll 工具链。
    Family8442,
    /// ETP 族（SM-120）：FTP+CSV 接口（端口 21，plu0uall.csv）。
    FamilyEtp,
    /// b 族（SM-110N STE57+/SM-5100）：SMScaleAPI.dll socket API。
    FamilyB,
    Unknown,
}

const B_KEYWORDS: &[&str] = &[
    "SM-110N", "SM110N", "SM-5100", "SM5100", "STE57", "BCOM", "BPRO", "BTWIN", "BHIGH",
    "BMOBILE", "BPLUS",
];
const ETP_KEYWORDS: &[&str] = &["SM-120", "SM120"];
const FAMILY_8442_KEYWORDS: &[&str] = &["SM-80", "SM80", "SM-100", "SM100", "SM-110", "8442", "STE47"];

/// 按设备型号推断机型族：b 族关键词优先（SM-110N 先于 SM-110），其次 ETP，再次 8442。
pub fn family_from_model(model: &str) -> DigiModelFamily {
    let m = model.trim().to_uppercase().replace(' ', "");
    if m.is_empty() {
        return DigiModelFamily::Unknown;
    }
    if B_KEYWORDS.iter().any(|k| m.contains(k)) {
        return DigiModelFamily::FamilyB;
    }
    if ETP_KEYWORDS.iter().any(|k| m.contains(k)) {
        return DigiModelFamily::FamilyEtp;
    }
    if FAMILY_8442_KEYWORDS.iter().any(|k| m.contains(k)) {
        return DigiModelFamily::Family8442;
    }
    DigiModelFamily::Unknown
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn family_classification() {
        assert_eq!(DigiModelFamily::FamilyB, family_from_model("SM-110N"));
        assert_eq!(DigiModelFamily::FamilyB, family_from_model("SM-5100"));
        assert_eq!(DigiModelFamily::FamilyB, family_from_model("bCom"));
        assert_eq!(DigiModelFamily::FamilyEtp, family_from_model("SM-120"));
        assert_eq!(DigiModelFamily::Family8442, family_from_model("SM-100"));
        assert_eq!(DigiModelFamily::Family8442, family_from_model("8442"));
        assert_eq!(DigiModelFamily::Unknown, family_from_model(""));
        assert_eq!(DigiModelFamily::Unknown, family_from_model("XYZ"));
    }
}
