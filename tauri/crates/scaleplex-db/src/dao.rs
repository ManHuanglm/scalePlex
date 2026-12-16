use rusqlite::{params, Connection, OptionalExtension};

use scaleplex_core::{
    BatchError, Category, CommType, PluItem, PluTextLine, ScaleBrand, ScaleDevice, TradeRecord,
};

pub type DbResult<T> = Result<T, String>;

fn e(err: rusqlite::Error) -> String {
    err.to_string()
}

// ---------------------------------------------------------------------------
// 设备
// ---------------------------------------------------------------------------

fn row_to_device(row: &rusqlite::Row<'_>) -> rusqlite::Result<ScaleDevice> {
    Ok(ScaleDevice {
        id: row.get(0)?,
        name: row.get(1)?,
        brand: ScaleBrand::from_id(&row.get::<_, String>(2)?),
        model: row.get::<_, Option<String>>(3)?.unwrap_or_default(),
        comm_type: CommType::from_id(&row.get::<_, Option<String>>(4)?.unwrap_or_default()),
        ip: row.get::<_, Option<String>>(5)?.unwrap_or_default(),
        port: row.get::<_, Option<i64>>(6)?.unwrap_or(0) as u16,
        serial_port: row.get::<_, Option<String>>(7)?.unwrap_or_else(|| "COM1".into()),
        baud: row.get::<_, Option<i32>>(8)?.unwrap_or(9600),
        data_bits: row.get::<_, Option<i32>>(9)?.unwrap_or(8),
        parity: row.get::<_, Option<i32>>(10)?.unwrap_or(0),
        stop_bits: row.get::<_, Option<i32>>(11)?.unwrap_or(1),
        connect_timeout: row.get::<_, Option<i32>>(12)?.unwrap_or(3000),
        read_timeout: row.get::<_, Option<i32>>(13)?.unwrap_or(2000),
        retries: row.get::<_, Option<i32>>(14)?.unwrap_or(3),
        group_id: row.get::<_, Option<i64>>(15)?.unwrap_or(0),
        enabled: row.get::<_, Option<i32>>(16)?.unwrap_or(1) != 0,
        note: row.get::<_, Option<String>>(17)?.unwrap_or_default(),
    })
}

const DEVICE_COLS: &str = "id, name, brand, model, comm_type, ip, port, serial_port, baud, data_bits, \
     parity, stop_bits, connect_timeout, read_timeout, retries, group_id, enabled, note";

pub fn list_devices(conn: &Connection) -> DbResult<Vec<ScaleDevice>> {
    let mut st = conn
        .prepare(&format!("SELECT {DEVICE_COLS} FROM scale_device ORDER BY id"))
        .map_err(e)?;
    let rows = st.query_map([], row_to_device).map_err(e)?;
    Ok(rows.filter_map(|r| r.ok()).collect())
}

pub fn get_device(conn: &Connection, id: i64) -> DbResult<Option<ScaleDevice>> {
    let mut st = conn
        .prepare(&format!("SELECT {DEVICE_COLS} FROM scale_device WHERE id = ?1"))
        .map_err(e)?;
    st.query_row([id], row_to_device).optional().map_err(e)
}

pub fn insert_device(conn: &Connection, d: &ScaleDevice) -> DbResult<i64> {
    conn.execute(
        "INSERT INTO scale_device (name, brand, model, comm_type, ip, port, serial_port, baud,
            data_bits, parity, stop_bits, connect_timeout, read_timeout, retries, group_id, enabled, note)
         VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17)",
        params![
            d.name.trim(),
            d.brand.id(),
            d.model,
            d.comm_type.id(),
            d.ip.trim(),
            d.port,
            d.serial_port,
            d.baud,
            d.data_bits,
            d.parity,
            d.stop_bits,
            d.connect_timeout,
            d.read_timeout,
            d.retries,
            d.group_id,
            d.enabled as i32,
            d.note,
        ],
    )
    .map_err(e)?;
    Ok(conn.last_insert_rowid())
}

