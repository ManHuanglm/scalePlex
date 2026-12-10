package com.scaleplex.driver.impl.yousheng

import com.scaleplex.communication.CommEventBus
import com.scaleplex.communication.Transport
import com.scaleplex.communication.TransportFactory
import com.scaleplex.core.model.BatchError
import com.scaleplex.core.model.BatchResult
import com.scaleplex.core.model.PluItem
import com.scaleplex.core.model.ScaleBrand
import com.scaleplex.core.model.ScaleDevice
import com.scaleplex.core.model.TradeRecord
import com.scaleplex.driver.api.AbstractScaleDriver
import com.scaleplex.driver.api.ScaleStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDateTime

/**
 * 友声 YouSheng 条码秤驱动 —— **原生 TXT 协议**实现（零 DLL 依赖）。
 *
 * 通讯口 **33581**（真机 192.168.3.189 标定）。33571 也能 TCP 连上但不解析协议，
 * 早期按它标定导致"软件显示下发成功、秤里没有商品"——现在在线判定走真实握手，
 * 且所有写操作都回读校验，这类假成功无法再发生。
 *
 * 协议细节见 [YouShengTxtProtocol]（帧格式、`<整数>,<小数位数>` 数值编码、字符集声明）。
 * 与旧实现（官方 32 位 JHScale.dll + YouShengBridge.exe 子进程）相比：
 * - 不再需要 `tools/yousheng` 工具目录、不受 32 位进程限制，Linux/macOS 也能跑；
 * - 字符集按握手 `INA` 字段动态选择（本机 UTF-8），**中文品名不再写 GBK 造成秤面乱码**；
 * - 回收 PLU / 读流水此前被判定为"固件未开放"，实测是端口用错——原生协议两条都能正常拿到。
 *
 * 会话策略：固件只允许单连接，因此每次操作新建一个短连接、用完即关；
 * 同设备的并发由 `ScaleService` 的设备锁串行化。
 */
