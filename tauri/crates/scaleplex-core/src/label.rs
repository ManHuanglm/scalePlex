//! 标签模板（本地标签设计器）：Paper 尺寸 + 绝对定位元素列表。
//!
//! 坐标/尺寸单位为毫米（相对标签左上角）；`kind` 决定绘制何种内容：
//! `text` 自由文本 / `pluNo` 货号 / `name` 品名 / `unitPrice` 单价 / `weight` 重量 /
//! `totalPrice` 合计金额 / `barcode` 条码 / `qrcode` 二维码 / `shape` 线框。

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LabelElement {
    #[serde(default)]
    pub id: String,
    #[serde(default = "default_kind")]
    pub kind: String,
    #[serde(default)]
    pub x: f32,
    #[serde(default)]
    pub y: f32,
    #[serde(default)]
    pub width: f32,
    #[serde(default)]
    pub height: f32,
    #[serde(default)]
    pub font_size: f32,
    #[serde(default)]
    pub text: String,
    /// `left` / `center` / `right`
    #[serde(default = "default_align")]
    pub align: String,
    #[serde(default)]
    pub bold: bool,
}

fn default_kind() -> String {
    "text".into()
}
fn default_align() -> String {
    "left".into()
}
fn default_width() -> i32 {
    40
}
fn default_height() -> i32 {
    30
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LabelTemplate {
    #[serde(default)]
    pub id: i64,
    pub name: String,
    #[serde(default = "default_width")]
    pub width_mm: i32,
    #[serde(default = "default_height")]
    pub height_mm: i32,
    #[serde(default)]
    pub elements: Vec<LabelElement>,
    #[serde(default)]
    pub note: String,
}

/// 设计器可放置的字段类型（与前端下拉一致）。
pub const LABEL_KINDS: &[&str] = &[
    "text", "pluNo", "name", "unitPrice", "weight", "totalPrice", "barcode", "qrcode", "shape",
];

/// 字段示例文本（设计器预览用）。
pub fn sample_text(kind: &str, custom: &str) -> String {
    match kind {
        "pluNo" => "0001".into(),
        "name" => "鲜肉（示例商品）".into(),
        "unitPrice" => "19.90 元/500g".into(),
        "weight" => "0.500 kg".into(),
        "totalPrice" => "9.95 元".into(),
        "barcode" => "2 690123 456789".into(),
        "qrcode" => "QR".into(),
        "shape" => String::new(),
        _ => {
            if custom.is_empty() {
                "文本".into()
            } else {
                custom.to_string()
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn label_template_json_roundtrip() {
        let t = LabelTemplate {
            id: 3,
            name: "40x30 生鲜标".into(),
            width_mm: 40,
            height_mm: 30,
            elements: vec![LabelElement {
                id: "e1".into(),
                kind: "name".into(),
                x: 2.0,
                y: 3.0,
                width: 36.0,
                height: 8.0,
                font_size: 12.0,
                text: String::new(),
                align: "center".into(),
                bold: true,
            }],
            note: "示例".into(),
        };
        let s = serde_json::to_string(&t).unwrap();
        assert!(s.contains("\"widthMm\":40"));
        assert!(s.contains("\"fontSize\":12.0"));
        let back: LabelTemplate = serde_json::from_str(&s).unwrap();
        assert_eq!(1, back.elements.len());
        assert_eq!("name", back.elements[0].kind);
        assert_eq!(12.0, back.elements[0].font_size);
    }

    #[test]
    fn sample_texts() {
        assert_eq!("0001", sample_text("pluNo", ""));
        assert_eq!("19.90 元/500g", sample_text("unitPrice", ""));
        assert_eq!("自定义", sample_text("text", "自定义"));
        assert_eq!("文本", sample_text("text", ""));
    }
}
