package com.scaleplex.app

import java.io.File
import java.security.MessageDigest

/**
 * 内置官方工具链部署器：各品牌官方 DLL/EXE 以资源形式打包进应用
 * （`resources/tools/<brand>/`），启动时释放到数据目录 `tools/<brand>/`（缺失才释放）。
 *
 * 释放后驱动桥接即可直接使用，无需用户手动配置各品牌工具目录；
 * 用户仍可在设置页覆盖为自己的路径（系统属性优先级最高）。
 */
object ToolsDeployer {

    /** 各品牌工具文件清单（与 resources/tools/<brand>/ 一一对应）。 */
    private val TOOL_FILES: Map<String, List<String>> = mapOf(
        // 寺冈 8442 族（TWS.exe + SMScale.dll + SM.ini/Scale.ini）与 b 族（SMScaleAPI.dll）
        "digi" to listOf("TWS.exe", "SMScale.dll", "SM.ini", "Scale.ini", "SMScaleAPI.dll"),
        // 顶尖 AclasSDK.dll + AclasSDK.ini
        "aclas" to listOf("AclasSDK.dll", "AclasSDK.ini"),
        // 托利多 MTScaleAPI.dll 无服务直连全套依赖（缺 MTScalebCom/RL00/CheckOnline/TransferData
        // 会退化成 ServiceError / ConnectServer Error，无需 MTScaleKey 服务与管理员权限）
        "mettler" to listOf(
            "MTScaleAPI.dll", "MTCommonScaleAPI.dll", "MTConfiguration.dll", "MTScaleKeyData.dll",
            "MTSTDData.dll", "MTXML.dll", "MTZip.dll", "Platform.dll", "Framework.dll",
            "MTLogger.dll", "MTJson.dll", "MTEncrypt.dll", "TransferEth.dll", "TransferData.dll",
            "MTScalebCom.dll", "MTScalebTwin.dll", "MTScaleRL00.dll", "MTScaleCaesar.dll", "MTScaleI15.dll",
            "CheckOnline.dll", "DeviceExplore.dll",
            "msvcp100.dll", "msvcr100.dll", "MTScaleKey.config",
        ),
        // 凯士 CL 族（.NET 桥接库 + plustruct schema，config/ 子目录）
        "cas" to listOf(
            "CasLib.dll", "CasComm.dll", "AppSetting.dll", "Cl5k.dll", "CommManager.dll",
            "DBManager.dll", "config/plustruct.str",
        ),
        // 容大 RLS1000（官方 32 位通信 DLL + DLL 配置 + PLU 回收桥接）
        "rongta" to listOf("rtslabelscale.dll", "SYSTEM.CFG", "RongtaPluBridge.exe"),
        // 佰伦斯 / 佰仕特 BLS 条码秤：官方 MUABLS.exe SDK（74KB，.NET WinForms）。
        // 仅提供 PLU 下发；在线探测与帧解析由 BailunsiDriver/BlsProtocol 原生实现。
        "bailunsi" to listOf("MUABLS.exe"),
        // 友声 JH 族不需要工具链：驱动已改为原生 TXT 协议（见 YouShengTxtProtocol），
        // 官方 32 位 JHScale.dll 桥接已移除。
    )

    /**
     * 运行时会被第三方组件改写的配置文件：只在缺失或明显过旧（小于 [STALE_CONFIG_BYTES]）时释放，
     * 避免每次启动把 MTScaleKey 自己写进去的段/参数覆盖回默认值。
     */
    private val REWRITTEN_CONFIGS = setOf("mettler/MTScaleKey.config")
    private const val STALE_CONFIG_BYTES = 800L

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** 释放全部品牌工具，返回工具根目录（`<dataDir>/tools`）。 */
    fun deploy(dataDir: File): File {
        val toolsDir = File(dataDir, "tools")
        val loader = ToolsDeployer::class.java.classLoader
        TOOL_FILES.forEach { (brand, files) ->
            val dir = File(toolsDir, brand).apply { mkdirs() }
            files.forEach { name ->
                val target = File(dir, name)
                target.parentFile?.mkdirs()
                val bytes = loader.getResourceAsStream("tools/$brand/$name")?.use { it.readBytes() }
                    ?: return@forEach
                val rewritten = "$brand/$name" in REWRITTEN_CONFIGS
                val needCopy = if (rewritten) {
                    // 运行时会被第三方组件改写的配置：只在缺失/明显损坏时恢复
                    !target.exists() || target.length() < STALE_CONFIG_BYTES
                } else {
                    // 按内容哈希比对：不同版本 DLL 可能恰好同样大小，早期按「文件长度」判断
                    // 会漏掉版本混用（资源目录与 data 目录 DLL 混用曾导致 0x8007007F）。
                    !target.exists() || sha256(target.readBytes()) != sha256(bytes)
                }
                if (needCopy) target.writeBytes(bytes)
            }
        }
        return toolsDir
    }
}
