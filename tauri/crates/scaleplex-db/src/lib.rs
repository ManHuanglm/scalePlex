pub mod dao;
pub mod schema;

use rusqlite::Connection;
use std::path::Path;

/// 打开（或创建）SQLite 数据库并迁移到最新 schema。
///
/// 与旧 Kotlin 版共用同一份文件（默认 `<data_dir>/scaleplex.db`）。
pub fn open(path: &Path) -> Result<Connection, String> {
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent).map_err(|e| format!("创建数据目录失败: {e}"))?;
    }
    let conn = Connection::open(path).map_err(|e| e.to_string())?;
    let _ = conn.pragma_update(None, "journal_mode", "WAL");
    let _ = conn.pragma_update(None, "foreign_keys", "ON");
    schema::migrate(&conn).map_err(|e| format!("数据库迁移失败: {e}"))?;
    Ok(conn)
}

#[cfg(test)]
mod tests {
    use super::*;
    use scaleplex_core::{PluItem, ScaleBrand, ScaleDevice};

    fn mem() -> Connection {
        let c = Connection::open_in_memory().unwrap();
        schema::migrate(&c).unwrap();
        c
    }

    #[test]
    fn migrates_to_v8_and_is_idempotent() {
        let c = mem();
        let v: i64 = c.query_row("PRAGMA user_version", [], |r| r.get(0)).unwrap();
        assert_eq!(schema::SCHEMA_VERSION, v);
        // 再跑一次不应报错
        schema::migrate(&c).unwrap();
        let n: i64 = c.query_row("SELECT COUNT(*) FROM scale_group", [], |r| r.get(0)).unwrap();
        assert_eq!(1, n);
    }

    #[test]
    fn device_crud() {
        let c = mem();
        let mut d = ScaleDevice {
            name: "150".into(),
            brand: ScaleBrand::Dahua,
            ip: "192.168.0.150".into(),
            port: 4001,
            ..Default::default()
        };
        let id = dao::insert_device(&c, &d).unwrap();
        assert!(id > 0);
        d.id = id;
        d.name = "大华150".into();
        dao::update_device(&c, &d).unwrap();
        let got = dao::list_devices(&c).unwrap();
        assert_eq!(1, got.len());
        assert_eq!("大华150", got[0].name);
        assert_eq!(ScaleBrand::Dahua, got[0].brand);
        assert_eq!(4001, got[0].port);
        dao::delete_device(&c, id).unwrap();
        assert!(dao::list_devices(&c).unwrap().is_empty());
    }

    #[test]
    fn plu_upsert_and_read_back() {
        let c = mem();
        let mut p = PluItem {
            plu_no: 1,
            name: "苹果".into(),
            unit_price: 1990,
            weight_flag: 0,
            ..Default::default()
        };
        dao::upsert_plu(&c, &p, 1).unwrap();
        p.name = "红富士".into();
        dao::upsert_plu(&c, &p, 2).unwrap();
        let got = dao::list_plus(&c).unwrap();
        assert_eq!(1, got.len());
        assert_eq!("红富士", got[0].name);
        assert_eq!(1, got[0].plu_no);
        assert_eq!(1990, got[0].unit_price);
    }

    #[test]
    fn legacy_db_with_user_version_8_is_untouched() {
        // 模拟旧版 Kotlin 建好的库：user_version=8 且已有表
        let c = mem();
        c.execute(
            "INSERT INTO scale_device (name, brand, comm_type, ip, port) VALUES ('旧秤','mettler_toledo','tcp','192.168.0.66',3001)",
            [],
        )
        .unwrap();
        schema::migrate(&c).unwrap();
        let list = dao::list_devices(&c).unwrap();
        assert_eq!(1, list.len());
        assert_eq!("192.168.0.66", list[0].ip);
    }

    #[test]
    fn trades_replace_semantics() {
        use scaleplex_core::TradeRecord;
        let c = mem();
        let r1 = TradeRecord { device_id: 1, record_no: 1, plu_no: 9, weight: 500, unit_price: 100, amount: 50, ..Default::default() };
        dao::replace_device_trades(&c, 1, std::slice::from_ref(&r1)).unwrap();
        dao::replace_device_trades(&c, 1, &[r1.clone(), TradeRecord { record_no: 2, ..r1.clone() }]).unwrap();
        let got = dao::list_trades(&c, Some(1), 100).unwrap();
        assert_eq!(2, got.len(), "整批替换语义：重复读取不产生重复行");
    }
}
