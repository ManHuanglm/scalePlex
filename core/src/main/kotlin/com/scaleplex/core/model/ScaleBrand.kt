package com.scaleplex.core.model

/**
 * 顶尖（Aclas）已知机型清单（来源：LINK69 机型选择列表）。
 * 型号仅用于展示与区分机型；通信协议由 AclasSDK GetDevicesInfo 自协商。
 */
val DINGTOP_MODELS: List<String> = listOf(
    "LS2X/LS3X标签秤",
    "LS2SX自助秤",
    "LH1X吊挂秤",
    "LS6X标签秤",
    "LS5SX自助秤",
    "LS5X有杆标签秤",
    "LS5X无杆标签秤",
    "LP1X标签打印机",
    "LP54标签打印机",
    "TSX触控秤",
    "BS7有线基站",
    "HT4手持终端机",
)

/**
 * 佰伦斯 / 佰仕特（厦门佰伦斯电子科技）机型清单。
 * 来源：厂商官网产品中心 + MUABLS 官方 SDK 使用说明（TLB150A 为 15kg/5g、6000 PLU 条码秤）。
 * 该家族共用 BLS UDP 5002 协议，型号仅用于展示与区分，通信层由 [BAILUNSI] 驱动统一处理。
 */
val BAILUNSI_MODELS: List<String> = listOf(
    "TLB150A",
    "TLB150",
    "BRS-LB150A",
    "LF1500TC",
    "TLC700",
    "TBS-6/15",
)

/**
 * 寺冈 DIGI 机型清单（来源：原厂 Mini Programmer 1.10「Select model」对话框 +
 * Mini Programmer 固件包目录）。这 6 个机型是原厂固件升级工具明确列出的可升级机型；
 * SM-110N / SM-5100 等标签秤不在原厂升级列表内，但传秤仍走本驱动。
 */
val DIGI_MODELS: List<String> = listOf(
    "SM100",
    "SM101",
    "SM120",
    "RM40",
    "RM50",
    "RM60",
)

/**
 * 托利多（Mettler Toledo）ScaleKey 机型清单（来源：ScaleKey 机型选择列表）。
 * 型号即 XML 任务中的 ScaleType，需与秤端实际机型一致。
 */
val METTLER_MODELS: List<String> = listOf(
    "8442",
    "PC[Apollo]",
    "bCom",
    "bComS",
    "bHigh",
    "bMobile",
    "bPlus",
    "bPro",
    "bTwin",
    "Etica",
    "FreshBase",
    "I15",
    "RL00/RL00+",
)

/**
 * Supported scale brands / drivers. Each brand maps to one [com.scaleplex.driver.api.IScaleDriver]
 * implementation registered in the [com.scaleplex.driver.api.ScaleDriverFactory].
 *
 * [defaultPort] 为各品牌网络传秤的默认端口（来源：各品牌秤设置端口对照表）：
 * - 顶尖 5002（备选 5001，官方 Demo 硬编码一致）；
 * - 托利多 3001；大华 4001；
 * - 友声 33581（真机校准 2026-11-30：JH 族 TCP **数据口**；33571 虽能建立 TCP 连接但秤不认
 *   TXT 协议，写进去的 PLU 不会落库——务必用 33581）；
 * - 凯士 20304（真机校准 2026-11-26：CL 族条码秤 TCP 监听端口）；
 * - 容大 5001（真机校准 2026-11-26：RLS1000 条码秤 UDP 传秤端口，TCP 同号不开放）；
 * - 寺冈 TWS 协议的"端口"参数实际为秤号（LabelNet 配置秤号、秤端 IP 设置页"端口号"栏填秤号，
 *   通常填秤 IP 最后 3 位），默认秤号 1；
 * - 佰伦斯 5002（真机校准 2026-12-01 @192.168.0.75：BLS 协议走 **UDP 5002**，
 *   TCP 5002 不开放；官方 MUABLS SDK 会 bind 本机 UDP 5002 等秤应答，收银软件文档
 *   所说「佰伦斯无端口」指无需在软件里填端口，端口由 SDK 固定为 5002）；
 * - 其余品牌无权威数据，暂用 1111 占位（待校准）。
 *
 * 一期（P1）：DIGI、DAHUA、YOUSHENG、HIHONG
 * 二期（P2）：METTLER_TOLEDO、CAS、DINGTOP
 * 三期（P3）：ISHIDA、BIZERBA 等
 */
enum class ScaleBrand(val id: String, val displayName: String, val defaultPort: Int) {
    DIGI("digi", "DIGI 寺冈", 1),
    DAHUA("dahua", "大华 DAHUA", 4001),
    YOUSHENG("yousheng", "友声 YouSheng", 33581),
    HIHONG("hihong", "辉宏 HuiHong", 1111),
    METTLER_TOLEDO("mettler_toledo", "梅特勒-托利多 Mettler Toledo", 3001),
    CAS("cas", "CAS 凯士", 20304),
    RONGTA("rongta", "容大 Rongta", 5001),
    DINGTOP("dingtop", "顶尖 DingTop", 5002),
    BAILUNSI("bailunsi", "佰伦斯 BLS / 佰仕特", 5002),
    ISHIDA("ishida", "石田 Ishida", 1111),
    BIZERBA("bizerba", "碧彩 Bizerba", 1111),
    GENERIC("generic", "通用 / 其他", 1111);

    /** 该品牌可选机型；空列表表示无预设机型，自由输入。 */
    val models: List<String>
        get() = when (this) {
            DIGI -> DIGI_MODELS
            DINGTOP -> DINGTOP_MODELS
            METTLER_TOLEDO -> METTLER_MODELS
            BAILUNSI -> BAILUNSI_MODELS
            else -> emptyList()
        }

    companion object {
        fun fromId(id: String): ScaleBrand =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: GENERIC
    }
}
