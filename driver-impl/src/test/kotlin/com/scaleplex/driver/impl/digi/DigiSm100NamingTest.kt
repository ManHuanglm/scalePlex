package com.scaleplex.driver.impl.digi

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 100 系列固件包的命名识别：厂商主程序以 `STE16` 开头（`STE16_STD_Mv271(SM100_SM110_SM80CS).hey`），
 * 名字里也常带 `SM100`。命中任一条就要按 **SM100 640K** 展开，否则会被当成 1024K 写崩。
 */
class DigiSm100NamingTest {

    @Test
    fun recognizesSm100Packages() {
        assertTrue(DigiFtpFlasher.isSm100File("STE16_STD_Mv271(SM100_SM110_SM80CS).hey"))
        assertTrue(DigiFtpFlasher.isSm100File("ste16_std_mv271.hey"), "不区分大小写")
        assertTrue(DigiFtpFlasher.isSm100File("SM100_1_Bv200.out"))
        assertTrue(DigiFtpFlasher.isSm100File("SM100_3_Mv216.hex"))
    }

    @Test
    fun keepsOtherFamiliesUntouched() {
        assertFalse(DigiFtpFlasher.isSm100File("STE48_STD_FLASHv300(SM101+).bin"))
        assertFalse(DigiFtpFlasher.isSm100File("SM101_5_Mv308.hey"))
        assertFalse(DigiFtpFlasher.isSm100File("SM120_1_Mv100.hey"))
        assertFalse(DigiFtpFlasher.isSm100File("STE47_STD_Mv200.hey"))
    }
}
