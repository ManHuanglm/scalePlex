//! MTScaleKey 接口 XML 构建与结果解析（逐条移植自 Kotlin `MtScaleKeyXml`）。
//!
//! 参考《MTScaleKey 接口开发文档（对外发布）》§3：任务由 `Task.xml` → `DeviceList.xml`
//! → `Commands.xml` → 数据文件组成，全部 UTF-8；结果 `TaskResult.xml` 按 `<ScaleResult>`
//! 汇总每台秤状态，回收数据落在结果同目录的 `<DataFile>` / GUID.xml。

use chrono::Local;
use scaleplex_core::{BatchError, BatchResult, PluItem};

/// 任务类型：0 下发数据、1 回收流水、3 检查在线状态。
pub const TASK_TYPE_DOWNLOAD: i32 = 0;
pub const TASK_TYPE_TRADE_LOG: i32 = 1;
pub const TASK_TYPE_CHECK_ONLINE: i32 = 3;

pub const CMD_ITEM: &str = "Item";
pub const CMD_PRESET: &str = "PresetDefinition";
pub const CMD_DEVICE_TIME: &str = "DeviceTime";

const UOM_KGM: &str = "KGM";
const UOM_PCS: &str = "PCS";

// ---------------------------------------------------------------------------
// 转义（与 Kotlin 完全一致：文本节点不转 `"`，避免秤把 &quot; 原样写入品名）
// ---------------------------------------------------------------------------

pub fn escape(value: &str) -> String {
    value
        .replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
}

pub fn escape_attr(value: &str) -> String {
    escape(value).replace('"', "&quot;")
}

pub fn unescape(value: &str) -> String {
    value
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")
        .replace("&amp;", "&")
}

// ---------------------------------------------------------------------------
// 工具
// ---------------------------------------------------------------------------

pub fn new_task_id() -> String {
    Local::now().format("%Y%m%d%H%M%S%3f").to_string()
}

/// 简易 UUID（命令唯一 ID；不引入 uuid crate）。
pub fn new_command_id() -> String {
    use std::sync::atomic::{AtomicU64, Ordering};
    static SEQ: AtomicU64 = AtomicU64::new(1);
    let nanos = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos() as u64)
        .unwrap_or(0);
    let n = SEQ.fetch_add(1, Ordering::Relaxed);
    format!(
        "{:08x}-{:04x}-4{:03x}-a{:03x}-{:012x}",
        (nanos >> 16) as u32,
        (nanos & 0xffff) as u16,
        (n & 0xfff) as u16,
        ((n * 37) & 0xfff) as u16,
        (nanos ^ (n.wrapping_mul(0x9e3779b97f4a7c15))) & 0xffff_ffff_ffff
    )
}

/// 金额（整数分）→ 显示字符串，如 `1990` / 2 → `"19.90"`（对应 Kotlin `Numbers.minorToDisplay`）。
pub fn minor_to_display(minor: i64, decimals: usize) -> String {
    let neg = minor < 0;
    let v = minor.unsigned_abs();
    let factor = 10u64.pow(decimals as u32);
    let whole = v / factor;
    let frac = v % factor;
    let sign = if neg { "-" } else { "" };
    if decimals == 0 {
        format!("{sign}{whole}")
    } else {
        format!("{sign}{whole}.{frac:0width$}", width = decimals)
    }
}

/// 型号/名称 → 托利多官方 ScaleType 令牌（大小写敏感，写错会走错协议栈）。
pub fn scale_type_of(model: &str) -> &'static str {
    let trimmed = model.trim();
    let token = trimmed
        .split(' ')
        .next()
        .unwrap_or("")
        .split('(')
        .next()
        .unwrap_or("")
        .to_lowercase();
    if token.is_empty() {
        return "bCom";
    }
    if token.starts_with("bcoms") {
        "bComS"
    } else if token.starts_with("bcom") {
        "bCom"
    } else if token.starts_with("bplus") {
        "bPlus"
    } else if token.starts_with("btwin") {
        "bTwin"
    } else if token.starts_with("bpro") {
        "bPro"
    } else if token.starts_with("bhigh") {
        "bHigh"
    } else if token.starts_with("bmobile") {
        "bMobile"
    } else if token.starts_with("bdrive") {
        "bDrive"
    } else if token.starts_with("rloo") || token.starts_with("rl00") {
        "RL00"
    } else if token.starts_with("i15") {
        "i15"
    } else if token.starts_with("freshbase") {
        "FreshBase"
    } else if token.starts_with("8442") || token.starts_with("sm-") || token.starts_with("blackeagle") {
        "8442"
    } else {
        "bCom"
    }
}

