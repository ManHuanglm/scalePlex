package com.scaleplex.driver.impl.digi

import com.scaleplex.core.model.DigiFirmwarePackage
import com.scaleplex.core.model.DigiFirmwareSpec
import com.scaleplex.core.model.FirmwareCheck
import com.scaleplex.core.model.ScaleBrand
import com.scaleplex.core.model.ScaleDevice
import org.slf4j.LoggerFactory
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * 寺冈秤内固件升级：前置检查 + 原厂工具定位与启动。
 *
 * 升级链路由原厂 Mini Programmer（1.10）完成 —— 它用的是厂商私有传输（VB6 +
 * Winsock/串口，虚拟文件名 `<sm101>main/program`），官方文档也只描述「运行原厂
 * 工具→选型号→Load File→Flash→Run」这一条路径。自行重写刷写握手在没有升级模式
 * 实机可验证的情况下有变砖风险，因此本驱动只做：
 *   1. 固件包解析与完整性校验（[DigiFirmwareCatalog]，可离线验证）；
 *   2. 官方要求的前置条件检查（本机 IP 落 10.10.10.1-240、工具存在、型号匹配）；
 *   3. 按官方顺序驱动原厂工具并给出逐步指引。
 *
 * 官方硬性要求（《SM-101 升级指南》）：运行 Mini Programmer 前 PC 的 IP 必须设在
 * `10.10.10.1~10.10.10.240`，否则工具直接弹「IP address is invalid」并拒绝工作。
 */
object DigiFirmwareUpdater {

    private val log = LoggerFactory.getLogger(DigiFirmwareUpdater::class.java)

    const val PROGRAMMER_EXE = "MiniProgrammer.exe"

    /** 系统属性覆盖原厂工具路径（测试 / 非默认安装位置）。 */
    private const val PROP_PROGRAMMER = "scaleplex.digi.programmer"

    /**
     * 定位原厂升级工具目录（含 MiniProgrammer.exe）。
     * 解析顺序：系统属性 → 固件包目录的父目录 → Program Files 环境变量 → 各盘符常见路径。
     */
    fun resolveProgrammerDir(firmwareRoot: String = ""): File? {
        System.getProperty(PROP_PROGRAMMER)?.takeIf { it.isNotBlank() }?.let { p ->
            val f = File(p)
            val dir = if (f.isFile) f.parentFile else f
            if (dir != null && File(dir, PROGRAMMER_EXE).isFile) return dir
        }
        // 固件包目录通常就是 <MiniProgrammer>\升级文件
        val root = firmwareRoot.takeIf { it.isNotBlank() }?.let { File(it) }
        root?.parentFile?.let { parent ->
            if (File(parent, PROGRAMMER_EXE).isFile) return parent
        }
        val envDirs = listOfNotNull(
            System.getenv("ProgramFiles(x86)"),
            System.getenv("ProgramFiles"),
        ).map { File(it, "MiniProgrammer") }
        envDirs.firstOrNull { File(it, PROGRAMMER_EXE).isFile }?.let { return it }
        val driveDirs = runCatching {
            File.listRoots().flatMap { r ->
                listOf(File(r, "Program Files (x86)\\MiniProgrammer"), File(r, "Program Files\\MiniProgrammer"))
            }
        }.getOrDefault(emptyList())
        return driveDirs.firstOrNull { File(it, PROGRAMMER_EXE).isFile }
    }