pub fn update_device(conn: &Connection, d: &ScaleDevice) -> DbResult<()> {
    conn.execute(
        "UPDATE scale_device SET name=?1, brand=?2, model=?3, comm_type=?4, ip=?5, port=?6,
            serial_port=?7, baud=?8, data_bits=?9, parity=?10, stop_bits=?11,
            connect_timeout=?12, read_timeout=?13, retries=?14, group_id=?15, enabled=?16, note=?17
         WHERE id=?18",
        params![
            d.name.trim(),
            d.brand.id(),
            d.model,
            d.comm_type.id(),
            d.ip.trim(),
            d.port,
            d.serial_port,
            d.baud,
            d.data_bits,
            d.parity,
            d.stop_bits,
            d.connect_timeout,
            d.read_timeout,
            d.retries,
            d.group_id,
            d.enabled as i32,
            d.note,
            d.id,
        ],
    )
    .map_err(e)?;
    Ok(())
}

pub fn delete_device(conn: &Connection, id: i64) -> DbResult<()> {
    conn.execute("DELETE FROM scale_device WHERE id=?1", [id])
        .map_err(e)?;
    Ok(())
}

// ---------------------------------------------------------------------------
// PLU
// ---------------------------------------------------------------------------

fn json_lines(s: Option<String>) -> Vec<PluTextLine> {
    s.and_then(|t| serde_json::from_str::<Vec<PluTextLine>>(&t).ok())
        .unwrap_or_default()
}

fn lines_json(v: &[PluTextLine]) -> String {
    serde_json::to_string(v).unwrap_or_else(|_| "[]".into())
}

const PLU_SELECT: &str = "SELECT id, plu_no, name, name_en, weight_flag, main_group, unit_price, cost, \
    tare, qty, barcode_type, barcode_format, flag_data, bar_right_data_type, ean_code, multi_barcode, \
    used_by_date, sell_by_date, packed_date, label1_format, label2_format, place_no, tax_rate_no, \
    commodity_json, ingredient_json, special_msg_json, label_template_id, hot_key, enabled, updated_at, \
    unit, member_price, special_price, shelf_life_unit, allow_markdown, allow_discount, tare_price_flag, \
    extra_text_no, packed_date_print, packed_date_unit, print_packed_date, shelf_life_print, \
    print_shelf_life_date \
    FROM plu";

fn row_to_plu(row: &rusqlite::Row<'_>) -> rusqlite::Result<PluItem> {
    let s = |i: usize| row.get::<_, Option<String>>(i).map(|v| v.unwrap_or_default());
    let i = |idx: usize| row.get::<_, Option<i32>>(idx).map(|v| v.unwrap_or(0));
    Ok(PluItem {
        id: row.get(0)?,
        plu_no: row.get(1)?,
        name: s(2)?,
        name_en: s(3)?,
        weight_flag: i(4)?,
        main_group: i(5)?,
        unit_price: row.get::<_, Option<i64>>(6)?.unwrap_or(0),
        cost: row.get::<_, Option<i64>>(7)?.unwrap_or(0),
        tare: i(8)?,
        qty: i(9)?,
        barcode_type: i(10)?,
        barcode_format: i(11)?,
        flag_data: s(12)?,
        bar_right_data_type: i(13)?,
        ean_code: s(14)?,
        multi_barcode: s(15)?,
        used_by_date: i(16)?,
        sell_by_date: i(17)?,
        packed_date: i(18)?,
        label1_format: i(19)?,
        label2_format: i(20)?,
        place_no: i(21)?,
        tax_rate_no: i(22)?,
        commodity_lines: json_lines(row.get::<_, Option<String>>(23)?),
        ingredient_lines: json_lines(row.get::<_, Option<String>>(24)?),
        special_msg_lines: json_lines(row.get::<_, Option<String>>(25)?),
        label_template_id: row.get::<_, Option<i64>>(26)?,
        hot_key: i(27)?,
        enabled: i(28)? != 0,
        updated_at: row.get::<_, Option<i64>>(29)?.unwrap_or(0),
        unit: i(30)?,
        member_price: row.get::<_, Option<i64>>(31)?.unwrap_or(0),
        special_price: row.get::<_, Option<i64>>(32)?.unwrap_or(0),
        shelf_life_unit: i(33)?,
        allow_markdown: i(34)? != 0,
        allow_discount: i(35)? != 0,
        tare_price_flag: i(36)? != 0,
        extra_text_no: i(37)?,
        packed_date_print_flag: i(38)? != 0,
        packed_date_unit: i(39)?,
        print_packed_date: i(40)? != 0,
        shelf_life_print_flag: i(41)? != 0,
        print_shelf_life_date: i(42)? != 0,
    })
}

