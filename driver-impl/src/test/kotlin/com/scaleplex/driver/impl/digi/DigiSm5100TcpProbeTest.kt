package com.scaleplex.driver.impl.digi

import org.junit.Test
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 寺冈 b 族「纯 TCP 在线探测」契约测试。
 *
 * 背景（2026-12-01）：原 `Mode.PROBE` 会调 32 位 DLL 读第 1 条商品，在 SM-110N 上
 * 稳定触发 native 崩溃（0xC0000005），7 小时 343 次探测 0 次成功，导致假在线。
 * 这里用本地 ServerSocket 验证替代实现不依赖 DLL、连接成功即在线、连接失败即离线。
 */
class DigiSm5100TcpProbeTest {

    @Test
    fun `port is derived from last ip segment`() {
        assertEquals(2055, DigiSm5100Bridge.portOf("192.168.0.55"))
        assertEquals(2001, DigiSm5100Bridge.portOf("127.0.0.1"))
        assertEquals(2231, DigiSm5100Bridge.portOf("192.168.0.231"))
    }

    @Test
    fun `invalid ip is reported offline without throwing`() {
        val r = DigiSm5100Bridge.probeTcp("not-an-ip", connectTimeoutMs = 300, readTimeoutMs = 100)
        assertFalse(r.connected)
        assertTrue(r.detail.contains("无法解析"))
    }

    @Test
    fun `open scale port is online without loading any dll`() {
        // portOf("127.0.0.1") = 2001；端口被占用则跳过（避免与本机服务冲突）
        val server = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress("127.0.0.1", 2001))
            }
        } catch (e: Exception) {
            return
        }
        val accept = Thread {
            runCatching {
                server.accept().use { client: Socket ->
                    Thread.sleep(150) // 保持连接但不主动发数据（模拟秤不主动推送）
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val r = DigiSm5100Bridge.probeTcp("127.0.0.1", connectTimeoutMs = 800, readTimeoutMs = 100)
            assertTrue(r.connected, "端口可连应判在线: ${r.detail}")
            assertTrue(r.ok)
        } finally {
            server.close()
            accept.join(500)
        }
    }

    @Test
    fun `closed scale port is offline`() {
        // 用一个几乎不可能被监听的回环地址尾段（端口 2254）
        val r = DigiSm5100Bridge.probeTcp("127.0.0.254", connectTimeoutMs = 300, readTimeoutMs = 100)
        assertFalse(r.connected, "端口不可连应判离线")
    }
}
