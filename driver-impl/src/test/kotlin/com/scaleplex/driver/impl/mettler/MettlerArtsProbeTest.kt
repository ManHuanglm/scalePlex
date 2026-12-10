package com.scaleplex.driver.impl.mettler

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * ARTS 在线探测的报文解析（纯函数部分，不需要真机）。
 *
 * 真机样本（192.168.0.233 bPlus / 192.168.0.231 bComS，2026-11-30）：
 * 发送 `<Message/>` 后秤返回 Rejected/1002——业务上"报文缺 ARTSCommonHeader"，
 * 但这条应答本身就证明秤在线；只要含 `<ARTSCommonHeader` 即判可达。
 */
class MettlerArtsProbeTest {

    @Test
    fun `extracts business error code from arts response`() {
        val sample = """<Message><ARTSCommonHeader MessageType="Response"><Response ResponseCode="Rejected">""" +
            """<BusinessError><Code>1002</Code></BusinessError></Response></ARTSCommonHeader></Message>"""
        assertEquals("1002", MettlerArtsProbe.errorCode(sample))
        assertEquals("1001", MettlerArtsProbe.errorCode("<BusinessError><Code>1001</Code></BusinessError>"))
    }

    @Test
    fun `returns null when response carries no error code`() {
        assertNull(MettlerArtsProbe.errorCode("<Message><ARTSCommonHeader MessageType=\"Response\"/></Message>"))
        assertNull(MettlerArtsProbe.errorCode(""))
    }
}
