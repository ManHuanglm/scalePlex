package com.scaleplex.db.dao

import com.scaleplex.core.model.PluItem
import com.scaleplex.db.Database
import com.scaleplex.db.PluSnapshotCodec
import com.scaleplex.db.exec
import com.scaleplex.db.insert
import com.scaleplex.db.query

/** 一台秤在某次写操作前的完整 PLU 副本。 */
data class PluSnapshot(
    val id: Long,
    val deviceId: Long,
    val ts: Long,
    val reason: String,
    val pluCount: Int,
    val payload: String,
) {
    val items: List<PluItem> get() = PluSnapshotCodec.decode(payload)
}

/**
 * 秤端快照存取。每台设备只保留最近 [KEEP_PER_DEVICE] 份，避免 976 条 PLU 的快照
 * 反复写入把数据库撑大；回滚前会自动再存一份"回滚前状态"，防止回滚本身把情况弄更糟。
 */
class SnapshotDao(private val db: Database) {

    companion object {
        const val KEEP_PER_DEVICE = 10
    }

    private fun map(rs: java.sql.ResultSet) = PluSnapshot(
        id = rs.getLong("id"),
        deviceId = rs.getLong("device_id"),
        ts = rs.getLong("ts"),
        reason = rs.getString("reason") ?: "",
        pluCount = rs.getInt("plu_count"),
        payload = rs.getString("payload") ?: "",
    )

    fun save(deviceId: Long, reason: String, items: List<PluItem>): Long = db.withDb { c ->
        val id = c.insert(
            "INSERT INTO scale_plu_snapshot (device_id,ts,reason,plu_count,payload) VALUES (?,?,?,?,?)",
            deviceId, System.currentTimeMillis(), reason, items.size, PluSnapshotCodec.encode(items),
        )
        c.exec(
            """DELETE FROM scale_plu_snapshot WHERE device_id=? AND id NOT IN
               (SELECT id FROM scale_plu_snapshot WHERE device_id=? ORDER BY ts DESC, id DESC LIMIT ?)""",
            deviceId, deviceId, KEEP_PER_DEVICE,
        )
        id
    }

    fun get(id: Long): PluSnapshot? = db.withDb { c ->
        c.query("SELECT * FROM scale_plu_snapshot WHERE id=?", id, mapper = ::map).firstOrNull()
    }

    fun latest(deviceId: Long): PluSnapshot? = db.withDb { c ->
        c.query(
            "SELECT * FROM scale_plu_snapshot WHERE device_id=? ORDER BY ts DESC, id DESC LIMIT 1",
            deviceId, mapper = ::map,
        ).firstOrNull()
    }

    fun list(deviceId: Long? = null, limit: Int = 50): List<PluSnapshot> = db.withDb { c ->
        if (deviceId == null) {
            c.query("SELECT * FROM scale_plu_snapshot ORDER BY ts DESC, id DESC LIMIT ?", limit, mapper = ::map)
        } else {
            c.query(
                "SELECT * FROM scale_plu_snapshot WHERE device_id=? ORDER BY ts DESC, id DESC LIMIT ?",
                deviceId, limit, mapper = ::map,
            )
        }
    }

    fun delete(id: Long): Int = db.withDb { c -> c.exec("DELETE FROM scale_plu_snapshot WHERE id=?", id) }

    fun count(): Int = db.withDb { c ->
        c.query("SELECT COUNT(*) n FROM scale_plu_snapshot") { rs -> rs.getInt("n") }.firstOrNull() ?: 0
    }
}
