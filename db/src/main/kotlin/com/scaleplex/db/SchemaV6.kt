package com.scaleplex.db

import java.sql.Connection

/**
 * V6：友声数据口修正（33571 → 33581）。
 *
 * 33571 只是"能建立 TCP 连接"的端口，秤端并不解析 TXT 协议帧：早期按 33571 入库的设备会
 * 出现「软件显示下发成功、秤里没有商品」「回收/流水恒为空」。2026-11-30 抓包定位后统一改回
 * 数据口 33581，此处把已有设备记录一并修正，避免用户手动改端口。
 */
object SchemaV6 {

    fun apply(c: Connection) {
        c.createStatement().use {
            it.executeUpdate(
                "UPDATE scale_device SET port = 33581 WHERE brand = 'yousheng' AND port = 33571",
            )
        }
    }
}