pub fn list_plus(conn: &Connection) -> DbResult<Vec<PluItem>> {
    let mut st = conn
        .prepare(&format!("{PLU_SELECT} ORDER BY plu_no"))
        .map_err(e)?;
    let rows = st.query_map([], row_to_plu).map_err(e)?;
    Ok(rows.filter_map(|r| r.ok()).collect())
}

pub fn get_plus_by_nos(conn: &Connection, nos: &[i32]) -> DbResult<Vec<PluItem>> {
    if nos.is_empty() {
        return Ok(vec![]);
    }
    let marks = vec!["?"; nos.len()].join(",");
    let sql = format!("{PLU_SELECT} WHERE plu_no IN ({marks}) ORDER BY plu_no");
    let mut st = conn.prepare(&sql).map_err(e)?;
    let rows = st
        .query_map(rusqlite::params_from_iter(nos.iter()), row_to_plu)
        .map_err(e)?;
    Ok(rows.filter_map(|r| r.ok()).collect())
}

/// 按 `plu_no` 唯一键新增或覆盖（对齐旧 `PluDao` 的 Upsert 语义）。
pub fn upsert_plu(conn: &Connection, p: &PluItem, now_ms: i64) -> DbResult<i64> {
    conn.execute(
        "INSERT INTO plu (plu_no, name, name_en, weight_flag, main_group, unit_price, cost, tare, qty,
            barcode_type, barcode_format, flag_data, bar_right_data_type, ean_code, multi_barcode,
            used_by_date, sell_by_date, packed_date, label1_format, label2_format, place_no, tax_rate_no,
            commodity_json, ingredient_json, special_msg_json, label_template_id, hot_key, enabled, updated_at,
            unit, member_price, special_price, shelf_life_unit, allow_markdown, allow_discount,
            tare_price_flag, extra_text_no, packed_date_print, packed_date_unit, print_packed_date,
            shelf_life_print, print_shelf_life_date)
         VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19,?20,?21,?22,
            ?23,?24,?25,?26,?27,?28,?29,?30,?31,?32,?33,?34,?35,?36,?37,?38,?39,?40,?41,?42)
         ON CONFLICT(plu_no) DO UPDATE SET name=excluded.name, name_en=excluded.name_en,
            weight_flag=excluded.weight_flag, main_group=excluded.main_group,
            unit_price=excluded.unit_price, cost=excluded.cost, tare=excluded.tare, qty=excluded.qty,
            barcode_type=excluded.barcode_type, barcode_format=excluded.barcode_format,
            flag_data=excluded.flag_data, bar_right_data_type=excluded.bar_right_data_type,
            ean_code=excluded.ean_code, multi_barcode=excluded.multi_barcode,
            used_by_date=excluded.used_by_date, sell_by_date=excluded.sell_by_date,
            packed_date=excluded.packed_date, label1_format=excluded.label1_format,
            label2_format=excluded.label2_format, place_no=excluded.place_no, tax_rate_no=excluded.tax_rate_no,
            commodity_json=excluded.commodity_json, ingredient_json=excluded.ingredient_json,
            special_msg_json=excluded.special_msg_json, label_template_id=excluded.label_template_id,
            hot_key=excluded.hot_key, enabled=excluded.enabled, updated_at=excluded.updated_at,
            unit=excluded.unit, member_price=excluded.member_price, special_price=excluded.special_price,
            shelf_life_unit=excluded.shelf_life_unit, allow_markdown=excluded.allow_markdown,
            allow_discount=excluded.allow_discount, tare_price_flag=excluded.tare_price_flag,
            extra_text_no=excluded.extra_text_no, packed_date_print=excluded.packed_date_print,
            packed_date_unit=excluded.packed_date_unit, print_packed_date=excluded.print_packed_date,
            shelf_life_print=excluded.shelf_life_print, print_shelf_life_date=excluded.print_shelf_life_date",
        params![
            p.plu_no,
            p.name,
            p.name_en,
            p.weight_flag,
            p.main_group,
            p.unit_price,
            p.cost,
            p.tare,
            p.qty,
            p.barcode_type,
            p.barcode_format,
            p.flag_data,
            p.bar_right_data_type,
            p.ean_code,
            p.multi_barcode,
            p.used_by_date,
            p.sell_by_date,
            p.packed_date,
            p.label1_format,
            p.label2_format,
            p.place_no,
            p.tax_rate_no,
            lines_json(&p.commodity_lines),
            lines_json(&p.ingredient_lines),
            lines_json(&p.special_msg_lines),
            p.label_template_id,
            p.hot_key,
            p.enabled as i32,
            now_ms,
            p.unit,
            p.member_price,
            p.special_price,
            p.shelf_life_unit,
            p.allow_markdown as i32,
            p.allow_discount as i32,
            p.tare_price_flag as i32,
            p.extra_text_no,
            p.packed_date_print_flag as i32,
            p.packed_date_unit,
            p.print_packed_date as i32,
            p.shelf_life_print_flag as i32,
            p.print_shelf_life_date as i32,
        ],
    )
    .map_err(e)?;
    let id: i64 = conn
        .query_row("SELECT id FROM plu WHERE plu_no = ?1", [p.plu_no], |r| r.get(0))
        .map_err(e)?;
    Ok(id)
}

