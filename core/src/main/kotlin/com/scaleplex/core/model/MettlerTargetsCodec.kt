package com.scaleplex.core.model

/**
 * 托利多批量刷机列表的持久化编解码。
 *
 * 列表每行保存 `ip|port|program|checked`，行间用 `;` 分隔，整体存进
 * `ScaleConfig.mettlerTargets`（SQLite `config` 表），重启后恢复。
 *
 * 放在 core 里是为了可单测（app 模块没有测试源集）。
 */
object MettlerTargetsCodec {

    data class Entry(
        val ip: String,
        val port: Int = 5001,
        /** 秤内程序名；空 = 用页面顶部的默认刷新程序文件。 */
        val program: String = "",
        val checked: Boolean = true,
    )

    fun encode(list: List<Entry>): String =
        list.joinToString(";") { e ->
            "${e.ip}|${e.port}|${e.program.replace("|", "").replace(";", "")}|${if (e.checked) 1 else 0}"
        }

    fun decode(text: String): List<Entry> =
        text.split(";").mapNotNull { seg ->
            val p = seg.split("|")
            if (p.size < 2 || p[0].isBlank()) return@mapNotNull null
            val ip = p[0].trim()
            if (ip.count { it == '.' } != 3) return@mapNotNull null
            Entry(
                ip = ip,
                port = p[1].trim().toIntOrNull() ?: 5001,
                program = p.getOrElse(2) { "" }.trim(),
                checked = p.getOrElse(3) { "1" }.trim() != "0",
            )
        }
}