// ---------------------------------------------------------------------------
// 构建
// ---------------------------------------------------------------------------

/// Task.xml：文件方式任务入口，DataFile 指向设备列表文件。
pub fn build_task_xml(task_id: &str, task_type: i32, device_list_file: &str) -> String {
    format!(
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<MTTask>\n    <TaskID>{task_id}</TaskID>\n    <TaskType>{task_type}</TaskType>\n    <DataFile>{device_list_file}</DataFile>\n</MTTask>\n"
    )
}

/// Devices.xml：电子秤列表，每台秤挂自己的命令字文件。
pub fn build_device_list_xml(
    devices: &[DeviceRef<'_>],
    command_file_by_device: &[(i64, &str)],
    price_decimals: i32,
) -> String {
    let mut s = String::from("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<Devices>\n");
    for d in devices {
        s.push_str("  <Scale>\n");
        s.push_str(&format!("    <DeviceID>{}</DeviceID>\n", d.id));
        s.push_str(&format!("    <ScaleNo>{}</ScaleNo>\n", d.id));
        s.push_str(&format!("    <ScaleType>{}</ScaleType>\n", escape(scale_type_of(d.model))));
        s.push_str("    <ConnectType>Network</ConnectType>\n");
        s.push_str("    <ConnectParams>\n");
        s.push_str(&format!(
            "      <NetworkParams Type=\"Network\" Address=\"{}\" Port=\"{}\" />\n",
            escape_attr(&d.ip),
            d.port
        ));
        s.push_str("    </ConnectParams>\n");
        s.push_str(&format!("    <DecimalDigits>{}</DecimalDigits>\n", price_decimals.clamp(0, 3)));
        if let Some((_, f)) = command_file_by_device.iter().find(|(id, _)| *id == d.id) {
            s.push_str(&format!("    <DataFile>{f}</DataFile>\n"));
        }
        s.push_str("  </Scale>\n");
    }
    s.push_str("</Devices>\n");
    s
}

/// 设备引用（DeviceList 只需要 id / ip / port / model）。
pub struct DeviceRef<'a> {
    pub id: i64,
    pub ip: &'a str,
    pub port: u16,
    pub model: &'a str,
}

/// 命令字定义。
#[derive(Debug, Clone)]
pub struct MtCommand {
    pub command_text: &'static str,
    pub control: &'static str,
    pub data_file: Option<&'static str>,
    /// 危险：`true` 会清空该命令字的**整张表**（真机曾误清 976 条），常规下发绝不使用。
    pub clear_data: bool,
    pub command_id: String,
}

impl MtCommand {
    pub fn new(command_text: &'static str, control: &'static str, data_file: Option<&'static str>) -> Self {
        MtCommand {
            command_text,
            control,
            data_file,
            clear_data: false,
            command_id: new_command_id(),
        }
    }
}

/// Commands.xml：命令字列表（Control 支持 Update / Delete / DeleteAll / Read / ReadAll）。
pub fn build_commands_xml(commands: &[MtCommand]) -> String {
    let mut s = String::from("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<Commands>\n");
    for cmd in commands {
        s.push_str("  <Command>\n");
        s.push_str(&format!("    <CommandText>{}</CommandText>\n", cmd.command_text));
        s.push_str(&format!("    <CommandID>{}</CommandID>\n", cmd.command_id));
        s.push_str(&format!("    <Control>{}</Control>\n", cmd.control));
        s.push_str(&format!("    <ClearData>{}</ClearData>\n", cmd.clear_data));
        if let Some(df) = cmd.data_file {
            s.push_str(&format!("    <DataFile>{df}</DataFile>\n"));
        }
        s.push_str("  </Command>\n");
    }
    s.push_str("</Commands>\n");
    s
}