pub fn delete_plu(conn: &Connection, plu_no: i32) -> DbResult<()> {
    conn.execute("DELETE FROM plu WHERE plu_no = ?1", [plu_no])
        .map_err(e)?;
    Ok(())
}

// ---------------------------------------------------------------------------
// 配置（key-value）
// ---------------------------------------------------------------------------

pub fn get_config(conn: &Connection, key: &str) -> DbResult<Option<String>> {
    conn.query_row(
        "SELECT value FROM app_config WHERE key = ?1",
        [key],
        |r| r.get::<_, Option<String>>(0),
    )
    .optional()
    .map_err(e)
    .map(|v| v.flatten())
}

pub fn set_config(conn: &Connection, key: &str, value: &str) -> DbResult<()> {
    conn.execute(
        "INSERT INTO app_config (key, value) VALUES (?1, ?2)
         ON CONFLICT(key) DO UPDATE SET value = excluded.value",
        params![key, value],
    )
    .map_err(e)?;
    Ok(())
}

// ---------------------------------------------------------------------------
// 审计日志
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LogEntry {
    pub id: i64,
    pub ts: i64,
    pub actor: String,
    pub action: String,
    pub device_id: Option<i64>,
    pub detail: String,
    pub success: bool,
}

pub fn add_log(
    conn: &Connection,
    action: &str,
    device_id: Option<i64>,
    detail: &str,
    success: bool,
    now_ms: i64,
) -> DbResult<()> {
    conn.execute(
        "INSERT INTO operation_log (ts, actor, action, device_id, detail, success)
         VALUES (?1, ?2, ?3, ?4, ?5, ?6)",
        params![now_ms, "app", action, device_id, detail, success as i32],
    )
    .map_err(e)?;
    Ok(())
}

pub fn list_logs(conn: &Connection, limit: usize) -> DbResult<Vec<LogEntry>> {
    let mut st = conn
        .prepare(
            "SELECT id, ts, actor, action, device_id, detail, success
             FROM operation_log ORDER BY id DESC LIMIT ?1",
        )
        .map_err(e)?;
    let rows = st
        .query_map([limit as i64], |r| {
            Ok(LogEntry {
                id: r.get(0)?,
                ts: r.get(1)?,
                actor: r.get::<_, Option<String>>(2)?.unwrap_or_default(),
                action: r.get(3)?,
                device_id: r.get(4)?,
                detail: r.get::<_, Option<String>>(5)?.unwrap_or_default(),
                success: r.get::<_, Option<i32>>(6)?.unwrap_or(1) != 0,
            })
        })
        .map_err(e)?;
    Ok(rows.filter_map(|r| r.ok()).collect())
}

// ---------------------------------------------------------------------------
// 交易流水（整批替换语义）
// ---------------------------------------------------------------------------

