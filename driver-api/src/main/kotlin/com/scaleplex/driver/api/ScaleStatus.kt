package com.scaleplex.driver.api

/** Live status returned by a scale in response to a status / info query. */
data class ScaleStatus(
    val online: Boolean,
    val model: String = "",
    val firmware: String = "",
    val storeTotal: Long = 0,
    /**
     * 本次在线判定所用的**探测通道**，用于在日志/界面区分"真的探到秤"与"降级兜底"。
     * 例：`DLL(CheckOnline)` / `ARTS` / `ARTS-TCP` / `TCP:2055` / `FTP:21` / `TXT:33571`。
     * 空串 = 驱动未提供通道信息。
     */
    val channel: String = "",
    /** 通道补充说明（如 `3001 端口可达（无协议应答）`、`ARTS 应答 (1002)`）。 */
    val channelDetail: String = "",
)