/// 商品数据 Data.xml（命令字 Item）。
pub fn build_item_data_xml(
    plus: &[PluItem],
    price_decimals: i32,
    language: &str,
    currency: &str,
) -> String {
    let mut s = String::from("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<Data>\n");
    for plu in plus {
        let uom = if plu.weight_flag == 1 { UOM_PCS } else { UOM_KGM };
        s.push_str("  <Item>\n");
        s.push_str(&format!("    <PLU>{}</PLU>\n", plu.plu_no));
        s.push_str("    <AlternativeItemIDs>\n");
        s.push_str(&format!("      <AlternativeItemID>{}</AlternativeItemID>\n", plu.plu_no));
        s.push_str("    </AlternativeItemIDs>\n");
        s.push_str("    <Descriptions>\n");
        s.push_str(&format!(
            "      <Description ID=\"0\" Language=\"{language}\" Type=\"ItemName\" Index=\"0\">{}</Description>\n",
            escape(&plu.name)
        ));
        if !plu.name_en.trim().is_empty() {
            s.push_str(&format!(
                "      <Description ID=\"1\" Language=\"eng\" Type=\"ItemName\" Index=\"1\">{}</Description>\n",
                escape(&plu.name_en)
            ));
        }
        s.push_str("    </Descriptions>\n");
        s.push_str("    <ItemPrices>\n");
        s.push_str(&format!(
            "      <ItemPrice Index=\"0\" ValueTypeCode=\"BasePrice\" UnitOfMeasureCode=\"{uom}\" UnitDes=\"\" PriceOverrideFlag=\"{}\" DiscountFlag=\"{}\" Quantity=\"0\" Currency=\"{currency}\">{}</ItemPrice>\n",
            plu.allow_markdown,
            plu.allow_discount,
            minor_to_display(plu.unit_price, price_decimals.max(0) as usize)
        ));
        s.push_str("    </ItemPrices>\n");

        let mut dates = Vec::new();
        if plu.packed_date > 0 || plu.packed_date_print_flag {
            let unit = if plu.packed_date_unit == 1 { "Months" } else { "Days" };
            dates.push(format!(
                "      <Date Type=\"PackedDate\" PrintFlag=\"{}\" Unit=\"{unit}\">{}</Date>",
                plu.print_packed_date, plu.packed_date
            ));
        }
        let shelf_days = plu.effective_shelf_life_days();
        if shelf_days > 0 {
            dates.push(format!(
                "      <Date Type=\"BestBefore\" PrintFlag=\"True\" Unit=\"Days\">{shelf_days}</Date>"
            ));
        }
        if !dates.is_empty() {
            s.push_str("    <Dates>\n");
            for d in dates {
                s.push_str(&d);
                s.push('\n');
            }
            s.push_str("    </Dates>\n");
        }
        s.push_str("    <LabelFormats>\n");
        s.push_str(&format!(
            "      <LabelFormatID Index=\"0\">{}</LabelFormatID>\n",
            plu.label1_format.max(1)
        ));
        s.push_str("    </LabelFormats>\n");
        s.push_str("  </Item>\n");
    }
    s.push_str("</Data>\n");
    s
}

pub fn build_delete_data_xml(plus: &[PluItem]) -> String {
    let mut s = String::from("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<Data>\n");
    for p in plus {
        s.push_str(&format!("  <Item><PLU>{}</PLU></Item>\n", p.plu_no));
    }
    s.push_str("</Data>\n");
    s
}

/// 读指定 PLU 的 Data.xml（Item Read 用）。
pub fn build_read_data_xml(ids: std::ops::RangeInclusive<i32>) -> String {
    let mut s = String::from("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<Data>\n");
    for id in ids {
        s.push_str(&format!("  <Item><PLU>{id}</PLU></Item>\n"));
    }
    s.push_str("</Data>\n");
    s
}

/// 时间同步数据（命令字 DeviceTime）。
pub fn build_device_time_data_xml(now: chrono::DateTime<Local>) -> String {
    format!(
        "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<Data>\n  <DeviceTime AdjustTime=\"True\">\n    <DeviceTime>{}</DeviceTime>\n  </DeviceTime>\n</Data>\n",
        now.format("%Y-%m-%dT%H:%M:%S")
    )
}

