use rusqlite::Connection;

/// SQLite schema 迁移（对齐 Kotlin `Database.kt` + `SchemaV1..V8`，`PRAGMA user_version` 控制）。
///
/// 迁移到版本 **8**，DDL 与原实现保持一致，因此新旧版本可以共用同一份 `scaleplex.db`。
pub const SCHEMA_VERSION: i64 = 8;

pub fn migrate(conn: &Connection) -> rusqlite::Result<()> {
    let v: i64 = conn.query_row("PRAGMA user_version", [], |r| r.get(0))?;
    if v >= SCHEMA_VERSION {
        return Ok(());
    }
    if v < 1 {
        v1(conn)?;
    }
    if v < 2 {
        v2(conn)?;
    }
    if v < 3 {
        v3(conn)?;
    }
    if v < 4 {
        v4(conn)?;
    }
    if v < 5 {
        v5(conn)?;
    }
    if v < 6 {
        v6(conn)?;
    }
    if v < 7 {
        v7(conn)?;
    }
    if v < 8 {
        v8(conn)?;
    }
    conn.pragma_update(None, "user_version", SCHEMA_VERSION)?;
    Ok(())
}

fn has_column(conn: &Connection, table: &str, col: &str) -> bool {
    let sql = format!("PRAGMA table_info({table})");
    let Ok(mut st) = conn.prepare(&sql) else {
        return false;
    };
    let Ok(rows) = st.query_map([], |r| r.get::<_, String>(1)) else {
        return false;
    };
    let cols: Vec<String> = rows.filter_map(|r| r.ok()).collect();
    cols.iter().any(|c| c == col)
}