pub fn replace_device_trades(
    conn: &Connection,
    device_id: i64,
    records: &[TradeRecord],
) -> DbResult<usize> {
    conn.execute("DELETE FROM trade_log_local WHERE device_id = ?1", [device_id])
        .map_err(e)?;
    let mut st = conn
        .prepare(
            "INSERT INTO trade_log_local (device_id, record_no, ts, plu_no, plu_name, weight, unit_price, amount, operator)
             VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9)",
        )
        .map_err(e)?;
    for r in records {
        st.execute(params![
            device_id,
            r.record_no,
            r.ts,
            r.plu_no,
            r.plu_name,
            r.weight,
            r.unit_price,
            r.amount,
            r.operator
        ])
        .map_err(e)?;
    }
    Ok(records.len())
}

pub fn list_trades(conn: &Connection, device_id: Option<i64>, limit: usize) -> DbResult<Vec<TradeRecord>> {
    let (sql, args): (String, Vec<i64>) = match device_id {
        Some(id) => (
            "SELECT id, device_id, record_no, ts, plu_no, plu_name, weight, unit_price, amount, operator
             FROM trade_log_local WHERE device_id = ?1 ORDER BY ts DESC, id DESC LIMIT ?2"
                .into(),
            vec![id, limit as i64],
        ),
        None => (
            "SELECT id, device_id, record_no, ts, plu_no, plu_name, weight, unit_price, amount, operator
             FROM trade_log_local ORDER BY ts DESC, id DESC LIMIT ?1"
                .into(),
            vec![limit as i64],
        ),
    };
    let mut st = conn.prepare(&sql).map_err(e)?;
    let rows = st
        .query_map(rusqlite::params_from_iter(args.iter()), |r| {
            Ok(TradeRecord {
                id: r.get(0)?,
                device_id: r.get(1)?,
                record_no: r.get::<_, Option<i64>>(2)?.unwrap_or(0),
                ts: r.get(3)?,
                plu_no: r.get::<_, Option<i32>>(4)?.unwrap_or(0),
                plu_name: r.get::<_, Option<String>>(5)?.unwrap_or_default(),
                weight: r.get::<_, Option<i32>>(6)?.unwrap_or(0),
                unit_price: r.get::<_, Option<i64>>(7)?.unwrap_or(0),
                amount: r.get::<_, Option<i64>>(8)?.unwrap_or(0),
                operator: r.get::<_, Option<String>>(9)?.unwrap_or_default(),
            })
        })
        .map_err(e)?;
    Ok(rows.filter_map(|r| r.ok()).collect())
}

// ---------------------------------------------------------------------------
// 快照
// ---------------------------------------------------------------------------

pub fn save_snapshot(
    conn: &Connection,
    device_id: i64,
    reason: &str,
    plus: &[PluItem],
    now_ms: i64,
) -> DbResult<i64> {
    let payload = serde_json::to_string(plus).map_err(|e| e.to_string())?;
    conn.execute(
        "INSERT INTO scale_plu_snapshot (device_id, ts, reason, plu_count, payload)
         VALUES (?1, ?2, ?3, ?4, ?5)",
        params![device_id, now_ms, reason, plus.len() as i64, payload],
    )
    .map_err(e)?;
    Ok(conn.last_insert_rowid())
}

#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SnapshotMeta {
    pub id: i64,
    pub device_id: i64,
    pub ts: i64,
    pub reason: String,
    pub plu_count: i64,
}

pub fn list_snapshots(conn: &Connection, device_id: Option<i64>, limit: usize) -> DbResult<Vec<SnapshotMeta>> {
    let (sql, args): (String, Vec<i64>) = match device_id {
        Some(id) => (
            "SELECT id, device_id, ts, reason, plu_count FROM scale_plu_snapshot
             WHERE device_id = ?1 ORDER BY id DESC LIMIT ?2".into(),
            vec![id, limit as i64],
        ),
        None => (
            "SELECT id, device_id, ts, reason, plu_count FROM scale_plu_snapshot
             ORDER BY id DESC LIMIT ?1".into(),
            vec![limit as i64],
        ),
    };
    let mut st = conn.prepare(&sql).map_err(e)?;
    let rows = st
        .query_map(rusqlite::params_from_iter(args.iter()), |r| {
            Ok(SnapshotMeta {
                id: r.get(0)?,
                device_id: r.get(1)?,
                ts: r.get(2)?,
                reason: r.get(3)?,
                plu_count: r.get::<_, Option<i64>>(4)?.unwrap_or(0),
            })
        })
        .map_err(e)?;
    Ok(rows.filter_map(|r| r.ok()).collect())
}