/// 预置键数据（热键 > 0 的 PLU）。
pub fn build_preset_data_xml(plus: &[PluItem]) -> String {
    let mut keyed: Vec<&PluItem> = plus.iter().filter(|p| p.hot_key > 0).collect();
    keyed.sort_by_key(|p| p.hot_key);
    let mut s = String::from("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<Data>\n  <PresetDefinition Mode=\"NormalSale\">\n    <PresetPage Page=\"1\" />\n");
    for plu in keyed {
        s.push_str(&format!("    <PresetKey KeyNo=\"{}\">\n", plu.hot_key));
        s.push_str("      <Destination>\n");
        s.push_str(&format!("        <PLU>{}</PLU>\n", plu.plu_no));
        s.push_str("      </Destination>\n");
        s.push_str(&format!("      <Title Language=\"zho\">{}</Title>\n", escape(&plu.name)));
        s.push_str("    </PresetKey>\n");
    }
    s.push_str("  </PresetDefinition>\n</Data>\n");
    s
}

// ---------------------------------------------------------------------------
// XML 小工具（手写解析，避免引入正则/XML 依赖）
// ---------------------------------------------------------------------------

/// 取第一个 `<tag>...</tag>` 的文本（trim）。
pub(crate) fn tag_text(xml: &str, tag: &str) -> Option<String> {
    let open = format!("<{tag}>");
    let close = format!("</{tag}>");
    let s = xml.find(&open)? + open.len();
    let e = xml[s..].find(&close)?;
    Some(xml[s..s + e].trim().to_string())
}

/// 取所有不嵌套的 `<tag>...</tag>` 内部文本。
fn blocks<'a>(xml: &'a str, tag: &str) -> Vec<&'a str> {
    let open = format!("<{tag}>");
    let close = format!("</{tag}>");
    let mut out = Vec::new();
    let mut pos = 0;
    while let Some(i) = xml[pos..].find(&open) {
        let start = pos + i + open.len();
        let Some(e) = xml[start..].find(&close) else { break };
        out.push(&xml[start..start + e]);
        pos = start + e + close.len();
    }
    out
}

/// 取所有 `<tag attr="...">inner</tag>` → (属性串, 内部文本)。`tag` 后必须是空白、`>` 或 `/`。
fn elements_attrs<'a>(xml: &'a str, tag: &str) -> Vec<(&'a str, &'a str)> {
    let mut out = Vec::new();
    let mut pos = 0;
    let open = format!("<{tag}");
    let close = format!("</{tag}>");
    while let Some(i) = xml[pos..].find(&open) {
        let after = pos + i + open.len();
        let next = xml[after..].chars().next().unwrap_or('>');
        if !(next == '>' || next.is_whitespace() || next == '/') {
            pos = after;
            continue;
        }
        let Some(gt) = xml[after..].find('>') else { break };
        let attrs = &xml[after..after + gt];
        let inner_start = after + gt + 1;
        let Some(e) = xml[inner_start..].find(&close) else { break };
        out.push((attrs, &xml[inner_start..inner_start + e]));
        pos = inner_start + e + close.len();
    }
    out
}

fn attr<'a>(attrs: &'a str, key: &str) -> Option<&'a str> {
    let pat = format!("{key}=\"");
    let i = attrs.find(&pat)?;
    let rest = &attrs[i + pat.len()..];
    let e = rest.find('"')?;
    Some(&rest[..e])
}

// ---------------------------------------------------------------------------
// 解析
// ---------------------------------------------------------------------------

/// 单台秤任务执行结果。
#[derive(Debug, Clone)]
pub struct MtScaleResult {
    pub device_id: i64,
    pub return_code: String,
    pub status: String,
    pub percent: i32,
    pub failed_command_ids: Vec<String>,
}

impl MtScaleResult {
    pub fn ok(&self) -> bool {
        matches!(self.return_code.as_str(), "Success" | "OK")
            && matches!(self.status.as_str(), "Complete" | "Output" | "Executing")
    }
}

/// 解析 TaskResult.xml → 按 DeviceID 汇总。
pub fn parse_task_result_xml(result_xml: &str) -> std::collections::HashMap<i64, MtScaleResult> {
    let mut out = std::collections::HashMap::new();
    for block in blocks(result_xml, "ScaleResult") {
        let Some(device_id) = tag_text(block, "DeviceID").and_then(|s| s.parse::<i64>().ok()) else {
            continue;
        };
        let return_code = tag_text(block, "ReturnCode").unwrap_or_else(|| "Unknown".into());
        // 结果字段名是 TaskStatus（不是 Status）
        let status = tag_text(block, "TaskStatus").unwrap_or_else(|| "Unknown".into());
        let percent = tag_text(block, "Percent").and_then(|s| s.parse::<i32>().ok()).unwrap_or(0);
        let failed_command_ids = blocks(block, "CommandResult")
            .into_iter()
            .filter(|c| tag_text(c, "ReturnCode").unwrap_or_else(|| "Success".into()) != "Success")
            .filter_map(|c| tag_text(c, "CommandID"))
            .collect();
        out.insert(
            device_id,
            MtScaleResult {
                device_id,
                return_code,
                status,
                percent,
                failed_command_ids,
            },
        );
    }
    out
}

