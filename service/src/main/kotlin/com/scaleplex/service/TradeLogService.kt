package com.scaleplex.service

import com.scaleplex.core.model.TradeRecord
import com.scaleplex.db.Database
import com.scaleplex.db.dao.TradeLogDao

/** Transaction log service: read from scales, store locally, query, clear. */
class TradeLogService(private val db: Database) {
    private val dao = TradeLogDao(db)

    /**
     * 保存一次回读结果：**整批替换**该秤的本地缓存。
     * 驱动回读的都是秤内全量流水，若改成追加，重复点击「读取流水」会出现重复行。
     */
    fun store(deviceId: Long, records: List<TradeRecord>): Int = dao.replaceBatch(deviceId, records)

    /** 追加写入（仅用于增量导入等场景，常规回读请用 [store]）。 */
    fun append(deviceId: Long, records: List<TradeRecord>): Int = dao.insertBatch(deviceId, records)

    fun query(deviceId: Long? = null, from: String? = null, to: String? = null,
              pluNo: Int? = null, page: Int = 0, pageSize: Int = 100): List<TradeRecord> =
        dao.query(deviceId, from, to, pluNo, page, pageSize)

    fun clearDevice(deviceId: Long) = dao.clearDevice(deviceId)
    fun clearAll() = dao.clearAll()
}