fn v1(conn: &Connection) -> rusqlite::Result<()> {
    let ddl = [
        "CREATE TABLE IF NOT EXISTS scale_group (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            name TEXT NOT NULL,
            note TEXT DEFAULT ''
        )",
        "CREATE TABLE IF NOT EXISTS scale_device (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            name TEXT NOT NULL,
            brand TEXT NOT NULL,
            model TEXT DEFAULT '',
            comm_type TEXT NOT NULL DEFAULT 'udp',
            ip TEXT DEFAULT '',
            port INTEGER DEFAULT 1111,
            serial_port TEXT DEFAULT 'COM1',
            baud INTEGER DEFAULT 9600,
            data_bits INTEGER DEFAULT 8,
            parity INTEGER DEFAULT 0,
            stop_bits INTEGER DEFAULT 1,
            connect_timeout INTEGER DEFAULT 3000,
            read_timeout INTEGER DEFAULT 2000,
            retries INTEGER DEFAULT 3,
            group_id INTEGER DEFAULT 0,
            enabled INTEGER DEFAULT 1,
            note TEXT DEFAULT ''
        )",
        "CREATE TABLE IF NOT EXISTS plu (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            plu_no INTEGER NOT NULL,
            name TEXT DEFAULT '',
            name_en TEXT DEFAULT '',
            weight_flag INTEGER DEFAULT 0,
            main_group INTEGER DEFAULT 997,
            unit_price INTEGER DEFAULT 0,
            cost INTEGER DEFAULT 0,
            tare INTEGER DEFAULT 0,
            qty INTEGER DEFAULT 0,
            barcode_type INTEGER DEFAULT 0,
            barcode_format INTEGER DEFAULT 0,
            flag_data TEXT DEFAULT '',
            bar_right_data_type INTEGER DEFAULT 0,
            ean_code TEXT DEFAULT '',
            multi_barcode TEXT DEFAULT '',
            used_by_date INTEGER DEFAULT 0,
            sell_by_date INTEGER DEFAULT 0,
            packed_date INTEGER DEFAULT 0,
            label1_format INTEGER DEFAULT 0,
            label2_format INTEGER DEFAULT 0,
            place_no INTEGER DEFAULT 0,
            tax_rate_no INTEGER DEFAULT 0,
            commodity_json TEXT DEFAULT '[]',
            ingredient_json TEXT DEFAULT '[]',
            special_msg_json TEXT DEFAULT '[]',
            label_template_id INTEGER,
            hot_key INTEGER DEFAULT 0,
            enabled INTEGER DEFAULT 1,
            updated_at INTEGER DEFAULT 0,
            UNIQUE(plu_no)
        )",
        "CREATE TABLE IF NOT EXISTS label_template (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            name TEXT NOT NULL,
            width_mm INTEGER DEFAULT 40,
            height_mm INTEGER DEFAULT 30,
            elements_json TEXT DEFAULT '[]',
            note TEXT DEFAULT ''
        )",
        "CREATE TABLE IF NOT EXISTS trade_log_local (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            device_id INTEGER NOT NULL,
            record_no INTEGER DEFAULT 0,
            ts TEXT,
            plu_no INTEGER DEFAULT 0,
            plu_name TEXT DEFAULT '',
            weight INTEGER DEFAULT 0,
            unit_price INTEGER DEFAULT 0,
            amount INTEGER DEFAULT 0,
            operator TEXT DEFAULT ''
        )",
        "CREATE TABLE IF NOT EXISTS app_config (
            key TEXT PRIMARY KEY,
            value TEXT
        )",
        "CREATE TABLE IF NOT EXISTS operation_log (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            ts INTEGER NOT NULL,
            actor TEXT DEFAULT '',
            action TEXT NOT NULL,
            device_id INTEGER,
            detail TEXT DEFAULT '',
            success INTEGER DEFAULT 1
        )",
        "CREATE INDEX IF NOT EXISTS idx_plu_no ON plu(plu_no)",
        "CREATE INDEX IF NOT EXISTS idx_plu_name ON plu(name)",
        "CREATE INDEX IF NOT EXISTS idx_trade_device ON trade_log_local(device_id)",
        "CREATE INDEX IF NOT EXISTS idx_trade_ts ON trade_log_local(ts)",
    ];
    for sql in ddl {
        conn.execute(sql, [])?;
    }
    let count: i64 = conn.query_row("SELECT COUNT(*) FROM scale_group", [], |r| r.get(0))?;
    if count == 0 {
        conn.execute(
            "INSERT INTO scale_group (name, note) VALUES (?1, ?2)",
            ["默认分组", "Default group"],
        )?;
    }
    Ok(())
}

fn v2(conn: &Connection) -> rusqlite::Result<()> {
    for sql in [
        "ALTER TABLE plu ADD COLUMN unit INTEGER DEFAULT 0",
        "ALTER TABLE plu ADD COLUMN member_price INTEGER DEFAULT 0",
        "ALTER TABLE plu ADD COLUMN special_price INTEGER DEFAULT 0",
    ] {
        let _ = conn.execute(sql, []);
    }
    Ok(())
}

fn v3(conn: &Connection) -> rusqlite::Result<()> {
    conn.execute(
        "CREATE TABLE IF NOT EXISTS category (
            no INTEGER PRIMARY KEY,
            name TEXT NOT NULL DEFAULT ''
        )",
        [],
    )?;
    let _ = conn.execute("ALTER TABLE plu ADD COLUMN shelf_life_unit INTEGER DEFAULT 0", []);
    Ok(())
}

fn v4(conn: &Connection) -> rusqlite::Result<()> {
    let _ = conn.execute(
        "ALTER TABLE label_template ADD COLUMN label_system TEXT DEFAULT 'GENERIC'",
        [],
    );
    Ok(())
}

