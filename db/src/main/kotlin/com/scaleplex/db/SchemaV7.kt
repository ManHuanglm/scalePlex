package com.scaleplex.db

import java.sql.Connection

/**
 * V7：写操作安全网与运维可观测性。
 *
 * - `scale_plu_snapshot`：下发/删除/清空前保存的**秤端** PLU 全量副本，用于一键回滚。
 *   与 `Database.backupTo`（备份本地库）不同，本地库与秤端经常不一致，只有秤端副本
 *   才能精确恢复原状（2026-11-30 ClearData 误清空 976 条事故的直接教训）。
 * - `deploy_task`：下发任务历史，重启后仍可查看/重试/取消（此前只存在 AppState 内存里）。
 * - `trade_push_raw`：托利多秤端主动推送的原始报文留档，便于在没有样机时补齐解析器。
 */
object SchemaV7 {

    fun apply(c: Connection) {
        c.createStatement().use { st ->
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS scale_plu_snapshot (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    device_id INTEGER NOT NULL,
                    ts INTEGER NOT NULL,
                    reason TEXT NOT NULL,
                    plu_count INTEGER NOT NULL,
                    payload TEXT NOT NULL
                )""",
            )
            st.executeUpdate(
                "CREATE INDEX IF NOT EXISTS idx_snapshot_device_ts ON scale_plu_snapshot(device_id, ts DESC)",
            )
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS deploy_task (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts INTEGER NOT NULL,
                    device_ids TEXT NOT NULL,
                    plu_count INTEGER NOT NULL,
                    status TEXT NOT NULL,
                    total INTEGER DEFAULT 0,
                    success INTEGER DEFAULT 0,
                    failed INTEGER DEFAULT 0,
                    detail TEXT DEFAULT ''
                )""",
            )
            st.executeUpdate(
                """CREATE TABLE IF NOT EXISTS trade_push_raw (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts INTEGER NOT NULL,
                    source_ip TEXT DEFAULT '',
                    source_port INTEGER DEFAULT 0,
                    payload_hex TEXT NOT NULL,
                    parsed INTEGER DEFAULT 0
                )""",
            )
            st.executeUpdate(
                "CREATE INDEX IF NOT EXISTS idx_trade_push_ts ON trade_push_raw(ts DESC)",
            )
        }
    }
}
