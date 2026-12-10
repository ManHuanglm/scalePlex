package com.scaleplex.core.model

import kotlinx.datetime.LocalDateTime

/**
 * One transaction (trade) record read back from a scale.
 * Local cached copy lives in `trade_log_local`.
 */
data class TradeRecord(
    val id: Long = 0,
    val deviceId: Long = 0,
    val recordNo: Long = 0,
    val timestamp: LocalDateTime? = null,
    val pluNo: Int = 0,
    val pluName: String = "",
    /** Weight in grams. */
    val weight: Int = 0,
    /** Unit price in minor units. */
    val unitPrice: Long = 0,
    /** Total amount in minor units. */
    val amount: Long = 0,
    val operator: String = "",
)

/** Aggregate result of a batch download / upload across one or more scales. */
data class BatchResult(
    val total: Int = 0,
    val success: Int = 0,
    val failed: Int = 0,
    val errors: List<BatchError> = emptyList(),
) {
    val allOk: Boolean get() = failed == 0

    companion object {
        fun ok(total: Int) = BatchResult(total = total, success = total)
        fun single(err: BatchError) = BatchResult(total = 1, failed = 1, errors = listOf(err))
    }
}

data class BatchError(
    val deviceId: Long,
    val pluNo: Int? = null,
    val message: String,
    /** true = 回读通道异常导致「未能确认」，不是已证实的下发失败（单条下发不应据此报错）。 */
    val unverified: Boolean = false,
)

/** Global application configuration (persisted to app_config). */
data class ScaleConfig(
    val language: String = "zh-CN",
    /** 深色主题（界面设置，随配置持久化）。 */
    val darkMode: Boolean = false,
    /** 左侧导航折叠为纯图标栏（界面设置，随配置持久化）。 */
    val navCollapsed: Boolean = false,
    val priceDecimals: Int = 2,
    val weightDecimals: Int = 3,
    val connectTimeoutMs: Int = 3000,
    val readTimeoutMs: Int = 2000,
    val retries: Int = 3,
    /** 在线检测心跳间隔，可选 5s~10min（寺冈 b 族过密探测会触发秤端连接锁，默认 1 分钟）。 */
    val heartbeatIntervalMs: Int = 60000,
    val defaultBrand: ScaleBrand = ScaleBrand.DIGI,
    val rawPacketLog: Boolean = false,
    val logLevel: String = "INFO",
    val autoBackup: Boolean = true,
    val backupPath: String = "",
    /** 登录/启动后自动向全部在线秤下发一次全量 PLU（参考银豹"自动下发"）。 */
    val autoDownload: Boolean = false,
    /** 下发条码格式编号（DIGI EAN 条码格式表，见 DigiTables.EAN_BARCODE_FORMATS）。 */
    val barcodeFormat: Int = 0,
    /** MTScaleKey 接口 DLL 路径（托利多驱动桥接调用），空 = 默认 C:\MTScaleKey\MTScaleAPI\MTScaleAPI.dll。 */
    val mtApiDllPath: String = "",
    /** 寺冈工具目录（TWS.exe/SMScale.dll/SM.ini/Desc），DIGI 驱动桥接调用。 */
    val digiToolsPath: String = "",
    /** 顶尖 Aclas 工具目录（AclasSDK.dll 所在），顶尖驱动桥接调用。 */
    val aclasToolsPath: String = "",
    /** 托利多标签编辑器目录（Scale Manager 安装根目录，含 VisEdit/bLabel/SmartLabel），空 = 自动探测。 */
    val mtScaleManagerPath: String = "",
    /**
     * 寺冈固件包根目录（原厂 Mini Programmer 的「升级文件」目录），空 = 自动探测
     * `Program Files (x86)\MiniProgrammer\升级文件` 与各盘符同路径。
     */
    val digiFirmwarePath: String = "",
    /**
     * 寺冈主板族（固件包族）：`STE47` = 单排显示，`STE48` = 双排显示，空 = 全部。
     * 110 系列两种主板，刷错族会「UPDATE OK 但版本不变」，因此记住现场机型。
     */
    val digiFirmwareFamily: String = "",
    // ---- 托利多批量刷写（对齐原厂「电子秤网络刷新程序」的列表形态）----
    /** 默认端口（原厂 5001）。 */
    val mettlerPort: Int = 5001,
    /** 默认刷新程序文件（固件）完整路径。 */
    val mettlerFirmwarePath: String = "",
    /** 默认刷新程序文件的历史记录（换行分隔，最新在最前），供下拉框回选。 */
    val mettlerFirmwareHistory: String = "",
    /** IP 段前缀，如 `192.168.0.`。 */
    val mettlerIpPrefix: String = "",
    val mettlerIpStart: String = "1",
    val mettlerIpEnd: String = "254",
    /** 批量列表，序列化为 `ip|port|program|checked`，用 `;` 分隔。 */
    val mettlerTargets: String = "",
    // ---- 托利多 bPlus 整包刷写（ARTS / TCP 3001）----
    /** 默认固件包（原厂 zip 或单个 .mot）。 */
    val bplusFirmwarePath: String = "",
    /** 固件包历史（换行分隔，最新在最前）。 */
    val bplusFirmwareHistory: String = "",
    val bplusIpPrefix: String = "",
    val bplusIpStart: String = "1",
    val bplusIpEnd: String = "254",
    /** ARTS 端口（bPlus 固定 3001，留配置以便特殊现场改）。 */
    val bplusPort: Int = 3001,
    /** IP 列表，序列化同 [mettlerTargets]。 */
    val bplusTargets: String = "",
)