/// CheckOnline 数据文件里的 `<CheckOnline><Status>`：-1 = 离线。
pub fn parse_check_online_status(data_xml: &str) -> Option<i32> {
    for block in blocks(data_xml, "CheckOnline") {
        if let Some(v) = tag_text(block, "Status").and_then(|s| s.parse::<i32>().ok()) {
            return Some(v);
        }
    }
    // 兼容 CheckOnline 本身带属性或省略外层
    tag_text(data_xml, "Status").and_then(|s| s.parse::<i32>().ok())
}

/// TaskResult 中首个 CommandResult 引用的数据文件名。
pub fn first_command_data_file(task_result_xml: &str) -> Option<String> {
    for c in blocks(task_result_xml, "CommandResult") {
        if let Some(f) = tag_text(c, "DataFile") {
            if !f.is_empty() {
                return Some(f);
            }
        }
    }
    None
}

/// DeviceTime 读取结果：`<Data><DeviceTime AdjustTime="false"><DeviceTime>2026-11-25T19:20:28</DeviceTime></DeviceTime></Data>`。
///
/// 注意外层 `<DeviceTime ...>` 与内层 `<DeviceTime>` 同名，不能用通用块提取 —— 按 Kotlin
/// 正则语义：外层开标签后紧跟内层 `<DeviceTime>时间</DeviceTime>`。
pub fn parse_device_time(data_xml: &str) -> Option<chrono::NaiveDateTime> {
    fn parse(raw: &str) -> Option<chrono::NaiveDateTime> {
        let t = raw.trim();
        chrono::NaiveDateTime::parse_from_str(t, "%Y-%m-%dT%H:%M:%S%.f")
            .or_else(|_| chrono::NaiveDateTime::parse_from_str(t, "%Y-%m-%dT%H:%M:%S"))
            .ok()
    }
    let mut pos = 0;
    while let Some(i) = data_xml[pos..].find("<DeviceTime") {
        let after = pos + i + "<DeviceTime".len();
        let next = data_xml[after..].chars().next().unwrap_or('>');
        pos = after;
        if !(next == '>' || next.is_whitespace()) {
            continue;
        }
        let Some(gt) = data_xml[after..].find('>') else { break };
        let inner_start = after + gt + 1;
        let rest = &data_xml[inner_start..];
        let raw = if let Some(t) = tag_text(rest, "DeviceTime") {
            t
        } else if let Some(end) = rest.find('<') {
            rest[..end].trim().to_string()
        } else {
            continue;
        };
        if let Some(dt) = parse(&raw) {
            return Some(dt);
        }
    }
    None
}

