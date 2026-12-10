package com.scaleplex.core.model

/**
 * 托利多「默认刷新程序文件名」的历史记录。
 *
 * 存在 `ScaleConfig.mettlerFirmwareHistory`（SQLite `config` 表）里，用换行分隔，
 * 最新使用过的放最前面，页面上点 `▾` 可回选。
 *
 * 放在 core 里是为了可单测（app 模块没有测试源集）。
 */
object MettlerFirmwareHistory {

    /** 最多保留多少条（再多下拉框就翻不动了）。 */
    const val LIMIT = 12

    fun decode(text: String): List<String> =
        text.split('\n', '\r', '\u0000')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }

    fun encode(list: List<String>): String =
        list.map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .take(LIMIT)
            .joinToString("\n")

    /**
     * 把 [path] 放到历史最前面并去重（Windows 路径不区分大小写）。
     * 空串直接返回原列表，避免把「没选文件」也记进去。
     */
    fun push(list: List<String>, path: String, limit: Int = LIMIT): List<String> {
        val p = path.trim()
        if (p.isEmpty()) return list
        val rest = list.filter { !it.equals(p, ignoreCase = true) }
        return (listOf(p) + rest).take(limit)
    }
}