class YouShengDriver(
    private val device: ScaleDevice,
) : AbstractScaleDriver() {

    override val brand: ScaleBrand = ScaleBrand.YOUSHENG

    /** 保留给接口约定／原始报文日志；实际收发由 [YouShengTxtSession] 的短连接完成。 */
    override val transport: Transport =
        TransportFactory.create(device, CommEventBus())

    /** 原生协议上传类命令可用（回收 PLU / 读流水），UI 不再提示"本机型不支持上传"。 */
    override val supportsUpload: Boolean = true

    /** 在线判定 = 真实协议握手（`UPL INF` → `END INF`），不是 TCP connect。 */
    override suspend fun getStatus(): Result<ScaleStatus> = runCatching {
        val info = session { it.info }
        ScaleStatus(
            online = true,
            model = info.model.ifBlank { device.model },
            firmware = info.firmware,
            channel = "TXT:${device.port}",
            channelDetail = "原生 TXT 协议 info 握手成功",
        )
    }

    /** 会话即连即断，connect 语义化为"探测一次"。 */
    override suspend fun connect(): Result<Unit> = getStatus().map { }

    override suspend fun disconnect(): Result<Unit> = Result.success(Unit)

    override suspend fun downloadPlu(plu: PluItem): Result<Unit> =
        downloadPluBatch(listOf(plu)).map { }

    /**
     * PLU 批量下发 + **回读校验**。
     *
     * 协议对下发没有 ACK（这是"假成功"的根源），因此在**新会话**里把秤内 PLU 全量读回，
     * 逐个比对本次货号；缺一条就在 [BatchResult.errors] 里点名，绝不上报成功。
     */
    override suspend fun downloadPluBatch(list: List<PluItem>): Result<BatchResult> = runCatching {
        if (list.isEmpty()) return@runCatching BatchResult.ok(0)
        val lines = list.map(YouShengTxtProtocol::encodePlu)
        session { it.writePlus(lines) }

        // 回读校验（协议安全前提）：同一 TCP 会话是严格的「请求-应答」，不能在同一 socket 上
        // 并发发多个 readPlu —— 应答会串包。因此只做两种安全策略：
        //  · 小批量：逐条按货号回读（单条 ~70ms）
        //  · 大批量：一次 readPlu(0) 取全量再本地比对，把 N 次往返压成 1 次
        //    （976 条约 68s → 一次约 23s），且不引入并发连接（友声固件单连接）。
        val found: Map<Int, List<PluItem>> = if (list.size >= 24) {
            session { s -> s.readPlus().groupBy { it.pluNo } }
        } else {
            session { s -> list.map { it.pluNo to s.readPlu(it.pluNo) } }.toMap()
        }
        val missing = list.filter { found[it.pluNo].isNullOrEmpty() }
        if (missing.isEmpty()) {
            log.info("YouSheng 下发 {} 条，逐条回读校验通过", list.size)
            BatchResult.ok(list.size)
        } else {
            log.warn("YouSheng 下发 {} 条，回读缺 {}", list.size, missing.map { it.pluNo })
            BatchResult(
                total = list.size,
                success = list.size - missing.size,
                failed = missing.size,
                errors = missing.map {
                    BatchError(deviceId = device.id, pluNo = it.pluNo, message = "秤内回读不到该货号（下发未落库）")
                },
            )
        }
    }

    /** PLU 回收（`UPL PLU 0`，真机 16~18 条正常）。 */
    override suspend fun uploadPlu(): Result<List<PluItem>> = runCatching {
        session { it.readPlus() }
    }

    /** 删除单个 PLU，并按货号回读确认已消失。 */
    override suspend fun deletePlu(pluNo: Int): Result<Unit> = runCatching {
        session { it.deletePlu(pluNo) }
        val still = session { s -> s.readPlu(pluNo).isNotEmpty() }
        check(!still) { "删除后秤内仍能读到 PLU $pluNo" }
    }

    /** 清空秤内全部 PLU，并回读确认。 */
    override suspend fun deleteAllPlu(): Result<Unit> = runCatching {
        session { it.deletePlu(0) }
        val left = session { s -> s.readPlus().size }
        check(left == 0) { "清空后秤内仍有 $left 条 PLU" }
    }

    /** 校时：写入后回读，偏差需在 120s 内。 */
    override suspend fun syncTime(): Result<Unit> = runCatching {
        val now = LocalDateTime.now()
        val readBack = session { s ->
            s.writeTime(now)
            s.readTime(READ_TIME_TIMEOUT_MS)
        } ?: error("校时后回读时间为空")
        val scaleTime = toLocalDateTime(readBack)
        check(YouShengTxtProtocol.closeEnough(scaleTime, now)) {
            "校时回读偏差过大：秤端 $scaleTime，本机 $now"
        }
        log.info("YouSheng 校时完成：秤端 {} 本机 {}", scaleTime, now)
    }

    /** 读秤内时间。 */
    override suspend fun readTime(): Result<LocalDateTime> = runCatching {
        val t = session { it.readTime(READ_TIME_TIMEOUT_MS) } ?: error("友声读时间失败：应答无 TIM 行")
        toLocalDateTime(t)
    }

    /** 读流水（`UPL REP 1`，真机 20+ 条正常）。 */
    override suspend fun readTradeLog(): Result<List<TradeRecord>> = runCatching {
        session { it.readReports() }
    }

    /** 清空流水，并回读确认。 */
    override suspend fun clearTradeLog(): Result<Unit> = runCatching {
        session { it.clearReports() }
        val left = session { s -> s.readReports().size }
        check(left == 0) { "清空后秤内仍有 $left 条流水" }
    }

    // ---- 会话 ----

    /**
     * 打开一个短连接会话执行 [block]，结束后必定关闭。
     * 固件单连接限制下，一个会话只做一件事，避免心跳/下发互相踩连接。
     */
    private suspend fun <T> session(block: (YouShengTxtSession) -> T): T = withContext(Dispatchers.IO) {
        val s = YouShengTxtSession(device.ip, effectivePort())
        try {
            s.open()
            block(s)
        } catch (e: Exception) {
            log.debug("YouSheng 会话失败 {}:{} - {}", device.ip, effectivePort(), e.message)
            throw e
        } finally {
            s.close()
        }
    }

    private fun effectivePort(): Int = device.port.takeIf { it > 0 } ?: ScaleBrand.YOUSHENG.defaultPort

    private fun toLocalDateTime(p: List<Int>): LocalDateTime =
        LocalDateTime.of(p[0], p[1], p[2], p[3], p[4], p[5])

    companion object {
        private val log = org.slf4j.LoggerFactory.getLogger(YouShengDriver::class.java)

        /** 读时间应答超时（真机 ~60ms，留足慢包余量）。 */
        private const val READ_TIME_TIMEOUT_MS = 8000
    }
}