pub fn get_snapshot_items(conn: &Connection, snapshot_id: i64) -> DbResult<Vec<PluItem>> {
    let payload: String = conn
        .query_row(
            "SELECT payload FROM scale_plu_snapshot WHERE id = ?1",
            [snapshot_id],
            |r| r.get(0),
        )
        .map_err(e)?;
    serde_json::from_str(&payload).map_err(|e| e.to_string())
}

// ---------------------------------------------------------------------------
// 类别
// ---------------------------------------------------------------------------

pub fn list_categories(conn: &Connection) -> DbResult<Vec<Category>> {
    let mut st = conn
        .prepare("SELECT no, name FROM category ORDER BY no")
        .map_err(e)?;
    let rows = st
        .query_map([], |r| {
            Ok(Category {
                no: r.get(0)?,
                name: r.get::<_, Option<String>>(1)?.unwrap_or_default(),
            })
        })
        .map_err(e)?;
    Ok(rows.filter_map(|r| r.ok()).collect())
}

/// 组装 `expanded` 行（预留给批量任务的扩展），当前未使用但保留类型推导。
#[allow(dead_code)]
fn _batch_error(device_id: i64, plu_no: Option<i32>, msg: &str) -> BatchError {
    BatchError {
        device_id,
        plu_no,
        message: msg.to_string(),
    }
}

// ---------------------------------------------------------------------------
// 标签模板（label_template 表；elements 存 JSON 文本）
// ---------------------------------------------------------------------------

pub fn list_labels(conn: &Connection) -> DbResult<Vec<scaleplex_core::LabelTemplate>> {
    let mut st = conn
        .prepare(
            "SELECT id, name, width_mm, height_mm, elements_json, note FROM label_template ORDER BY id DESC",
        )
        .map_err(e)?;
    let rows = st
        .query_map([], |r| {
            let elements_json: String = r.get::<_, Option<String>>(4)?.unwrap_or_else(|| "[]".into());
            Ok(scaleplex_core::LabelTemplate {
                id: r.get(0)?,
                name: r.get::<_, Option<String>>(1)?.unwrap_or_default(),
                width_mm: r.get::<_, Option<i32>>(2)?.unwrap_or(40),
                height_mm: r.get::<_, Option<i32>>(3)?.unwrap_or(30),
                elements: serde_json::from_str::<Vec<scaleplex_core::LabelElement>>(&elements_json)
                    .unwrap_or_default(),
                note: r.get::<_, Option<String>>(5)?.unwrap_or_default(),
            })
        })
        .map_err(e)?;
    Ok(rows.filter_map(|r| r.ok()).collect())
}

/// 新增（id<=0）或更新标签模板，返回 id。
pub fn save_label(conn: &Connection, t: &scaleplex_core::LabelTemplate) -> DbResult<i64> {
    let json = serde_json::to_string(&t.elements).map_err(|e| e.to_string())?;
    if t.id <= 0 {
        conn.execute(
            "INSERT INTO label_template(name, width_mm, height_mm, elements_json, note) VALUES (?1, ?2, ?3, ?4, ?5)",
            rusqlite::params![t.name, t.width_mm, t.height_mm, json, t.note],
        )
        .map_err(e)?;
        Ok(conn.last_insert_rowid())
    } else {
        conn.execute(
            "UPDATE label_template SET name=?1, width_mm=?2, height_mm=?3, elements_json=?4, note=?5 WHERE id=?6",
            rusqlite::params![t.name, t.width_mm, t.height_mm, json, t.note, t.id],
        )
        .map_err(e)?;
        Ok(t.id)
    }
}

pub fn delete_label(conn: &Connection, id: i64) -> DbResult<()> {
    conn.execute("DELETE FROM label_template WHERE id = ?1", rusqlite::params![id])
        .map_err(e)?;
    Ok(())
}
