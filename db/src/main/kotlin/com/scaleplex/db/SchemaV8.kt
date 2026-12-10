package com.scaleplex.db

import java.sql.Connection

/**
 * V8：托利多流水推送接收器的协议化留档。
 *
 * 2026-12-01 现场真实抓包（UDP 2305）证明：秤端主动推的是 ARTS XML，
 * 旧接收器只监听 TCP 所以一帧都收不到。本次补齐：
 * - `trade_push_raw.proto` / `frame_type`：区分 TCP/UDP 与 Publish/Trade/Unknown，
 *   避免高频设备发布帧把流水留档淹没，也便于按协议筛选。
 * - `arts_device_publish`：每台秤只保留最新一条 `NetworkExploration Publish`
 *   （MAC / 型号 / 序列号 / 秤号 / IP / 秤端时间），作为设备发现与在线佐证。
 */
object SchemaV8 {

    fun apply(c: Connection) {
        c.createStatement().use { st ->
            // SQLite 的 ADD COLUMN 不支持 IF NOT EXISTS，先查列再决定，迁移可重复执行。
            val cols = mutableSetOf<String>()
            st.executeQuery("PRAGMA table_info(trade_push_raw)").use { rs ->
                while (rs.next()) cols += rs.getString("name").lowercase()
            }
            if ("proto" !in cols) {
                st.executeUpdate("ALTER TABLE trade_push_raw ADD COLUMN proto TEXT DEFAULT 'TCP'")
            }
            if ("frame_type" !in cols) {
                st.executeUpdate("ALTER TABLE trade_push_raw ADD COLUMN frame_type TEXT DEFAULT ''")
            }
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS arts_device_publish (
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
                )""",
            )
            st.executeUpdate(
                "CREATE INDEX IF NOT EXISTS idx_arts_publish_ts ON arts_device_publish(ts DESC)",
            )
        }
    }
}