/// 解析商品数据 Data XML（Item Read / ReadAll 结果）→ PLU 列表。
///
/// 真机 RL00 回收格式（2026-11-25 校准）：价格是显示文本（×100 → 分）；日期为
/// `DateOffset ... UnitOfOffset="day"`；条码为 13 位补零数字串（去前导零）。
pub fn parse_item_data_xml(xml: &str) -> Vec<PluItem> {
    let mut items = Vec::new();
    for block in blocks(xml, "Item") {
        let Some(plu_no) = tag_text(block, "PLU").and_then(|s| s.parse::<i32>().ok()) else {
            continue;
        };
        let barcode = blocks(block, "AlternativeItemID")
            .into_iter()
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .map(|s| {
                if s.chars().all(|c| c.is_ascii_digit()) {
                    let t = s.trim_start_matches('0').to_string();
                    if t.is_empty() { "0".into() } else { t }
                } else {
                    s
                }
            })
            .next();

        // Description：按 Type=ItemName + Language 取名称
        let descs = elements_attrs(block, "Description");
        let desc_text = |ty: &str, lang: &str| -> String {
            descs
                .iter()
                .find(|(attrs, _)| {
                    let l = attr(attrs, "Language").unwrap_or("zho");
                    attr(attrs, "Type") == Some(ty) && l == lang
                })
                .map(|(_, inner)| unescape(inner.trim()))
                .filter(|s| !s.is_empty())
                .unwrap_or_default()
        };
        let name = desc_text("ItemName", "zho");
        let name_en = desc_text("ItemName", "eng");

        // 价格：ItemPrice 文本（可能带 UOM 属性，回收一般不带）
        let price_el = elements_attrs(block, "ItemPrice").into_iter().next();
        let uom = price_el
            .and_then(|(attrs, _)| attr(attrs, "UnitOfMeasureCode"))
            .unwrap_or(UOM_KGM)
            .to_string();
        let price_text = price_el
            .map(|(_, inner)| inner.trim().replace(',', ""))
            .unwrap_or_else(|| "0".into());
        let minor = parse_yuan_to_minor(&price_text, 2);

        let label_format = elements_attrs(block, "LabelFormatID")
            .into_iter()
            .find_map(|(_, inner)| inner.trim().parse::<i32>().ok())
            .unwrap_or(1);

        let date_of = |ty: &str| -> i32 {
            for tag in ["DateOffset", "Date"] {
                for (attrs, inner) in elements_attrs(block, tag) {
                    if attr(attrs, "Type") == Some(ty) {
                        let digits: String = inner
                            .trim()
                            .chars()
                            .take_while(|c| c.is_ascii_digit())
                            .collect();
                        if let Ok(v) = digits.parse::<i32>() {
                            return v;
                        }
                    }
                }
            }
            0
        };
        let best_before = date_of("BestBefore");
        let packed = date_of("PackedDate");

        let (md, disc) = price_el
            .map(|(attrs, _)| {
                let md = attr(attrs, "PriceOverrideFlag")
                    .map(|v| v.eq_ignore_ascii_case("true"))
                    .unwrap_or(false);
                let di = attr(attrs, "DiscountFlag")
                    .map(|v| v.eq_ignore_ascii_case("true"))
                    .unwrap_or(false);
                (md, di)
            })
            .unwrap_or((false, false));

        items.push(PluItem {
            plu_no,
            name,
            name_en,
            weight_flag: if uom == UOM_PCS { 1 } else { 0 },
            unit_price: minor,
            ean_code: barcode.unwrap_or_default(),
            used_by_date: best_before,
            packed_date: packed,
            allow_markdown: md,
            allow_discount: disc,
            label1_format: label_format,
            ..Default::default()
        });
    }
    items
}

/// 显示文本（如 "19.90" / "120"）→ 整数分（四舍五入）。
///
/// 走十进制字符串解析而不是 f64 乘法，避免 `0.1 * 100 = 9.999…` 之类的精度漂移。
fn parse_yuan_to_minor(text: &str, decimals: u32) -> i64 {
    let t = text.trim();
    if t.is_empty() {
        return 0;
    }
    let d = decimals as usize;
    let (neg, body) = match t.strip_prefix('-') {
        Some(r) => (true, r),
        None => (false, t),
    };
    let (int_part, frac_part) = match body.split_once('.') {
        Some((a, b)) => (a, b),
        None => (body, ""),
    };
    let int_v: i64 = int_part.chars().take_while(|c| c.is_ascii_digit()).collect::<String>().parse().unwrap_or(0);
    let mut frac = String::new();
    for c in frac_part.chars().take(d) {
        frac.push(if c.is_ascii_digit() { c } else { '0' });
    }
    while frac.len() < d {
        frac.push('0');
    }
    let frac_v: i64 = if frac.is_empty() { 0 } else { frac.parse().unwrap_or(0) };
    let round_up = frac_part.chars().nth(d).map(|c| c >= '5').unwrap_or(false);
    let mut v = int_v * 10i64.pow(decimals) + frac_v;
    if round_up {
        v += 1;
    }
    if neg { -v } else { v }
}

