package com.scaleplex.driver.api

import com.scaleplex.communication.Transport
import com.scaleplex.core.model.BatchResult
import com.scaleplex.core.model.LabelTemplate
import com.scaleplex.core.model.PluItem
import com.scaleplex.core.model.TradeRecord

/**
 * The single contract every scale brand driver implements. The UI and services
 * talk only to this interface; adding a new brand means adding a new
 * implementation and registering it with [ScaleDriverFactory] — no UI changes.
 *
 * Methods are suspending and are expected to perform their own retry / timeout
 * handling through the underlying [Transport].
 */
interface IScaleDriver {
    /** Brand identifier this driver serves. */
    val brand: com.scaleplex.core.model.ScaleBrand

    /** Underlying transport; the service layer sets this before connecting. */
    val transport: Transport

    /**
     * 秤端是否支持"上传类"命令（回收 PLU / 读取流水）。
     *
     * 少数固件（友声 JH 系列）只接受下发，上传命令返回成功但恒为空集：此时"0 条"不代表
     * 秤上没有数据，而是本机型不支持回收。UI 据此区分两种含义，避免误判。
     */
    val supportsUpload: Boolean get() = true

    suspend fun connect(): Result<Unit>
    suspend fun disconnect(): Result<Unit>

    suspend fun getStatus(): Result<ScaleStatus>

    /** Push a single PLU to the scale. */
    suspend fun downloadPlu(plu: PluItem): Result<Unit>

    /** Push a batch of PLUs. Drivers should reuse the connection and report per-record errors. */
    suspend fun downloadPluBatch(list: List<PluItem>): Result<BatchResult>

    suspend fun deletePlu(pluNo: Int): Result<Unit>
    suspend fun deleteAllPlu(): Result<Unit>

    /** Read PLUs stored on the scale (reverse sync scale -> software). */
    suspend fun uploadPlu(): Result<List<PluItem>>

    /** Read label formats defined on the scale (reverse sync scale -> software). */
    suspend fun readLabelFormats(): Result<List<LabelTemplate>>

    /** Synchronize the scale's real-time clock to the host time. */
    suspend fun syncTime(): Result<Unit>

    /** Read the scale's real-time clock (unsupported protocols return failure). */
    suspend fun readTime(): Result<java.time.LocalDateTime>

    /** Download a label template / format definition. */
    suspend fun downloadLabelTemplate(template: LabelTemplate): Result<Unit>

    /** Read trade (transaction) records from the scale. */
    suspend fun readTradeLog(): Result<List<TradeRecord>>

    /** Erase trade records stored on the scale. */
    suspend fun clearTradeLog(): Result<Unit>
}
