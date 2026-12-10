package com.scaleplex.driver.impl.digi

import com.scaleplex.communication.Transport
import com.scaleplex.core.model.BatchError
import com.scaleplex.core.model.BatchResult
import com.scaleplex.core.model.LabelTemplate
import com.scaleplex.core.model.PluItem
import com.scaleplex.core.model.ScaleBrand
import com.scaleplex.core.model.ScaleDevice
import com.scaleplex.core.model.TradeRecord
import com.scaleplex.driver.api.AbstractScaleDriver
import com.scaleplex.driver.api.ScaleStatus
import kotlinx.coroutines.Dispatchers
import org.slf4j.LoggerFactory
import kotlinx.coroutines.withContext
import java.io.File

/**
 * DIGI 寺冈 SM 系列驱动 v2 —— 基于官方工具链（information/寺冈开发包(接口)）：
 *
 * - PLU 下发：`SMScale.dll`（`DownloadPLUtoScales(csv, ips)`，CSV 格式同 PLU_Demo1.csv，
 *   由 [DigiPluCsvCodec] 生成），32 位 PowerShell 桥接调用，`GetScaleStatus()` 轮询结果；
 * - 交易流水：`TWS.exe RDFL 81 <ip> <port>`（0x51 销售明细）→ 按
 *   `SM100_RTRECEIPT_DETAIL.dsc` 字段表解析（[DigiReceiptParser]）；
 * - 在线探测：`TWS.exe RDR 25 <ip> <port>` 读 PLU 首条记录；
 * - 单条 PLU 删除：`RDF 25` 定位记录号 → `TWS.exe DELR 25 <记录号>`；
 * - 清空 PLU：`TWS.exe DELF 25 <ip> <port>`（文件级删除）。
 *
 * 前置条件：设置页配置寺冈工具目录（含 TWS.exe/SMScale.dll/SM.ini/Desc），系统属性
 * `scaleplex.digi.tools`。早期猜测的 UDP 二进制帧协议已废弃（未经实体秤验证）。
 *
 * 标签格式资料已定位（LabelNet 官方软件：PFF0.txt 标签格式文本 + 元素类型 1-78 定义表），
 * 列序待真机校准后接入；时间同步 TWS 命令行无对应文件号，暂未接入。
 *
 * 机型族三支持（[DigiModelFamily]，真机校准 2026-11-25）：
 * - 8442 族（SM-80/SM-100/SM-110 STE47-）：TWS.exe + SMScale.dll（上述路径）；
 * - ETP 族（SM-120）：FTP+CSV 接口（端口 21，admin/admin，plu0uall.csv），
 *   回收已接入（[DigiEtpFtpClient] + [DigiEtpCsvCodec]），下发/删除待 CSV 字段规范校准；
 * - b 族（SM-110N STE57+/SM-5100）：SMScaleAPI.dll 进程外 32 位 PowerShell 桥接
 *   （[DigiSm5100Bridge]，端口 = 2000 + IP 尾段），PLU 用 LabelPLU 结构
 *   （[DigiSm5100PluCodec]），支持下发（带回读校验）/回收/单删/清空/时间同步；
 *   流水经 `ReadReceiptDetail` 读 0x51 明细（[DigiReceiptDetailCodec]，366 字节结构）。
 *
 * b 族真机校准结论（SM-110N STE57+ @192.168.0.55）：
 * - 整数小端；写操作成功码 0x06（读操作 0x00）；DelPluRecord 参数为 PLU 号而非记录位置；
 * - SendLPlu 只能写入秤端已分配的 PLU 文件槽位（含空闲槽标记 999997）；超出分配长度的新
 *   记录被 ACK（0x06）后进入秤端内部队列，需主文件删除操作才逐条落盘 —— 因此批量下发后
 *   必须回读校验，未落秤的记录如实报失败（提示增大秤端 PLU 文件记录数）；
 * - 秤对频繁连接有限流保护（连续多次会话后约 1 分钟内 ConnectScale 成功但 API 返回 -1）。
 */
