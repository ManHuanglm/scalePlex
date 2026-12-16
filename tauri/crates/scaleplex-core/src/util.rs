//! 数值显示/解析小工具（对齐 Kotlin `core.util.Numbers`）：
//! 金额一律整数「分」，显示文本为元（可配置小数位）。

/// 分 → 元文本（固定小数位，四舍五入）：`minor_to_display(1990, 2)` = `"19.90"`。
pub fn minor_to_display(minor: i64, decimals: u32) -> String {
    let neg = minor < 0;
    let abs = minor.unsigned_abs() as u128;
    let div = 10u128.pow(decimals);
    let int_part = abs / div;
    let frac_part = abs % div;
    let body = if decimals == 0 {
        format!("{int_part}")
    } else {
        format!("{int_part}.{frac_part:0width$}", width = decimals as usize)
    };
    if neg {
        format!("-{body}")
    } else {
        body
    }
}

/// 元文本 → 分（四舍五入，容忍空白/逗号/前导负号）。
pub fn display_to_minor(text: &str, decimals: u32) -> i64 {
    let cleaned: String = text.trim().replace(',', "");
    if cleaned.is_empty() {
        return 0;
    }
    let (neg, body) = match cleaned.strip_prefix('-') {
        Some(r) => (true, r),
        None => (false, cleaned.as_str()),
    };
    let (int_part, frac_part) = match body.split_once('.') {
        Some((a, b)) => (a, b),
        None => (body, ""),
    };
    let int_core: String = int_part.chars().take_while(|c| c.is_ascii_digit()).collect();
    let int_v: i128 = int_core.parse().unwrap_or(0);
    let d = decimals as usize;
    let mut frac = String::new();
    for c in frac_part.chars().take(d) {
        frac.push(if c.is_ascii_digit() { c } else { '0' });
    }
    while frac.len() < d {
        frac.push('0');
    }
    let frac_v: i128 = if frac.is_empty() { 0 } else { frac.parse().unwrap_or(0) };
    let round_up = frac_part.chars().nth(d).map(|c| c >= '5').unwrap_or(false);
    let mut v = int_v * 10i128.pow(decimals) + frac_v + if round_up { 1 } else { 0 };
    if neg {
        v = -v;
    }
    v.clamp(i64::MIN as i128, i64::MAX as i128) as i64
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn display_roundtrip() {
        assert_eq!("19.90", minor_to_display(1990, 2));
        assert_eq!("0.05", minor_to_display(5, 2));
        assert_eq!("-1.00", minor_to_display(-100, 2));
        assert_eq!("120", minor_to_display(120, 0));
        assert_eq!(1990, display_to_minor("19.90", 2));
        assert_eq!(10, display_to_minor("0.10", 2));
        assert_eq!(120, display_to_minor("1.2", 2));
        assert_eq!(1235, display_to_minor("12.345", 2));
        assert_eq!(0, display_to_minor("", 2));
        assert_eq!(-50, display_to_minor("-0.5", 2));
    }
}
