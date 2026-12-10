package com.scaleplex.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 批量列表持久化格式（存 `ScaleConfig.mettlerTargets`）。 */
class MettlerTargetsCodecTest {

    @Test
    fun roundTripsTargets() {
        val list = listOf(
            MettlerTargetsCodec.Entry("192.168.0.66", 5001, "F72206396S", true),
            MettlerTargetsCodec.Entry("172.30.7.201", 5001, "", false),
        )
        val text = MettlerTargetsCodec.encode(list)
        assertEquals("192.168.0.66|5001|F72206396S|1;172.30.7.201|5001||0", text)
        val back = MettlerTargetsCodec.decode(text)
        assertEquals(list, back)
    }

    @Test
    fun toleratesDirtyInput() {
        // 空串、缺字段、非法 IP、脏字符都应被安全丢弃/纠正
        val back = MettlerTargetsCodec.decode(";192.168.0.66|5001; bad | x | y ;;172.30.7.201|")
        assertEquals(2, back.size, back.toString())
        assertEquals("192.168.0.66", back[0].ip)
        assertEquals(5001, back[0].port)
        assertTrue(back[0].checked)
        assertEquals(5001, back[1].port)
    }

    @Test
    fun encodeStripsSeparatorsInProgram() {
        val text = MettlerTargetsCodec.encode(
            listOf(MettlerTargetsCodec.Entry("192.168.0.66", 5001, "a|b;c", true)),
        )
        assertEquals("192.168.0.66|5001|abc|1", text)
        assertEquals(1, MettlerTargetsCodec.decode(text).size)
    }

    @Test
    fun emptyListIsEmptyString() {
        assertEquals("", MettlerTargetsCodec.encode(emptyList()))
        assertTrue(MettlerTargetsCodec.decode("").isEmpty())
    }
}