class DigiSmDriver(
    private val device: ScaleDevice,
    override val transport: Transport = com.scaleplex.communication.TransportFactory.create(
        device, com.scaleplex.communication.CommEventBus(),
    ),
) : AbstractScaleDriver() {

    private val log = LoggerFactory.getLogger(DigiSmDriver::class.java)

    override val brand: ScaleBrand = ScaleBrand.DIGI

    /** SMScaleAPI 仅提供 SyncDateTime 写入，无读取时间接口（SMScaleAPI.xls 全函数核对）。 */
    override suspend fun readTime(): Result<java.time.LocalDateTime> =
        Result.failure(UnsupportedOperationException("寺冈秤接口仅支持下发时间，不支持读取秤内时间"))

    override suspend fun connect(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            // ETP 族（SM-120）走 FTP+CSV，b 族走 SMScaleAPI.dll 桥接，8442 族走 TWS 工具链
            when (DigiModelFamily.fromModel(device.model)) {
                DigiModelFamily.FAMILY_ETP -> if (!DigiEtpFtpClient.checkOnline(device.ip)) {
                    error("ETP FTP 不可达（${device.ip}:21，用户 admin）")
                }
                DigiModelFamily.FAMILY_B -> if (!DigiSm5100Bridge.isConfigured()) {
                    error("SM-5100 SMScaleAPI.dll 未找到（寺冈工具目录下 ${DigiSm5100Bridge.DLL_SUBDIR} 目录）")
                }
                else -> if (!DigiToolsBridge.isConfigured()) {
                    error("寺冈工具目录未配置（系统设置：TWS.exe/SMScale.dll 所在目录）")
                }
            }
        }
    }

    override suspend fun getStatus(): Result<ScaleStatus> = withContext(Dispatchers.IO) {
        runCatching {
            when (DigiModelFamily.fromModel(device.model)) {
                DigiModelFamily.FAMILY_ETP -> {
                    val online = DigiEtpFtpClient.checkOnline(device.ip)
                    ScaleStatus(
                        online = online,
                        model = device.model.ifBlank { "DIGI SM-120" },
                        channel = if (online) "FTP:21" else "",
                        channelDetail = "FTP admin 登录探测（ETP 族）",
                    )
                }
                DigiModelFamily.FAMILY_B -> {
                    // b 族在线判定：纯 TCP 端口探测（端口 = 2000 + IP 尾段）。
                    // 不再使用会触发 32 位 DLL native 崩溃的 Mode.PROBE（详见 probeTcp 注释）：
                    // 在线判定只需确认秤端口可连，读商品交给 UP 模式。
                    val r = DigiSm5100Bridge.probeTcp(device.ip)
                    ScaleStatus(
                        online = r.connected,
                        model = device.model.ifBlank { "DIGI SM5100" },
                        channel = "TCP:${DigiSm5100Bridge.portOf(device.ip)}",
                        channelDetail = r.detail,
                    )
                }
                else -> {
                    val online = DigiToolsBridge.checkOnline(device.ip, device.port)
                    ScaleStatus(
                        online = online,
                        model = device.model.ifBlank { "DIGI SM" },
                        channel = if (online) "TWS" else "",
                        channelDetail = "TWS RDR 25 探测",
                    )
                }
            }
        }
    }

    override suspend fun downloadPlu(plu: PluItem): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            // 单条下发也要看回读校验结果：SendLPlu 的 ACK 只代表"收到"，
            // 记录未落秤时 BatchResult.failed > 0，不能当成功返回（否则又是"假成功"）。
            val r = downloadPluBatch(listOf(plu)).getOrThrow()
            // 只把「已证实的失败」当失败；回读通道异常（unverified）只是未能确认，
            // 不能反过来把一次成功的 SendLPlu 误报成下发失败。
            val blocking = r.errors.firstOrNull { !it.unverified }
            if (blocking != null) error(blocking.message)
        }
    }

    override suspend fun downloadPluBatch(list: List<PluItem>): Result<BatchResult> = withContext(Dispatchers.IO) {
        runCatching {
            if (list.isEmpty()) return@runCatching BatchResult.ok(0)
            // ETP 族（SM-120）：plu0uall.csv 写入字段规范待校准，暂未接入下发
            if (DigiModelFamily.fromModel(device.model) == DigiModelFamily.FAMILY_ETP) {
                throw UnsupportedOperationException(ETP_WRITE_UNSUPPORTED)
            }
            // b 族：SMScaleAPI.dll 逐条 SendLPlu（LabelPLU 结构，端口 = 2000 + IP 尾段）
            if (DigiModelFamily.fromModel(device.model) == DigiModelFamily.FAMILY_B) {
                return@runCatching downloadPluBatch5100(list)
            }
            val csvFile = File(
                System.getProperty("java.io.tmpdir"),
                "scaleplex-digi-plu-${System.currentTimeMillis()}.csv",
            )
            csvFile.writeText(DigiPluCsvCodec.writePlus(list).joinToString("\r\n"), Charsets.UTF_8)
            try {
                val codeByIp = DigiToolsBridge.downloadPluViaDll(csvFile, listOf(device.ip))
                val code = codeByIp[device.ip]
                if (code == null) {
                    BatchResult(total = list.size, failed = list.size,
                        errors = listOf(BatchError(device.id, null, "下发结果中缺少本秤（IP ${device.ip}）")))
                } else if (code == 0) {
                    BatchResult.ok(list.size)
                } else {
                    BatchResult(total = list.size, failed = list.size,
                        errors = listOf(BatchError(device.id, null, DigiToolsBridge.describeResult(code))))
                }
            } finally {
                csvFile.delete()
            }
        }
    }

    override suspend fun deletePlu(pluNo: Int): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (DigiModelFamily.fromModel(device.model) == DigiModelFamily.FAMILY_ETP) {
                throw UnsupportedOperationException(ETP_WRITE_UNSUPPORTED)
            }
            if (DigiModelFamily.fromModel(device.model) == DigiModelFamily.FAMILY_B) {
                // b 族：DelPluRecord 参数即 PLU 号（真机校准：按记录位置删除会误删其它 PLU）
                val r = DigiSm5100Bridge.execute(device.ip, DigiSm5100Bridge.Mode.DEL_RECORD, recordNo = pluNo)
                if (!r.ok) error("b 族删除 PLU $pluNo 失败")
                return@runCatching
            }
            // 8442 族：RDF 25 全量回收 → 按 PLU 号定位记录号 → TWS DELR 25 <记录号>
            val (codes, datFile) = DigiToolsBridge.runTws(
                "RDF", DigiToolsBridge.PLU_FILE_NO.toString(), device.ip, device.port.toString(),
                timeoutMs = 120_000,
            )
            if (codes.isEmpty() || codes.none { it == 0 || it == -3 }) {
                error("定位 PLU $pluNo 失败: ${codes.joinToString(",") { DigiToolsBridge.describeResult(it) }}")
            }
            if (codes.any { it == -3 } || datFile == null) {
                error("秤上无 PLU 记录，无法删除 PLU $pluNo")
            }
            val recordNo = DigiPluFileParser.parseFileIndexed(datFile)
                .firstOrNull { it.second.pluNo == pluNo }?.first
                ?: error("秤上未找到 PLU $pluNo")
            DigiToolsBridge.deleteRecord(DigiToolsBridge.PLU_FILE_NO, recordNo, device.ip, device.port)
        }
    }

    override suspend fun deleteAllPlu(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (DigiModelFamily.fromModel(device.model) == DigiModelFamily.FAMILY_ETP) {
                throw UnsupportedOperationException(ETP_WRITE_UNSUPPORTED)
            }
            if (DigiModelFamily.fromModel(device.model) == DigiModelFamily.FAMILY_B) {
                val r = DigiSm5100Bridge.execute(device.ip, DigiSm5100Bridge.Mode.DEL_ALL)
                if (!r.ok) error("b 族清空 PLU 失败")
                return@runCatching
            }
            DigiToolsBridge.deleteFile(DigiToolsBridge.PLU_FILE_NO, device.ip, device.port)
        }
    }

    override suspend fun uploadPlu(): Result<List<PluItem>> = withContext(Dispatchers.IO) {
        runCatching {
            if (DigiModelFamily.fromModel(device.model) == DigiModelFamily.FAMILY_ETP) {
                // ETP 族（SM-120）：FTP RETR plu0uall.csv → ETP CSV 解析
                val csv = DigiEtpFtpClient.downloadPluCsv(device.ip)
                    ?: error("plu0uall.csv 回收失败（FTP ${device.ip}:21）")
                return@runCatching DigiEtpCsvCodec.parse(csv)
            }
            if (DigiModelFamily.fromModel(device.model) == DigiModelFamily.FAMILY_B) {
                // b 族：RDPluFAsLabel 逐条回收 → LabelPLU 结构解析
                return@runCatching upload5100().items
            }
            // 8442 族：TWS RDF 25 → IP.25.DAT（每行一条 25H 记录）→ 按 PLU_FILE.TXT 布局解析
            val (codes, datFile) = DigiToolsBridge.runTws(
                "RDF", DigiToolsBridge.PLU_FILE_NO.toString(), device.ip, device.port.toString(),
                timeoutMs = 120_000,
            )
            if (codes.isEmpty()) error("回收 PLU 失败：无结果")
            if (codes.none { it == 0 || it == -3 }) {
                error("回收 PLU 失败: ${codes.joinToString(",") { DigiToolsBridge.describeResult(it) }}")
            }
            if (datFile == null || codes.any { it == -3 }) emptyList()
            else DigiPluFileParser.parseFile(datFile)
        }
    }

    override suspend fun readLabelFormats(): Result<List<LabelTemplate>> =
        // 标签格式资料已定位：LabelNet 官方软件 PFF0.txt（文本格式）+ 元素类型 1-78 定义表
        // （ParameterPLU2.ini [LabelFormat_Item]）。TWS 文件号与列序待实体秤抓包校准后接入。
        Result.failure(UnsupportedOperationException("寺冈标签格式回收待真机校准（LabelNet PFF0.txt 格式已定位，TWS 文件号待确认）"))

    override suspend fun syncTime(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (DigiModelFamily.fromModel(device.model) == DigiModelFamily.FAMILY_ETP) {
                throw UnsupportedOperationException(ETP_WRITE_UNSUPPORTED)
            }
            if (DigiModelFamily.fromModel(device.model) == DigiModelFamily.FAMILY_B) {
                // b 族：SMScaleAPI.dll SyncDateTime（时间同步以系统为准）
                val r = DigiSm5100Bridge.execute(device.ip, DigiSm5100Bridge.Mode.TIME)
                if (!r.ok) error("b 族时间同步失败")
                return@runCatching
            }
            // 8442 族：TWS 命令行无时间同步，暂未接入。
            error("寺冈 8442 族时间同步暂未接入（TWS 命令行无对应文件号）")
        }
    }

    override suspend fun readTradeLog(): Result<List<TradeRecord>> = withContext(Dispatchers.IO) {
        runCatching {
            if (DigiModelFamily.fromModel(device.model) == DigiModelFamily.FAMILY_ETP) {
                error("寺冈 ETP 族（SM-120）流水回收暂未接入")
            }
            if (DigiModelFamily.fromModel(device.model) == DigiModelFamily.FAMILY_B) {
                // b 族流水：ReadReceiptDetail(s, recordNo, ReceiptDetail) 顺序读 0x51 明细，
                // 记录按 366 字节紧凑结构解析（DigiReceiptDetailCodec）。
                return@runCatching readTradeLog5100()
            }
            DigiToolsBridge.readReceiptDetail(device.ip, device.port, device.id)
        }
    }

    override suspend fun clearTradeLog(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (DigiModelFamily.fromModel(device.model) == DigiModelFamily.FAMILY_ETP) {
                error("寺冈 ETP 族（SM-120）流水清空暂未接入")
            }
            if (DigiModelFamily.fromModel(device.model) == DigiModelFamily.FAMILY_B) {
                // b 族流水清空：先读出现有记录号，再逐条 DelReceiptDetail（无整文件删除 API）
                return@runCatching clearTradeLog5100()
            }
            // 流水清空 = 删除明细文件 0x51
            DigiToolsBridge.deleteFile(DigiReceiptParser.RECEIPT_DETAIL_FILE_NO, device.ip, device.port)
        }
    }

    override suspend fun downloadLabelTemplate(template: LabelTemplate): Result<Unit> =
        // 标签格式需按《标签格式1.xls》文件定义经 TWS 文件通道下发，结构待联调校准。
        Result.failure(UnsupportedOperationException("寺冈标签格式下发待联调校准（标签格式文件定义见 标签格式1.xls）"))

    /** b 族 PLU 批量下发：Kotlin 组装 LabelPLU 结构流 → 桥接逐条 SendLPlu → 回读校验。 */
    private fun downloadPluBatch5100(list: List<PluItem>): BatchResult {
        val stream = File(System.getProperty("java.io.tmpdir"), "scaleplex-sm5100-down-${System.currentTimeMillis()}.bin")
        try {
            java.io.RandomAccessFile(stream, "rw").use { raf ->
                for (p in list) raf.write(DigiSm5100PluCodec.encode(p))
            }
            val r = DigiSm5100Bridge.execute(device.ip, DigiSm5100Bridge.Mode.DOWN, stream)
            if (!r.connected) {
                return BatchResult(total = list.size, failed = list.size,
                    errors = listOf(BatchError(device.id, null, "b 族连接失败（${device.ip}）")))
            }
            if (!r.ok) {
                return BatchResult(total = list.size, failed = list.size,
                    errors = listOf(BatchError(device.id, null, "b 族下发失败: ${r.detail}")))
            }
            // 真机校准（SM-110N）：SendLPlu 对已分配槽位内的记录立即落秤（含空闲槽更新），
            // 但超出秤端 PLU 文件分配长度的新记录只被 ACK 入队、并不立即落秤；稍等队列落定再回读。
            // 2026-12-01 现场：UP 桥接读完 4 个有效槽位后 native 崩溃，旧实现把整次回读当空列表，
            // 于是 8 条 PLU 全被误报「未落秤」。现在按已落盘记录精确分类，详见 classifyDownload5100。
            Thread.sleep(300)
            val read = runCatching { upload5100() }.getOrNull()
            return classifyDownload5100(device.id, list, read)
        } finally {
            stream.delete()
        }
    }

    /** b 族流水读取：`ReadReceiptDetail` 从记录号 1 顺序读，0xE0/0xE2 结束。 */
    private fun readTradeLog5100(): List<TradeRecord> {
        val outFile = File(System.getProperty("java.io.tmpdir"), "scaleplex-sm5100-receipt-${System.currentTimeMillis()}.bin")
        try {
            val r = DigiSm5100Bridge.execute(device.ip, DigiSm5100Bridge.Mode.RECEIPT, outFile)
            if (!r.connected) error("b 族连接失败（${device.ip}）")
            if (!outFile.exists() || outFile.length() == 0L) return emptyList()
            return DigiReceiptDetailCodec.parseAll(outFile.readBytes(), device.id)
        } finally {
            outFile.delete()
        }
    }

    /** b 族流水清空：接口只提供逐条 `DelReceiptDetail`，先读出现有记录号再逐条删。 */
    private fun clearTradeLog5100() {
        val records = readTradeLog5100()
        if (records.isEmpty()) return
        var failed = 0
        records.forEach { rec ->
            val r = runCatching {
                DigiSm5100Bridge.execute(device.ip, DigiSm5100Bridge.Mode.DEL_RECEIPT, recordNo = rec.recordNo.toInt())
            }.getOrNull()
            if (r == null || !r.ok) failed++
        }
        if (failed > 0) error("流水清空失败：${records.size} 条中 $failed 条未删除")
    }

    /**
     * b 族回读（RDPluFAsLabel 逐条，至 226 无数据止）。
     *
     * 桥接在读完秤端有效槽位后可能 native 崩溃；[DigiSm5100Bridge] 会把已 Flush 落盘的
     * 完整结构转成 `up-partial` 部分结果，这里照样解析，只是把 [Sm5100Readback.complete]
     * 置 false，交由 [classifyDownload5100] 决定结果口径。
     */
    private fun upload5100(): Sm5100Readback {
        val outFile = File(System.getProperty("java.io.tmpdir"), "scaleplex-sm5100-up-${System.currentTimeMillis()}.bin")
        try {
            val r = DigiSm5100Bridge.execute(device.ip, DigiSm5100Bridge.Mode.UP, outFile)
            if (!r.connected) error("b 族连接失败")
            val complete = !r.detail.startsWith(DigiSm5100Bridge.UP_PARTIAL_PREFIX)
            if (!outFile.exists() || r.recordCount == 0) {
                return Sm5100Readback(emptyList(), complete = complete, detail = r.detail)
            }
            val items = parseUpRecords(outFile.readBytes(), r.recordCount)
            if (r.plusNos.isNotBlank()) {
                log.info("b 族回收 {}：{} 条，秤端返回 PLU 号 {}", device.ip, items.size, r.plusNos)
            }
            return Sm5100Readback(items, complete = complete, detail = r.detail)
        } finally {
            outFile.delete()
        }
    }
}