    /** 本机全部 IPv4 地址（用于「必须落在 10.10.10.x」判定）。 */
    fun localIpv4(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { nic -> nic.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .map { it.hostAddress ?: "" }
            .filter { it.isNotBlank() }
    }.getOrDefault(emptyList())

    /** 该地址是否满足原厂要求（10.10.10.1 ~ 10.10.10.240）。 */
    fun isUpgradeSubnet(ip: String): Boolean {
        if (!ip.startsWith(DigiFirmwareSpec.PC_IP_PREFIX)) return false
        val last = ip.removePrefix(DigiFirmwareSpec.PC_IP_PREFIX).toIntOrNull() ?: return false
        return last in DigiFirmwareSpec.PC_IP_FROM..DigiFirmwareSpec.PC_IP_TO
    }

    /**
     * 升级前置检查。返回项按「阻塞项 → 提示项」排列，UI 直接逐条展示。
     * 全部 [FirmwareCheck.ok] 才允许启动原厂工具。
     */
    fun preflight(
        device: ScaleDevice,
        pkg: DigiFirmwarePackage?,
        firmwareRoot: String = "",
    ): List<FirmwareCheck> {
        val checks = mutableListOf<FirmwareCheck>()

        // 1. 机型必须属于原厂可升级机型
        val deviceModel = DigiFirmwareSpec.normalizeModel(device.model)
        // 110 系列（SM-110P/N）不在原厂下拉清单里，但用 SM101/SM101+ 的 STE47/STE48 包，
        // 由「屏幕单排/双排」决定选哪族，因此视为受支持。
        val is110 = deviceModel.startsWith("SM110")
        val supported = deviceModel in DigiFirmwareSpec.MODELS || is110
        checks += FirmwareCheck(
            "firmware.check.model",
            supported,
            when {
                is110 -> "${device.model}（110 系列：STE47 单排 / STE48 双排，按屏幕选族）"
                supported -> device.model
                else -> "该机型不在原厂升级清单（${DigiFirmwareSpec.MODELS.joinToString("/")}）"
            },
        )

        // 2. 必须选到与设备匹配的固件包
        checks += when {
            pkg == null -> FirmwareCheck("firmware.check.package", false, "请选择升级包")
            !pkg.matchesModel(device.model) ->
                FirmwareCheck("firmware.check.package", false, "所选包为 ${pkg.model.ifBlank { "未知机型" }}，与设备不符")
            !pkg.complete ->
                FirmwareCheck("firmware.check.package", false, pkg.warnings.joinToString("；").ifBlank { "包不完整" })
            else -> FirmwareCheck("firmware.check.package", true, "${pkg.model} v${pkg.version} · ${pkg.files.size} 个文件")
        }

        // 3. 原厂工具存在
        val programmer = resolveProgrammerDir(firmwareRoot)
        checks += FirmwareCheck(
            "firmware.check.tool",
            programmer != null,
            programmer?.absolutePath ?: "未找到 $PROGRAMMER_EXE，请在设置中指定固件包目录或安装原厂工具",
        )

        // 4. 本机 IP 必须落在 10.10.10.1-240（官方强制，否则原厂工具拒绝运行）
        val ips = localIpv4()
        val goodIp = ips.firstOrNull { isUpgradeSubnet(it) }
        checks += FirmwareCheck(
            "firmware.check.ip",
            goodIp != null,
            if (goodIp != null) goodIp
            else "本机 IP 需设为 10.10.10.1~240（当前：${ips.joinToString("、").ifBlank { "无 IPv4" }}）",
        )

        // 5. 秤端需进入「001 SCALE READY UPDATE」升级模式 —— 协议层面无法远程确认
        checks += FirmwareCheck("firmware.check.ready", true, "请在秤端确认显示 001 SCALE READY UPDATE")
        return checks
    }

    /** 启动原厂升级工具（工作目录设为其安装目录，工具依赖同目录资源）。 */
    fun launchProgrammer(firmwareRoot: String = ""): Result<File> = runCatching {
        check(System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "原厂升级工具仅支持 Windows"
        }
        val dir = resolveProgrammerDir(firmwareRoot) ?: error("未找到 $PROGRAMMER_EXE")
        val exe = File(dir, PROGRAMMER_EXE)
        ProcessBuilder(exe.absolutePath).directory(dir).start()
        log.info("launched DIGI programmer: {}", exe.absolutePath)
        exe
    }

    /** 是否为寺冈品牌（UI 决定是否显示「固件升级」入口）。 */
    fun supports(device: ScaleDevice): Boolean = device.brand == ScaleBrand.DIGI
}
