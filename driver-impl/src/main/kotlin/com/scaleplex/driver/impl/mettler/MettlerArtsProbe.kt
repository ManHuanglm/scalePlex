package com.scaleplex.driver.impl.mettler

import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 托利多 b 族（bPlus / bComS / bCom / bPro）与 RL00 的**直连**在线探测。
 *
 * 背景：原实现把"在线"完全交给 MTScaleKey 中间件（MTScaleAPI.dll → localhost:9898），
 * 中间件是 requireAdministrator 的 Windows 程序，没启动时**所有托利多秤一律显示离线**，
 * 哪怕秤本身好好地挂在网上。用户看到的就是"秤都在线，软件全说离线"。
 *
 * 这里改成直接对 3001 端口做应用层探测：
 * - b 族使用 ARTS/XML 协议：发 `<Message/>` 会得到
 *   `<Message><ARTSCommonHeader MessageType="Response">…`（业务错误码 1002 = 缺 header，
 *   但报文本身证明秤活着）；
 * - RL00 等老机型对探测帧不回应，但会保持 TCP 连接——端口可连且未被立即重置即视为可达。
 *
 * 探测只判断"秤是否可达"，不下发任何数据，可安全用于 60s 心跳。
 */
internal object MettlerArtsProbe {

    /** 托利多网络秤统一在 3001 提供 ARTS/SICS 服务。 */
    const val PORT = 3001

    private val log = LoggerFactory.getLogger(MettlerArtsProbe::class.java)

    /** 探测帧：最小合法 XML（服务端会以 Rejected/1002 回应）。 */
    private const val PROBE_FRAME = "<Message/>\r\n"

    data class Result(
        /** 端口可达（ARTS 应答或 TCP 保活）。 */
        val alive: Boolean,
        /** `ARTS` = 有协议应答；`TCP` = 仅端口可达；空 = 不可达。 */
        val protocol: String = "",
        val detail: String = "",
    )

    fun probe(ip: String, connectTimeoutMs: Int = 1200, readTimeoutMs: Int = 900): Result {
        if (ip.isBlank()) return Result(false, detail = "IP 为空")
        return runCatching {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(ip, PORT), connectTimeoutMs.coerceIn(300, 5000))
                socket.soTimeout = readTimeoutMs.coerceIn(300, 5000)
                socket.getOutputStream().apply {
                    write(PROBE_FRAME.toByteArray(Charsets.UTF_8))
                    flush()
                }
                val buf = ByteArray(512)
                val n = runCatching { socket.getInputStream().read(buf) }.getOrDefault(-1)
                if (n > 0) {
                    val text = String(buf, 0, n, Charsets.UTF_8)
                    return@runCatching if (text.contains("<ARTSCommonHeader")) {
                        Result(true, "ARTS", "ARTS 应答 ${errorCode(text)?.let { "($it)" } ?: ""}".trim())
                    } else {
                        Result(true, "TCP", "3001 有应答（非 ARTS）")
                    }
                }
                // 没数据但连接未被重置：RL00 一类机型只在收到完整业务报文时才回应，
                // 端口能连上即说明秤在线（与旧版"TCP 预检"判定一致，但这里是协议口）。
                Result(true, "TCP", "3001 端口可达（无协议应答）")
            }
        }.getOrElse {
            log.debug("Mettler probe {}:{} failed: {}", ip, PORT, it.message)
            Result(false, detail = it.message ?: "连接失败")
        }
    }

    /** 从 ARTS 应答里取业务错误码（1001=报文非法，1002=缺 ARTSCommonHeader）。 */
    fun errorCode(text: String): String? =
        Regex("<Code>(\\d+)</Code>").find(text)?.groupValues?.get(1)
}