/**
 * 解析 UP 落盘的 LabelPLU 记录流。
 *
 * 桥接脚本先单独读 **0 号记录**（官方 Demo：RecordNo 从 0 开始），再按 1..N 顺序读；
 * 0 基机型第一条 PLU 就在 0 号槽（现场「1 号商品回收不到」就是漏了它），
 * 1 基机型 0 号与 1 号可能是同一条，所以这里按 **PLU 号去重**。
 * 空槽/系统标记由 [DigiSm5100PluCodec.parse] 自行过滤。
 */
internal fun parseUpRecords(bytes: ByteArray, recordCount: Int): List<PluItem> {
    val n = minOf(recordCount.coerceAtLeast(0), bytes.size / DigiSm5100PluCodec.STRUCT_SIZE)
    return (0 until n).mapNotNull { i ->
        val off = i * DigiSm5100PluCodec.STRUCT_SIZE
        DigiSm5100PluCodec.parse(bytes.copyOfRange(off, off + DigiSm5100PluCodec.STRUCT_SIZE))
    }.distinctBy { it.pluNo }
}

/** b 族一次回读的结果；[complete] = false 表示桥接中途崩溃，只有部分槽位被遍历。 */
internal data class Sm5100Readback(
    val items: List<PluItem>,
    val complete: Boolean,
    val detail: String = "",
) {
    val landedNos: Set<Int> get() = items.map { it.pluNo }.toSet()
}

