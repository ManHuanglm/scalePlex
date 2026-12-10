package com.scaleplex.db.dao

import com.scaleplex.db.Database
import com.scaleplex.db.exec
import com.scaleplex.db.insert
import com.scaleplex.db.query

/** 一条持久化的下发任务历史（重启后仍在，支持失败重试）。 */
data class DeployTaskRow(
    val id: Long,
    val ts: Long,
    val deviceIds: List<Long>,
    val pluNos: List<Int>,
    val status: String,
    val total: Int,
    val success: Int,
    val failed: Int,
    val detail: String,
) {
    val hasFailures: Boolean get() = failed > 0
}

class DeployTaskDao(private val db: Database) {

    private fun map(rs: java.sql.ResultSet): DeployTaskRow = DeployTaskRow(
        id = rs.getLong("id"),
        ts = rs.getLong("ts"),
        deviceIds = (rs.getString("device_ids") ?: "").split(',').mapNotNull { it.toLongOrNull() },
        pluNos = (rs.getString("detail") ?: "")
            .substringAfter("plus=", "")
            .substringBefore(';')
            .split(',').mapNotNull { it.toIntOrNull() },
        status = rs.getString("status") ?: "",
        total = rs.getInt("total"),
        success = rs.getInt("success"),
        failed = rs.getInt("failed"),
        detail = rs.getString("detail") ?: "",
    )

    fun save(
        deviceIds: List<Long>,
        pluNos: List<Int>,
        total: Int,
        success: Int,
        failed: Int,
        status: String = if (failed > 0) "PARTIAL" else "DONE",
        detail: String = "",
    ): Long = db.withDb { c ->
        val d = "plus=${pluNos.joinToString(",")};$detail"
        val id = c.insert(
            "INSERT INTO deploy_task (ts,device_ids,plu_count,status,total,success,failed,detail) VALUES (?,?,?,?,?,?,?,?)",
            System.currentTimeMillis(), deviceIds.joinToString(","), pluNos.size, status,
            total, success, failed, d,
        )
        c.exec(
            """DELETE FROM deploy_task WHERE id NOT IN
               (SELECT id FROM deploy_task ORDER BY ts DESC, id DESC LIMIT 200)""",
        )
        id
    }

    fun get(id: Long): DeployTaskRow? = db.withDb { c ->
        c.query("SELECT * FROM deploy_task WHERE id=?", id, mapper = ::map).firstOrNull()
    }

    fun list(limit: Int = 50): List<DeployTaskRow> = db.withDb { c ->
        c.query("SELECT * FROM deploy_task ORDER BY ts DESC, id DESC LIMIT ?", limit, mapper = ::map)
    }
}