fn v5(conn: &Connection) -> rusqlite::Result<()> {
    for sql in [
        "ALTER TABLE plu ADD COLUMN allow_markdown INTEGER DEFAULT 0",
        "ALTER TABLE plu ADD COLUMN allow_discount INTEGER DEFAULT 0",
        "ALTER TABLE plu ADD COLUMN tare_price_flag INTEGER DEFAULT 0",
        "ALTER TABLE plu ADD COLUMN extra_text_no INTEGER DEFAULT 0",
        "ALTER TABLE plu ADD COLUMN packed_date_print INTEGER DEFAULT 0",
        "ALTER TABLE plu ADD COLUMN packed_date_unit INTEGER DEFAULT 0",
        "ALTER TABLE plu ADD COLUMN print_packed_date INTEGER DEFAULT 0",
        "ALTER TABLE plu ADD COLUMN shelf_life_print INTEGER DEFAULT 0",
        "ALTER TABLE plu ADD COLUMN print_shelf_life_date INTEGER DEFAULT 0",
    ] {
        let _ = conn.execute(sql, []);
    }
    Ok(())
}

fn v6(conn: &Connection) -> rusqlite::Result<()> {
    // 友声数据口修正：33571 → 33581（33571 能连但秤不认 TXT 协议）
    conn.execute(
        "UPDATE scale_device SET port = 33581 WHERE brand = 'yousheng' AND port = 33571",
        [],
    )?;
    Ok(())
}

fn v7(conn: &Connection) -> rusqlite::Result<()> {
    for sql in [
        "CREATE TABLE IF NOT EXISTS scale_plu_snapshot (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            device_id INTEGER NOT NULL,
            ts INTEGER NOT NULL,
            reason TEXT NOT NULL,
            plu_count INTEGER NOT NULL,
            payload TEXT NOT NULL
        )",
        "CREATE INDEX IF NOT EXISTS idx_snapshot_device_ts ON scale_plu_snapshot(device_id, ts DESC)",
        "CREATE TABLE IF NOT EXISTS deploy_task (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            ts INTEGER NOT NULL,
            device_ids TEXT NOT NULL,
            plu_count INTEGER NOT NULL,
            status TEXT NOT NULL,
            total INTEGER DEFAULT 0,
            success INTEGER DEFAULT 0,
            failed INTEGER DEFAULT 0,
            detail TEXT DEFAULT ''
        )",
        "CREATE TABLE IF NOT EXISTS trade_push_raw (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            ts INTEGER NOT NULL,
            source_ip TEXT DEFAULT '',
            source_port INTEGER DEFAULT 0,
            payload_hex TEXT NOT NULL,
            parsed INTEGER DEFAULT 0
        )",
        "CREATE INDEX IF NOT EXISTS idx_trade_push_ts ON trade_push_raw(ts DESC)",
    ] {
        conn.execute(sql, [])?;
    }
    Ok(())
}

fn v8(conn: &Connection) -> rusqlite::Result<()> {
    if !has_column(conn, "trade_push_raw", "proto") {
        let _ = conn.execute("ALTER TABLE trade_push_raw ADD COLUMN proto TEXT DEFAULT 'TCP'", []);
    }
    if !has_column(conn, "trade_push_raw", "frame_type") {
        let _ = conn.execute("ALTER TABLE trade_push_raw ADD COLUMN frame_type TEXT DEFAULT ''", []);
    }
    conn.execute(
        "CREATE TABLE IF NOT EXISTS arts_device_publish (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            ts INTEGER NOT NULL,
            source_ip TEXT NOT NULL,
            source_port INTEGER DEFAULT 0,
            device_id TEXT DEFAULT '',
            model_name TEXT DEFAULT '',
            serial_number TEXT DEFAULT '',
            firmware_version TEXT DEFAULT '',
            device_no INTEGER DEFAULT 0,
            department_id INTEGER DEFAULT 0,
            ip_address TEXT DEFAULT '',
            tcp_port INTEGER DEFAULT 0,
            device_time TEXT DEFAULT '',
            time_since_set INTEGER DEFAULT 0,
            raw_length INTEGER DEFAULT 0,
            UNIQUE(source_ip, device_id)
        )",
        [],
    )?;
    conn.execute(
        "CREATE INDEX IF NOT EXISTS idx_arts_publish_ts ON arts_device_publish(ts DESC)",
        [],
    )?;
    Ok(())
}