/**
 * 依据回读结果生成 b 族下发结果（纯函数，便于回归）。
 *
 * 现场 2026-12-01：UP 桥接读完 4 个有效槽位后 native 崩溃，旧实现 `getOrDefault(emptyList())`
 * 把 4 条已落盘记录全丢掉 → 8 条 PLU 全部误报「未落秤」（成功 0 / 失败 8）。
 * 现在：
 * - 读到记录（哪怕 partial）→ 已遍历完有效槽位，缺号认定为未落秤，成功数按实际落秤条数计；
 * - 一条都没读到且回读失败 → 只是「未能确认」，标 [BatchError.unverified]，不当已证实失败；
 * - 回读正常结束但缺号 → 提示秤端 PLU 文件记录数不足。
 */
internal fun classifyDownload5100(deviceId: Long, list: List<PluItem>, read: Sm5100Readback?): BatchResult {
    val landedNos = read?.landedNos.orEmpty()
    val landed = list.count { it.pluNo in landedNos }
    val missing = list.filter { it.pluNo !in landedNos }
    if (missing.isEmpty()) return BatchResult.ok(list.size)
    val verified = read != null && (read.complete || landedNos.isNotEmpty())
    val hint = when {
        !verified ->
            "回读通道异常（${read?.detail?.ifBlank { "SMScaleAPI 桥接无结果" } ?: "SMScaleAPI 桥接无结果"}）：" +
                "无法确认 PLU 是否落秤，请用「回收」核对或稍后重试，勿重复下发以免覆盖秤端队列"
        read?.complete == false ->
            "回读在第 ${landedNos.size} 条后中断（SMScaleAPI 桥接崩溃）：已确认 $landed/${list.size} 条落秤，" +
                "以下 PLU 未落秤，请在秤端系统设置中增大 PLU 文件记录数后重试"
        else ->
            "落秤校验未通过：秤端仅确认 $landed/${list.size} 条（PLU 文件记录数不足或写入排队），" +
                "请在秤端系统设置中增大 PLU 文件记录数后重试"
    }
    return BatchResult(
        total = list.size,
        success = landed,
        failed = missing.size,
        errors = missing.take(20).map {
            BatchError(deviceId, it.pluNo, hint, unverified = !verified)
        },
    )
}

/** ETP 族（SM-120）写操作统一提示（plu0uall.csv 写入字段规范待校准）。 */
private const val ETP_WRITE_UNSUPPORTED =
    "寺冈 ETP 族（SM-120）下发/删除/时间同步暂未接入：plu0uall.csv 写入字段规范待校准，当前支持商品回收"