/// 把 parse_result 的按秤结果转为服务层需要的 `BatchResult`（对齐 Kotlin `MtScaleKeyBridge.parseResult`）。
pub fn result_for_device(
    results: &std::collections::HashMap<i64, MtScaleResult>,
    device_id: i64,
    total: usize,
) -> BatchResult {
    match results.get(&device_id) {
        None => BatchResult {
            total,
            success: 0,
            failed: total,
            errors: vec![BatchError {
                device_id,
                plu_no: None,
                message: "任务结果中缺少该秤的执行记录".into(),
            }],
        },
        Some(sr) if sr.ok() => BatchResult {
            total,
            success: total,
            failed: 0,
            errors: vec![],
        },
        Some(sr) => {
            let mut errors = vec![BatchError {
                device_id,
                plu_no: None,
                message: format!("{} / {}", sr.return_code, sr.status),
            }];
            for cid in &sr.failed_command_ids {
                errors.push(BatchError {
                    device_id,
                    plu_no: None,
                    message: format!("命令失败: {cid}"),
                });
            }
            BatchResult {
                total,
                success: 0,
                failed: total,
                errors,
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use scaleplex_core::PluItem;

    fn plu(no: i32, price: i64) -> PluItem {
        PluItem {
            plu_no: no,
            name: "苹果".into(),
            unit_price: price,
            ..Default::default()
        }
    }

    #[test]
    fn minor_to_display_matches_kotlin() {
        assert_eq!("19.90", minor_to_display(1990, 2));
        assert_eq!("0.05", minor_to_display(5, 2));
        assert_eq!("120.00", minor_to_display(12000, 2));
        assert_eq!("-1.50", minor_to_display(-150, 2));
        assert_eq!("12", minor_to_display(12, 0));
    }

    #[test]
    fn scale_type_tokens() {
        assert_eq!("bComS", scale_type_of("bComS"));
        assert_eq!("bCom", scale_type_of("bcom 230"));
        assert_eq!("bPlus", scale_type_of("bplus"));
        assert_eq!("RL00", scale_type_of("RL00/RL00+"));
        assert_eq!("RL00", scale_type_of("rloo"));
        assert_eq!("bCom", scale_type_of("bCom/bPro"));
        assert_eq!("8442", scale_type_of("8442"));
        assert_eq!("bCom", scale_type_of(""));
        assert_eq!("FreshBase", scale_type_of("FreshBase (x)"));
    }

    #[test]
    fn parse_yuan_handles_precision() {
        assert_eq!(1990, parse_yuan_to_minor("19.90", 2));
        assert_eq!(10, parse_yuan_to_minor("0.10", 2));
        assert_eq!(12000, parse_yuan_to_minor("120", 2));
        assert_eq!(1991, parse_yuan_to_minor("19.905", 2));
        assert_eq!(0, parse_yuan_to_minor("", 2));
    }

    #[test]
    fn escape_does_not_touch_quotes_in_text() {
        assert_eq!("a &amp; b &lt;c&gt;", escape("a & b <c>"));
        assert_eq!("&quot;x&quot;", escape_attr("\"x\""));
        assert_eq!("\"", unescape("&quot;"));
        assert_eq!("\"", unescape("&quot;"));
    }

    #[test]
    fn item_data_xml_fields() {
        let mut p = plu(12, 1990);
        p.name = "A & B".into();
        p.weight_flag = 1;
        p.allow_markdown = true;
        let xml = build_item_data_xml(&[p], 2, "zho", "CNY");
        assert!(xml.contains("<PLU>12</PLU>"));
        assert!(xml.contains("UnitOfMeasureCode=\"PCS\""));
        assert!(xml.contains("PriceOverrideFlag=\"true\""));
        assert!(xml.contains("DiscountFlag=\"false\""));
        assert!(xml.contains(">19.90</ItemPrice>"));
        assert!(xml.contains(">A &amp; B</Description>"));
        assert!(xml.contains("<LabelFormatID Index=\"0\">1</LabelFormatID>"));
    }

    #[test]
    fn task_xml_shape() {
        let xml = build_task_xml("20261216090000123", TASK_TYPE_DOWNLOAD, "DeviceList.xml");
        assert!(xml.contains("<TaskID>20261216090000123</TaskID>"));
        assert!(xml.contains("<TaskType>0</TaskType>"));
        assert!(xml.contains("<DataFile>DeviceList.xml</DataFile>"));
    }

    #[test]
    fn device_list_xml_has_scale_type_and_network() {
        let d = [DeviceRef { id: 3, ip: "192.168.0.66", port: 3001, model: "RL00/RL00+" }];
        let xml = build_device_list_xml(&d, &[(3, "Commands.xml")], 2);
        assert!(xml.contains("<DeviceID>3</DeviceID>"));
        assert!(xml.contains("<ScaleType>RL00</ScaleType>"));
        assert!(xml.contains("Address=\"192.168.0.66\" Port=\"3001\""));
        assert!(xml.contains("<DataFile>Commands.xml</DataFile>"));
    }

    #[test]
    fn parse_task_result_status_and_errors() {
        let xml = r#"<MTTaskResult><ScaleResult>
            <DeviceID>3</DeviceID><ReturnCode>OK</ReturnCode><TaskStatus>Complete</TaskStatus><Percent>100</Percent>
            <CommandResult><CommandID>c1</CommandID><ReturnCode>Success</ReturnCode></CommandResult>
        </ScaleResult><ScaleResult>
            <DeviceID>4</DeviceID><ReturnCode>ServiceError</ReturnCode><TaskStatus>Error</TaskStatus>
            <CommandResult><CommandID>c2</CommandID><ReturnCode>NotFound</ReturnCode></CommandResult>
        </ScaleResult></MTTaskResult>"#;
        let map = parse_task_result_xml(xml);
        assert!(map[&3].ok());
        assert!(!map[&4].ok());
        assert_eq!(vec!["c2".to_string()], map[&4].failed_command_ids);

        let r3 = result_for_device(&map, 3, 5);
        assert_eq!((5, 5, 0), (r3.total, r3.success, r3.failed));
        let r4 = result_for_device(&map, 4, 5);
        assert_eq!(5, r4.failed);
        assert!(r4.errors[0].message.contains("ServiceError"));
        assert_eq!("命令失败: c2", r4.errors[1].message);
    }

    #[test]
    fn parse_real_world_item_read_xml() {
        // 真机 RL00 回收格式（无 Language 属性、DateOffset、价格显示值）
        let xml = r#"<?xml version="1.0" encoding="utf-8"?>
<Data><Item>
  <PLU>25</PLU>
  <AlternativeItemIDs><AlternativeItemID>0006912345678</AlternativeItemID></AlternativeItemIDs>
  <Descriptions>
    <Description Type="ItemName">椰青9个装&quot;特惠&quot;</Description>
    <Description Type="ItemName" Language="eng">Coconut</Description>
  </Descriptions>
  <ItemPrices>
    <ItemPrice PriceOverrideFlag="True">120.50</ItemPrice>
  </ItemPrices>
  <Dates>
    <DateOffset Type="BestBefore" UnitOfOffset="day">3</DateOffset>
    <DateOffset Type="PackedDate" UnitOfOffset="day">1</DateOffset>
  </Dates>
  <LabelFormats><LabelFormatID>4</LabelFormatID></LabelFormats>
</Item></Data>"#;
        let items = parse_item_data_xml(xml);
        assert_eq!(1, items.len());
        let p = &items[0];
        assert_eq!(25, p.plu_no);
        assert_eq!("椰青9个装\"特惠\"", p.name);
        assert_eq!("Coconut", p.name_en);
        assert_eq!(12050, p.unit_price);
        assert_eq!("6912345678", p.ean_code);
        assert_eq!(3, p.used_by_date);
        assert_eq!(1, p.packed_date);
        assert_eq!(4, p.label1_format);
        assert!(p.allow_markdown);
        assert!(!p.allow_discount);
    }

    #[test]
    fn parses_check_online_and_device_time() {
        assert_eq!(Some(1), parse_check_online_status("<Data><CheckOnline><Status>1</Status></CheckOnline></Data>"));
        assert_eq!(Some(-1), parse_check_online_status("<Data><CheckOnline><Status>-1</Status></CheckOnline></Data>"));
        assert_eq!(
            None,
            parse_device_time("<Data><DeviceTime AdjustTime=\"false\"><DeviceTime>bad</DeviceTime></DeviceTime></Data>")
        );
        assert!(parse_device_time(
            "<Data><DeviceTime AdjustTime=\"false\"><DeviceTime>2026-11-25T19:20:28</DeviceTime></DeviceTime></Data>"
        )
        .is_some());
    }

    #[test]
    fn preset_and_time_and_delete_xml() {
        let mut a = plu(3, 100);
        a.hot_key = 5;
        let a2 = plu(1, 200);
        let preset = build_preset_data_xml(&[a, a2]);
        assert!(preset.contains("<PresetKey KeyNo=\"5\">"));
        assert!(preset.contains("<PLU>3</PLU>"));
        assert!(!preset.contains("<PLU>1</PLU>"));

        let del = build_delete_data_xml(&[plu(7, 0)]);
        assert!(del.contains("<Item><PLU>7</PLU></Item>"));
    }
}
