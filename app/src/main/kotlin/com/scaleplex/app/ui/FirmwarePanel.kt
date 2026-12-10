package com.scaleplex.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.scaleplex.app.AppState
import com.scaleplex.core.i18n.tr
import com.scaleplex.core.model.CommType
import com.scaleplex.core.model.DigiFirmwareFile
import com.scaleplex.core.model.DigiFirmwarePackage
import com.scaleplex.core.model.DigiFirmwareSpec
import com.scaleplex.core.model.FirmwareCheck
import com.scaleplex.core.model.FirmwareFileKind
import com.scaleplex.core.model.ScaleBrand
import com.scaleplex.core.model.ScaleDevice
import com.scaleplex.driver.impl.digi.DigiFtpFlasher
import com.scaleplex.driver.impl.digi.DigiUpgradeDiscovery
import com.scaleplex.driver.impl.mettler.MettlerUdpFlasher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.swing.JFileChooser

/**
 * 秤更新软件：面向「秤已进入 001 SCALE READY UPDATE、但不知道分到什么 IP」的场景。
 *
 * 三步：① 扫描 10.10.10.1~254 用端口指纹把秤找出来；② 选固件包并按官方顺序校验；
 * ③ 执行刷写。软件内原生刷写走 TCP 1321 最小 FTP（PORT 主动模式），
 * `.hey` 会先逐行校验再转成 1024K Fast Format 镜像；也可启动原厂 Mini Programmer 兜底。
 * 详见 [com.scaleplex.driver.impl.digi.DigiFtpFlasher] 的说明。
 */
/**
 * 刷机页的品牌维度（多品牌预留）。
 *
 * 目前只有寺冈（DIGI）接入了内置刷写；托利多 / 顶尖预留 [transport]，
 * 接入时只需新增驱动并把 [available] 打开，页面布局无需改动。
 */
private enum class FlashBrand(
    val labelKey: String,
    val transport: String,
    val available: Boolean,
) {
    DIGI("fw.brand.digi", "Ethernet · FTP", true),
    METTLER("fw.brand.mettler", "Ethernet · UDP 5001", true),
    /** 托利多 bPlus 下位机：ARTS/XML over TCP 3001，整包 zip 刷写（与 bCom/RL00 完全不同）。 */
    BPLUS("fw.brand.bplus", "Ethernet · ARTS 3001", true),
    TOP("fw.brand.top", "Serial / USB", false),
}

/** 品牌标签页：未接入驱动的品牌仍可点开，显示「待接入」。 */
@Composable
private fun BrandTab(label: String, selected: Boolean, available: Boolean, onClick: () -> Unit) {
    val bg = if (selected) MaterialTheme.colorScheme.primary
    else MaterialTheme.colorScheme.surfaceContainerHigh
    val fg = if (selected) MaterialTheme.colorScheme.onPrimary
    else MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = Modifier
            .background(bg, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label, fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = fg,
        )
        if (!available) {
            Spacer(Modifier.width(6.dp))
            Text(
                tr("fw.brand.pending"), fontSize = 9.5.sp,
                color = if (selected) fg.copy(alpha = 0.85f) else UiColors.Warn,
            )
        }
    }
}

/** 三步进度条：已完成打勾、当前高亮，可点击回退。 */
@Composable
private fun WizardStepBar(current: Int, labels: List<String>, onSelect: (Int) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        labels.forEachIndexed { i, label ->
            val n = i + 1
            val active = n == current
            val done = n < current
            Row(
                modifier = Modifier.clickable { onSelect(n) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .background(
                            if (active || done) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.surfaceContainerHighest,
                            RoundedCornerShape(50),
                        )
                        .padding(horizontal = 10.dp, vertical = 3.dp),
                ) {
                    Text(
                        if (done) "✓" else "$n",
                        fontSize = 11.sp, fontWeight = FontWeight.Bold,
                        color = if (active || done) MaterialTheme.colorScheme.onPrimary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    label, fontSize = 12.sp,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (active) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (i < labels.lastIndex) {
                Spacer(Modifier.width(10.dp))
                HorizontalDivider(
                    modifier = Modifier.width(36.dp),
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
                Spacer(Modifier.width(10.dp))
            }
        }
    }
}

@Composable
fun FirmwarePanel(state: AppState, refresh: MutableState<Int>) {
    val scope = rememberCoroutineScope()

    var scanning by remember { mutableStateOf(false) }
    var hosts by remember { mutableStateOf<List<DigiUpgradeDiscovery.UpgradeHost>>(emptyList()) }
    var selectedHost by remember { mutableStateOf<DigiUpgradeDiscovery.UpgradeHost?>(null) }
    var scannedOnce by remember { mutableStateOf(false) }
    /** 扫不到时手动填升级模式 IP（如 10.10.10.221）。 */
    var manualIp by remember { mutableStateOf("") }

    // 通用 IP 范围检测（多品牌）：默认预填本机网段的 1~254
    val localBase = remember { state.scaleService.localIpv4s().firstOrNull()?.substringBeforeLast('.') }
    var rangeStart by remember { mutableStateOf(localBase?.let { "$it.1" } ?: "") }
    var rangeEnd by remember { mutableStateOf(localBase?.let { "$it.254" } ?: "") }
    var detecting by remember { mutableStateOf(false) }

    // 托利多：UDP 5001 刷机（固件是本地文件，不走目录扫描）
    var mettlerFile by remember { mutableStateOf<java.io.File?>(null) }
    var mettlerFlashing by remember { mutableStateOf(false) }
    var mettlerProgress by remember { mutableStateOf(0f) }
    var mettlerProgressText by remember { mutableStateOf("") }
    var showMettlerConfirm by remember { mutableStateOf(false) }
    var mtInfo by remember { mutableStateOf<String?>(null) }
    var mtInfoBusy by remember { mutableStateOf(false) }
    var showEnterModeConfirm by remember { mutableStateOf(false) }
    var mtEntering by remember { mutableStateOf(false) }
    /** ARP 表里同网段的设备，用于判断秤是否连上了网线但没起服务。 */
    var arpHints by remember { mutableStateOf<List<String>>(emptyList()) }

    var localReady by remember { mutableStateOf(state.scaleService.digiUpgradeLocalReady()) }
    var localIps by remember { mutableStateOf(state.scaleService.digiUpgradeLocalIps()) }

    var rootPath by remember {
        mutableStateOf(
            state.config.digiFirmwarePath.ifBlank {
                state.scaleService.digiFirmwareRoot("")?.absolutePath ?: ""
            },
        )
    }
    var packages by remember { mutableStateOf<List<DigiFirmwarePackage>>(emptyList()) }
    /** 可切换的固件目录（根目录 + 各机型子目录），用于下拉直选。 */
    var dirGroups by remember { mutableStateOf<List<String>>(emptyList()) }
    var selected by remember { mutableStateOf<DigiFirmwarePackage?>(null) }
    // 110 系列的包在库里标的是 SM101（STE47 单排）/ SM101+（STE48 双排），
    // 所以固定了主板族时，机型也应落到 SM101，否则筛不出包。
    var modelOverride by remember {
        mutableStateOf(
            when (state.config.digiFirmwareFamily) {
                "STE47", "STE48" -> "SM101"
                "SM100", "SM100+", "STE16" -> "SM100"
                else -> DigiFirmwareSpec.MODELS.first()
            },
        )
    }
    var onlyMatching by remember { mutableStateOf(true) }
    /** 主板族过滤：空 = 全部；STE47 单排 / STE48 双排。取配置，现场只需定一次。 */
    var familyFilter by remember { mutableStateOf(state.config.digiFirmwareFamily) }

    var checks by remember { mutableStateOf<List<FirmwareCheck>>(emptyList()) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    // 原生刷写状态
    var showConfirm by remember { mutableStateOf(false) }
    var flashing by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0f) }
    var progressText by remember { mutableStateOf("") }
    var lastSentAt by remember { mutableStateOf(0L) }
    /** 刷写成功过：显示「刷写后」收尾指引（重启回原 IP / PLU 被清空需还原）。 */
    var flashDone by remember { mutableStateOf(false) }
    /** 刷写结果横幅：true=成功 / false=失败，配一段说明。置顶显示，刷完不消失。 */
    var flashResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    /** 刷写结束时的最后一条进度，留在结果横幅里回看。 */
    var finalProgress by remember { mutableStateOf("") }

    // 单文件刷写：逐个文件刷，主程序必须先通过校验才可点
    var singleFile by remember { mutableStateOf<DigiFirmwareFile?>(null) }
    var showSingleConfirm by remember { mutableStateOf(false) }

    val devices = remember(refresh.value) { state.scaleService.devices() }
    fun deviceFor(host: DigiUpgradeDiscovery.UpgradeHost?): ScaleDevice? =
        host?.let { h -> devices.firstOrNull { it.ip == h.ip } }

    val targetModel: String = deviceFor(selectedHost)?.model?.takeIf { it.isNotBlank() } ?: modelOverride

    fun scanHosts() {
        scanning = true
        message = ""
        localReady = state.scaleService.digiUpgradeLocalReady()
        localIps = state.scaleService.digiUpgradeLocalIps()
        scope.launch {
            runCatching { state.scaleService.scanDigiUpgradeMode() }.fold(
                onSuccess = {
                    hosts = it
                    selectedHost = it.firstOrNull { h -> h.confirmed } ?: it.firstOrNull()
                    if (it.isEmpty()) message = tr("fw.page.scanNone")
                },
                onFailure = { message = it.message ?: "scan failed" },
            )
            // 即使 1321 没开，ARP 表也能告诉我们秤有没有连上这个网段
            arpHints = withContext(Dispatchers.IO) {
                DigiUpgradeDiscovery.arpTable()
                    .filterKeys { it.startsWith(DigiUpgradeDiscovery.SUBNET_PREFIX) }
                    .entries
                    .sortedBy { e -> e.key.substringAfterLast('.').toIntOrNull() ?: 0 }
                    .map { "${it.key} ${it.value}" }
            }
            scanning = false
            scannedOnce = true
        }
    }

    /**
     * 通用 IP 范围检测（多品牌）：任意起止 IP + 通用端口。
     *
     * 与 [scanHosts] 的「固定 10.10.10.x + 寺冈指纹」不同，这条路覆盖
     * 托利多 5001、佰伦斯 5002 等，且不改任何秤端状态。
     */
    fun detectRange() {
        val start = rangeStart.trim()
        if (start.isBlank()) {
            message = tr("fw.page.rangeBad")
            return
        }
        detecting = true
        message = ""
        scope.launch {
            val list = withContext(Dispatchers.IO) {
                runCatching { state.scaleService.scanIpRange(start, rangeEnd.trim()) }
            }
            list.fold(
                onSuccess = { found ->
                    if (found.isEmpty() && DigiUpgradeDiscovery.expandRange(start, rangeEnd.trim()).isEmpty()) {
                        message = tr("fw.page.rangeBad")
                    } else {
                        hosts = found
                        selectedHost = found.firstOrNull { h -> h.confirmed } ?: found.firstOrNull()
                        if (found.isEmpty()) message = tr("fw.page.scanNone")
                    }
                },
                onFailure = { message = it.message ?: "detect failed" },
            )
            arpHints = withContext(Dispatchers.IO) {
                runCatching {
                    DigiUpgradeDiscovery.arpTable().entries
                        .sortedBy { e -> e.key }
                        .take(8)
                        .map { "${it.key} ${it.value}" }
                }.getOrDefault(emptyList())
            }
            detecting = false
            scannedOnce = true
        }
    }

    /** 托利多刷写：UDP 5001，逐帧等应答；进度按 20 帧节流上报，避免刷界面。 */
    fun startMettlerFlash() {
        val host = selectedHost ?: return
        val file = mettlerFile ?: return
        showMettlerConfirm = false
        mettlerFlashing = true
        mettlerProgress = 0f
        mettlerProgressText = ""
        flashResult = null
        message = ""
        scope.launch {
            val r = state.scaleService.flashMettlerFirmware(host.ip, file.absolutePath) { pg ->
                if (pg.seq % 10 == 0 || pg.seq == pg.total - 1) {
                    scope.launch {
                        mettlerProgress = pg.percent / 100f
                        mettlerProgressText = "${pg.seq + 1} / ${pg.total}（${pg.percent}%）"
                    }
                }
            }
            mettlerFlashing = false
            flashResult = if (r.ok) {
                true to (
                    tr("mt.done").replace("%s", r.frames.toString()) + " · " +
                        tr("mt.elapsed")
                            .replace("%sec%", "%.1f".format(r.elapsedSec))
                            .replace("%ms%", "%.1f".format(r.msPerFrame)) +
                        if (r.retransmits > 0) " · " + tr("mt.retrans").replace(
                            "%n%", r.retransmits.toString(),
                        ) else ""
                    )
            } else {
                false to r.error.ifBlank { "failed" }
            }
            // 刷完后顺手读一次 3001，核对秤内应用版本（秤可能正在重启，失败就忽略）
            if (r.ok) {
                val ver = state.scaleService.readMettlerInfo(host.ip).getOrNull()?.version
                if (!ver.isNullOrBlank()) {
                    flashResult = flashResult?.let { (ok, msg) ->
                        ok to (msg + " · " + tr("mt.versionAfter").replace("%v%", ver))
                    }
                }
            }
            message = flashResult?.second ?: ""
        }
    }

    /** 更换固件目录（顶部操作条与底部按钮共用）。 */
    fun chooseRoot() {        val chooser = JFileChooser()
        chooser.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
            rootPath = chooser.selectedFile.absolutePath
            state.config = state.config.copy(digiFirmwarePath = rootPath)
        }
    }

    /**
     * 选**单个**固件文件直接刷（不用整包）：`.txb` = 64K 设置区、`.bin` 字库、`.bap` 位图、`.hey/.hex` 主程序。
     *
     * 解析后直接弹二次确认（和包内单文件「刷写」按钮同一条路径）。
     */
    fun chooseSingleFirmware() {
        val chooser = JFileChooser()
        chooser.fileSelectionMode = JFileChooser.FILES_ONLY
        chooser.dialogTitle = tr("fw.page.pickSingle")
        if (chooser.showOpenDialog(null) != JFileChooser.APPROVE_OPTION) return
        val f = chooser.selectedFile
        val parsed = state.scaleService.digiFirmwareFile(f.absolutePath)
        if (parsed == null) {
            message = tr("fw.page.pickSingleBad").replace("%s", f.name)
            return
        }
        singleFile = parsed
        showSingleConfirm = true
    }

    /** 扫不到时手动加一台：多端口探测后加入列表并选中，仍可继续刷写。 */
    fun addManualHost() {
        val ip = manualIp.trim()
        if (ip.isBlank()) return
        scope.launch {
            val open = withContext(Dispatchers.IO) {
                listOf(1321, 1021, 21, 2000, 3001, 5002, 2305).filter { p ->
                    runCatching {
                        java.net.Socket().use { s -> s.connect(java.net.InetSocketAddress(ip, p), 600) }
                        true
                    }.getOrDefault(false)
                }
            }
            val greeting = if (open.contains(DigiFtpFlasher.PORT) || open.contains(DigiFtpFlasher.SM100_PORT)) {
                withContext(Dispatchers.IO) { DigiFtpFlasher.probe(ip).getOrNull().orEmpty() }
            } else ""
            val host = DigiUpgradeDiscovery.UpgradeHost(ip = ip, openPorts = open, greeting = greeting)
            hosts = (hosts.filterNot { it.ip == ip } + host)
                .sortedBy { it.ip.substringAfterLast('.').toIntOrNull() ?: 0 }
            selectedHost = host
            scannedOnce = true
            message = if (greeting.isNotBlank()) {
                tr("fw.page.manualOk").replace("%s", ip)
            } else {
                tr("fw.page.manualWarn").replace("%s", ip)
            }
        }
    }

    fun loadPackages(path: String) {
        scope.launch {
            val list = withContext(Dispatchers.IO) {
                runCatching { state.scaleService.digiFirmwarePackages(path) }.getOrDefault(emptyList())
            }
            packages = list
            // 机型切到 SM100 时，遗留的 STE47/STE48 族过滤会把 SM100 包全藏掉，自动放宽。
            val fam = state.config.digiFirmwareFamily.let { f ->
                if (DigiFirmwareSpec.normalizeModel(targetModel) == "SM100" &&
                    f in setOf("STE47", "STE48")
                ) "" else f
            }
            fun inFamily(p: DigiFirmwarePackage) = fam.isBlank() || p.family == fam
            selected = list.firstOrNull { p -> p.matchesModel(targetModel) && p.complete && inFamily(p) }
                ?: list.firstOrNull { p -> p.matchesModel(targetModel) && inFamily(p) }
                ?: list.firstOrNull { p -> p.matchesModel(targetModel) && p.complete }
                ?: list.firstOrNull { p -> p.matchesModel(targetModel) }
                ?: list.firstOrNull()
            // 可切换的固件目录（自动根目录 + 其下按机型分的子目录）
            dirGroups = runCatching { state.scaleService.digiFirmwareGroups(path) }
                .getOrDefault(emptyList())
        }
    }

    LaunchedEffect(rootPath) { loadPackages(rootPath) }

    // 切族后自动把选中包切到该族里最合适的（完整优先、版本已由扫描排序）
    LaunchedEffect(familyFilter, packages) {
        if (familyFilter.isBlank()) return@LaunchedEffect
        val candidates = packages.filter { it.matchesModel(targetModel) && it.family == familyFilter }
        val best = candidates.firstOrNull { it.complete } ?: candidates.firstOrNull() ?: return@LaunchedEffect
        if (selected?.location != best.location) selected = best
    }

    // 前置检查：放在后台，避免探测网卡/磁盘卡住界面
    LaunchedEffect(selected, selectedHost, targetModel, rootPath) {
        val synthetic = deviceFor(selectedHost) ?: ScaleDevice(
            id = 0,
            name = selectedHost?.ip ?: tr("fw.page.noHost"),
            brand = ScaleBrand.DIGI,
            model = targetModel,
            commType = CommType.UDP,
            ip = selectedHost?.ip ?: "",
        )
        checks = withContext(Dispatchers.IO) {
            state.scaleService.digiFirmwarePreflight(synthetic, selected, rootPath)
        }
    }

    // 机型切到 SM100 时，遗留的 STE47/STE48 族过滤会把 SM100 包全藏掉，自动放宽为「全部」
    val effectiveFamily = if (DigiFirmwareSpec.normalizeModel(targetModel) == "SM100" &&
        familyFilter in setOf("STE47", "STE48")) "" else familyFilter
    val visible = packages.filter { p ->
        (onlyMatching.not() || p.matchesModel(targetModel)) &&
            (effectiveFamily.isBlank() || p.family == effectiveFamily)
    }
    val blocking = checks.count { !it.ok }

    // ---------- 品牌 + 三步向导 ----------
    var brand by remember { mutableStateOf(FlashBrand.DIGI) }
    var step by remember { mutableStateOf(1) }
    var showAdvanced by remember { mutableStateOf(false) }
    var showTips by remember { mutableStateOf(false) }
    var probing by remember { mutableStateOf(false) }


    Column(modifier = Modifier.fillMaxSize()) {
        PanelHeader(
            title = tr("fw.page.title"),
            subtitle = tr("fw.page.subtitle"),
            actions = {
                if (step == 1 && brand.available) {
                    M3Button(
                        if (scanning) tr("fw.page.scanning") else tr("fw.page.scan"),
                        tone = BtnTone.Primary,
                        enabled = !scanning,
                        onClick = { scanHosts() },
                    )
                }
            },
        )

        // 品牌切换：多品牌预留，未接入驱动直接标「待接入」
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FlashBrand.values().forEach { b ->
                BrandTab(
                    label = tr(b.labelKey),
                    selected = brand == b,
                    available = b.available,
                    onClick = { brand = b; step = 1 },
                )
            }
            Spacer(Modifier.weight(1f))
            Text(
                tr("fw.wizard.transport").replace("%s", brand.transport),
                fontSize = 10.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(10.dp))

        if (!brand.available) {
            M3Card(modifier = Modifier.fillMaxWidth(), padding = PaddingValues(20.dp)) {
                Text(
                    tr("fw.brand.pendingHint")
                        .replace("%s", tr(brand.labelKey))
                        .replace("%s", tr("fw.brand.digi")),
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else if (brand == FlashBrand.METTLER) {
            // 托利多 bCom / RL00：原厂「UDPFlashCHS」式的批量列表页（IP 段生成 → 在线检测 → 逐行进度）
            MettlerFlashPage(state)
        } else if (brand == FlashBrand.BPLUS) {
            // 托利多 bPlus 下位机：ARTS 3001 整包刷写（配置 + 固件 + 镜像版本）
            BplusFlashPage(state)
        } else {
            WizardStepBar(
                current = step,
                labels = listOf(
                    tr("fw.wizard.step1"),
                    tr("fw.wizard.step2"),
                    tr("fw.wizard.step3"),
                ),
                onSelect = { step = it },
            )
            Spacer(Modifier.height(12.dp))

            Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                when (step) {
                    // ================= 第 1 步：连接设备 =================
                    1 -> Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Column(Modifier.width(720.dp)) {
                            Text(
                                tr("fw.wizard.step1Hint"),
                                fontSize = 11.sp, lineHeight = 16.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(10.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                M3Button(
                                    if (scanning) tr("fw.page.scanning") else tr("fw.page.scan"),
                                    tone = BtnTone.Primary, enabled = !scanning,
                                    onClick = { scanHosts() },
                                )
                                Spacer(Modifier.width(10.dp))
                                Text(
                                    if (localReady) "✓ ${localIps.joinToString("、")}"
                                    else "✕ ${tr("fw.page.localBad")}",
                                    fontSize = 11.sp,
                                    color = if (localReady) MaterialTheme.colorScheme.onSurfaceVariant
                                    else UiColors.Error,
                                )
                                Spacer(Modifier.weight(1f))
                                M3Button(
                                    if (showAdvanced) tr("fw.wizard.advancedHide")
                                    else tr("fw.wizard.advanced"),
                                    tone = BtnTone.Ghost, small = true,
                                    onClick = { showAdvanced = !showAdvanced },
                                )
                            }

                            // 通用 IP 范围检测：托利多/顶尖等品牌的「IP 起止 + 在线检测」形态
                            Spacer(Modifier.height(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(tr("fw.page.ipRange"), fontSize = 11.5.sp)
                                Spacer(Modifier.width(6.dp))
                                M3TextField(
                                    value = rangeStart,
                                    onValueChange = { rangeStart = it },
                                    modifier = Modifier.width(132.dp),
                                    placeholder = "192.168.0.1",
                                )
                                Text(
                                    "  —  ", fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                M3TextField(
                                    value = rangeEnd,
                                    onValueChange = { rangeEnd = it },
                                    modifier = Modifier.width(132.dp),
                                    placeholder = "192.168.0.254",
                                )
                                Spacer(Modifier.width(8.dp))
                                M3Button(
                                    if (detecting) tr("fw.page.scanning") else tr("fw.page.detect"),
                                    tone = BtnTone.Outlined, small = true,
                                    enabled = !detecting && !scanning,
                                    onClick = { detectRange() },
                                )
                                Spacer(Modifier.width(6.dp))
                                M3Button(
                                    tr("fw.page.clearList"), tone = BtnTone.Ghost, small = true,
                                    enabled = hosts.isNotEmpty(),
                                    onClick = {
                                        hosts = emptyList()
                                        selectedHost = null
                                        scannedOnce = false
                                        message = ""
                                    },
                                )
                            }
                            Text(
                                tr("fw.page.rangeHint"),
                                fontSize = 9.5.sp, lineHeight = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )

                            if (showAdvanced) {
                                Spacer(Modifier.height(10.dp))
                                M3Card(modifier = Modifier.fillMaxWidth(), padding = PaddingValues(14.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        M3TextField(
                                            value = manualIp,
                                            onValueChange = { manualIp = it },
                                            modifier = Modifier.weight(1f),
                                            placeholder = tr("fw.page.manualIp"),
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        M3Button(
                                            tr("fw.page.addIp"), small = true, tone = BtnTone.Outlined,
                                            enabled = manualIp.isNotBlank(),
                                            onClick = { addManualHost() },
                                        )
                                    }
                                    Text(
                                        tr("fw.page.manualHint"),
                                        fontSize = 10.sp, lineHeight = 14.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    Text(tr("fw.page.local"), fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                    Text(
                                        (if (localReady) "${tr("fw.page.localOk")} " else "${tr("fw.page.localBad")} ") +
                                            localIps.joinToString("、").ifBlank { "-" },
                                        fontSize = 10.5.sp,
                                        color = if (localReady) MaterialTheme.colorScheme.onSurfaceVariant
                                        else UiColors.Error,
                                    )
                                    Text(
                                        tr("fw.page.localHint"),
                                        fontSize = 10.sp, lineHeight = 14.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    if (arpHints.isNotEmpty()) {
                                        Spacer(Modifier.height(6.dp))
                                        Text(
                                            tr("fw.page.arpHint").replace("%s", arpHints.joinToString("、")),
                                            fontSize = 10.sp, lineHeight = 14.sp, color = UiColors.Warn,
                                        )
                                    }
                                    Spacer(Modifier.height(8.dp))
                                    M3Button(
                                        if (probing) tr("fw.page.probing") else tr("fw.page.probeStor"),
                                        small = true, tone = BtnTone.Outlined,
                                        enabled = !busy && !flashing && !probing && selectedHost != null,
                                        onClick = {
                                            val host = selectedHost ?: return@M3Button
                                            probing = true
                                            message = ""
                                            scope.launch {
                                                val r = state.scaleService.probeDigiStor(host.ip, targetModel)
                                                message = r.fold(
                                                    { tr("fw.page.probeOk").replace("%s", it) },
                                                    { tr("fw.page.probeFail").replace("%s", it.message ?: "failed") },
                                                )
                                                probing = false
                                            }
                                        },
                                    )
                                    Text(
                                        tr("fw.page.probeHint"),
                                        fontSize = 10.sp, lineHeight = 14.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }

                            Spacer(Modifier.height(12.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(tr("fw.page.hosts"), fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                Spacer(Modifier.weight(1f))
                                Text(
                                    if (scanning) tr("fw.page.scanning")
                                    else tr("fw.page.found").replace("%s", hosts.size.toString()),
                                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                                border = androidx.compose.foundation.BorderStroke(
                                    1.dp, MaterialTheme.colorScheme.outlineVariant,
                                ),
                                modifier = Modifier.fillMaxWidth().height(340.dp),
                            ) {
                                if (hosts.isEmpty()) {
                                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                        Text(
                                            if (!scannedOnce) tr("fw.page.hintScan") else tr("fw.page.scanNone"),
                                            fontSize = 12.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                } else {
                                    LazyColumn(Modifier.fillMaxSize()) {
                                        items(hosts.size, key = { hosts[it].ip }) { i ->
                                            val h = hosts[i]
                                            val sel = selectedHost?.ip == h.ip
                                            val dev = deviceFor(h)
                                            Column(
                                                Modifier.fillMaxWidth()
                                                    .background(
                                                        if (sel) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                                        else Color.Transparent,
                                                    )
                                                    .clickable { selectedHost = h }
                                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                            ) {
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    Text(h.ip, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                                    Spacer(Modifier.width(8.dp))
                                                    StatusChip(
                                                        if (h.confirmed) tr("fw.page.confirmed")
                                                        else tr("fw.page.online"),
                                                        if (h.confirmed) ChipTone.Success else ChipTone.Warn,
                                                    )
                                                    Spacer(Modifier.weight(1f))
                                                    Text(
                                                        "${h.latencyMs}ms", fontSize = 10.5.sp,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    )
                                                }
                                                Text(
                                                    buildString {
                                                        if (h.openPorts.isNotEmpty()) {
                                                            append("port=" + h.openPorts.joinToString(","))
                                                        }
                                                        if (h.udpPorts.isNotEmpty()) {
                                                            append(" · udp=" + h.udpPorts.joinToString(","))
                                                        }
                                                        if (h.icmp && h.openPorts.isEmpty() && h.udpPorts.isEmpty()) {
                                                            append(" · " + tr("fw.page.icmpOk"))
                                                        }
                                                        if (h.mac.isNotBlank()) append(" · " + h.mac)
                                                        dev?.let {
                                                            append(" · " + (it.name.ifBlank { it.model }) + " " + it.model)
                                                        }
                                                    },
                                                    fontSize = 10.5.sp,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                        }
                                    }
                                }
                            }
                            // 托利多：读 3001 拿秤号 / 部门 / 应用版本（只读，刷前刷后都能核对）
                            if (brand == FlashBrand.METTLER) {
                                Spacer(Modifier.height(8.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    M3Button(
                                        if (mtInfoBusy) tr("mt.infoReading") else tr("mt.infoRead"),
                                        small = true, tone = BtnTone.Outlined,
                                        enabled = !mtInfoBusy && selectedHost != null,
                                        onClick = {
                                            val host = selectedHost ?: return@M3Button
                                            mtInfoBusy = true
                                            mtInfo = null
                                            scope.launch {
                                                val r = state.scaleService.readMettlerInfo(host.ip)
                                                mtInfo = r.fold(
                                                    { tr("mt.infoOk").replace("%s", it.summary) },
                                                    { tr("mt.infoFail").replace("%s", it.message ?: "failed") },
                                                )
                                                mtInfoBusy = false
                                            }
                                        },
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    M3Button(
                                        if (mtEntering) tr("mt.entering") else tr("mt.enterMode"),
                                        small = true, tone = BtnTone.Primary,
                                        enabled = !mtEntering && !busy && selectedHost != null,
                                        onClick = { showEnterModeConfirm = true },
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Text(
                                        mtInfo ?: tr("mt.infoHint"),
                                        fontSize = 11.sp, lineHeight = 16.sp,
                                        color = if (mtInfo == null) MaterialTheme.colorScheme.onSurfaceVariant
                                        else MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                            if (message.isNotBlank()) {
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    message, fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    // ================= 第 2 步：选择固件 =================
                    2 -> if (brand == FlashBrand.METTLER) {
                        MettlerFirmwareStep(
                            file = mettlerFile,
                            onPick = {
                                val chooser = JFileChooser()
                                chooser.fileSelectionMode = JFileChooser.FILES_ONLY
                                chooser.dialogTitle = tr("mt.pickFile")
                                if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                                    mettlerFile = chooser.selectedFile
                                    message = ""
                                }
                            },
                        )
                    } else Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Column(Modifier.width(900.dp)) {
                            Text(
                                tr("fw.wizard.step2Hint"),
                                fontSize = 11.sp, lineHeight = 16.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(10.dp))

                            // 固件目录（可直选子目录，换目录即重新扫描）
                            val dirOptions = remember(dirGroups, rootPath) {
                                val all = if (rootPath.isBlank()) dirGroups
                                else (listOf(rootPath) + dirGroups).distinct()
                                all.mapIndexed { i, p ->
                                    val name = java.io.File(p).name.ifBlank { p }
                                    p to if (i == 0) "${tr("fw.page.dirAll")} · $name" else name
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(tr("fw.page.dir"), fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                Spacer(Modifier.width(8.dp))
                                M3Select(
                                    value = rootPath,
                                    options = dirOptions,
                                    onSelect = { picked ->
                                        rootPath = picked
                                        state.config = state.config.copy(digiFirmwarePath = picked)
                                    },
                                    modifier = Modifier.weight(1f),
                                    placeholder = tr("fw.page.dirPick"),
                                )
                                Spacer(Modifier.width(6.dp))
                                M3Button(
                                    tr("fw.page.chooseRoot"), small = true, tone = BtnTone.Outlined,
                                    onClick = { chooseRoot() },
                                )
                                Spacer(Modifier.width(6.dp))
                                M3Button(
                                    tr("fw.page.openRoot"), small = true, tone = BtnTone.Ghost,
                                    onClick = {
                                        if (rootPath.isNotBlank()) {
                                            runCatching {
                                                java.awt.Desktop.getDesktop().open(java.io.File(rootPath))
                                            }.onFailure { message = tr("fw.openFolderFailed") }
                                        }
                                    },
                                )
                                Spacer(Modifier.width(6.dp))
                                // 单文件直刷：.txb（64K 设置）/ .bin（字库）/ .bap（位图）/ .hey、.hex（主程序）
                                M3Button(
                                    tr("fw.page.pickSingle"), small = true, tone = BtnTone.Outlined,
                                    enabled = !busy && !flashing,
                                    onClick = { chooseSingleFirmware() },
                                )
                            }
                            Spacer(Modifier.height(10.dp))

                            M3Card(modifier = Modifier.fillMaxWidth(), padding = PaddingValues(16.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(tr("fw.page.packages"), fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                    Spacer(Modifier.width(10.dp))
                                    Text(
                                        "$targetModel · ${tr("fw.page.supported")}",
                                        fontSize = 10.5.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Spacer(Modifier.weight(1f))
                                    androidx.compose.material3.Checkbox(onlyMatching, { onlyMatching = it })
                                    Text(tr("fw.page.onlyMatching"), fontSize = 11.sp)
                                    Spacer(Modifier.width(12.dp))
                                    Text(tr("fw.page.family"), fontSize = 11.sp)
                                    Spacer(Modifier.width(6.dp))
                                    M3Select(
                                        value = familyFilter,
                                        options = buildList {
                                            add("" to tr("fw.page.familyAll"))
                                            DigiFirmwareSpec.FAMILIES.forEach { (f, label) -> add(f to "$f · $label") }
                                        },
                                        onSelect = {
                                            familyFilter = it
                                            state.config = state.config.copy(digiFirmwareFamily = it)
                                            if (deviceFor(selectedHost) == null) {
                                                modelOverride = when (it) {
                                                    "STE47", "STE48" -> "SM101"
                                                    "SM100", "SM100+", "STE16" -> "SM100"
                                                    else -> modelOverride
                                                }
                                            }
                                        },
                                        modifier = Modifier.width(160.dp),
                                        placeholder = tr("fw.page.familyAll"),
                                    )
                                }

                                if (deviceFor(selectedHost) == null) {
                                    Spacer(Modifier.height(8.dp))
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            tr("fw.page.model"), fontSize = 11.5.sp,
                                            modifier = Modifier.width(72.dp),
                                        )
                                        M3Select(
                                            value = modelOverride,
                                            options = DigiFirmwareSpec.MODELS.map { it to it },
                                            onSelect = { picked ->
                                                modelOverride = picked
                                                // 切到 SM100 时自动把固件目录指到同级的「SM100升级文件」
                                                if (DigiFirmwareSpec.normalizeModel(picked) == "SM100" &&
                                                    !rootPath.contains("SM100", ignoreCase = true)
                                                ) {
                                                    val parent = java.io.File(rootPath).parentFile
                                                    val sm100 = parent?.let { java.io.File(it, "SM100升级文件") }
                                                    if (sm100 != null && sm100.isDirectory) {
                                                        rootPath = sm100.absolutePath
                                                        state.config = state.config.copy(digiFirmwarePath = rootPath)
                                                    }
                                                }
                                            },
                                            modifier = Modifier.width(150.dp),
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            tr("fw.page.modelHint"), fontSize = 10.5.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }

                                // 机型/族警告默认只占一行，避免长段文字把页面撑乱
                                Spacer(Modifier.height(6.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "⚠ " + tr("fw.page.modelWarn"),
                                        fontSize = 10.5.sp,
                                        color = UiColors.Warn,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    M3Button(
                                        if (showTips) tr("fw.wizard.collapse") else tr("fw.wizard.details"),
                                        tone = BtnTone.Ghost, small = true,
                                        onClick = { showTips = !showTips },
                                    )
                                }
                                if (showTips) {
                                    Text(
                                        tr("fw.page.modelWarn"),
                                        fontSize = 10.5.sp, lineHeight = 15.sp, color = UiColors.Warn,
                                    )
                                    if (DigiFirmwareSpec.normalizeModel(targetModel) == "SM100" &&
                                        !rootPath.contains("SM100", ignoreCase = true)
                                    ) {
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            tr("fw.page.sm100DirHint"), fontSize = 10.5.sp,
                                            lineHeight = 15.sp, color = UiColors.Warn,
                                        )
                                    }
                                    if (DigiFirmwareSpec.normalizeModel(targetModel) == "SM100") {
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            tr("fw.page.sm100MainHint"), fontSize = 10.5.sp,
                                            lineHeight = 15.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }

                                Spacer(Modifier.height(8.dp))
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                                    border = androidx.compose.foundation.BorderStroke(
                                        1.dp, MaterialTheme.colorScheme.outlineVariant,
                                    ),
                                    modifier = Modifier.fillMaxWidth().height(180.dp),
                                ) {
                                    if (visible.isEmpty()) {
                                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                            Text(
                                                tr("fw.noPackage"), fontSize = 12.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    } else {
                                        LazyColumn(Modifier.fillMaxSize()) {
                                            items(visible.size, key = { visible[it].location }) { i ->
                                                val pk = visible[i]
                                                val sel = selected?.location == pk.location
                                                Row(
                                                    Modifier.fillMaxWidth()
                                                        .background(
                                                            if (sel) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                                            else Color.Transparent,
                                                        )
                                                        .clickable { selected = pk }
                                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                ) {
                                                    Text(pk.model.ifBlank { "?" }, Modifier.width(56.dp), fontSize = 12.sp)
                                                    Text("v${pk.version.ifBlank { "-" }}", Modifier.width(54.dp), fontSize = 12.sp)
                                                    Text(
                                                        pk.name, Modifier.weight(1f), fontSize = 12.sp,
                                                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                                                    )
                                                    Text(
                                                        "${pk.files.size}${tr("firmware.filesUnit")}",
                                                        Modifier.width(58.dp), fontSize = 10.5.sp,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    )
                                                    Text(
                                                        formatSize(pk.totalBytes), Modifier.width(70.dp),
                                                        fontSize = 10.5.sp,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    )
                                                    if (pk.family.isNotBlank()) {
                                                        Text(
                                                            DigiFirmwareSpec.familyLabel(pk.family),
                                                            Modifier.width(104.dp), fontSize = 10.sp,
                                                            color = MaterialTheme.colorScheme.primary,
                                                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                                                        )
                                                    }
                                                    StatusChip(
                                                        if (pk.complete) tr("firmware.complete")
                                                        else tr("firmware.incomplete"),
                                                        if (pk.complete) ChipTone.Success else ChipTone.Warn,
                                                    )
                                                }
                                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                            }
                                        }
                                    }
                                }

                                selected?.let { pkg ->
                                    Spacer(Modifier.height(10.dp))
                                    Text(
                                        tr("firmware.section.files") + "  ·  " + tr("firmware.orderHint") +
                                            "  ·  " + tr("fw.page.rowHint"),
                                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    pkg.orderedFiles().forEach { f ->
                                        Row(
                                            Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                tr("firmware.kind.${f.kind.key}"), Modifier.width(58.dp),
                                                fontSize = 11.sp, fontWeight = FontWeight.Medium,
                                            )
                                            Text(
                                                f.name, Modifier.weight(1f), fontSize = 11.sp,
                                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(f.version, Modifier.width(42.dp), fontSize = 11.sp)
                                            Text(
                                                f.addressRange, Modifier.width(120.dp), fontSize = 10.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            Text(
                                                formatSize(f.size), Modifier.width(62.dp), fontSize = 10.5.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                            if (!f.valid) {
                                                Text(
                                                    tr("firmware.badFile"), Modifier.width(56.dp),
                                                    fontSize = 10.sp, color = MaterialTheme.colorScheme.error,
                                                )
                                            } else {
                                                Spacer(Modifier.width(56.dp))
                                            }
                                            val rowEnabled = !busy && !flashing && selectedHost != null &&
                                                (f.kind != FirmwareFileKind.MAIN || f.valid)
                                            M3Button(
                                                tr("fw.page.flashRow"),
                                                small = true, tone = BtnTone.Primary,
                                                enabled = rowEnabled,
                                                modifier = Modifier.width(62.dp),
                                                onClick = {
                                                    singleFile = f
                                                    showSingleConfirm = true
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // ================= 第 3 步：刷写 =================
                    else -> if (brand == FlashBrand.METTLER) {
                        MettlerFlashStep(
                            file = mettlerFile,
                            host = selectedHost,
                            flashing = mettlerFlashing,
                            progress = mettlerProgress,
                            progressText = mettlerProgressText,
                            result = flashResult,
                            message = message,
                            onStart = { showMettlerConfirm = true },
                        )
                    } else Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Column(Modifier.width(760.dp)) {
                            // 结果横幅：常驻，刷完不消失
                            flashResult?.let { (ok, detail) ->
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (ok) UiColors.Success.copy(alpha = 0.14f)
                                    else MaterialTheme.colorScheme.errorContainer,
                                    border = androidx.compose.foundation.BorderStroke(
                                        1.dp,
                                        if (ok) UiColors.Success else MaterialTheme.colorScheme.error,
                                    ),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.Top) {
                                        Text(
                                            if (ok) "✓" else "✕", fontSize = 20.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (ok) UiColors.Success else MaterialTheme.colorScheme.error,
                                        )
                                        Spacer(Modifier.width(10.dp))
                                        Column {
                                            Text(
                                                if (ok) tr("fw.page.resultOk") else tr("fw.page.resultFail"),
                                                fontSize = 14.sp, fontWeight = FontWeight.Bold,
                                                color = if (ok) UiColors.Success
                                                else MaterialTheme.colorScheme.error,
                                            )
                                            Spacer(Modifier.height(3.dp))
                                            Text(detail, fontSize = 11.5.sp, lineHeight = 16.sp)
                                            if (finalProgress.isNotBlank()) {
                                                Spacer(Modifier.height(3.dp))
                                                Text(
                                                    finalProgress, fontSize = 10.5.sp,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                )
                                            }
                                        }
                                    }
                                }
                                Spacer(Modifier.height(10.dp))
                            }

                            Text(
                                tr("fw.wizard.step3Hint"),
                                fontSize = 11.sp, lineHeight = 16.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(Modifier.height(8.dp))

                            // 本次目标摘要
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        selectedHost?.let { "${it.ip} · port=" + it.openPorts.joinToString(",") }
                                        ?: tr("fw.wizard.noHost"),
                                        fontSize = 12.sp, fontWeight = FontWeight.Medium,
                                    )
                                    Spacer(Modifier.weight(1f))
                                    Text(
                                        selected?.let { "${it.model} v${it.version}" } ?: "-",
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            Spacer(Modifier.height(10.dp))

                            M3Card(modifier = Modifier.fillMaxWidth(), padding = PaddingValues(16.dp)) {
                                Text(
                                    tr("firmware.section.preflight"),
                                    fontSize = 13.sp, fontWeight = FontWeight.Medium,
                                )
                                Spacer(Modifier.height(6.dp))
                                checks.forEach { c ->
                                    Row(
                                        Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                        verticalAlignment = Alignment.Top,
                                    ) {
                                        Text(
                                            if (c.ok) "✓" else "✕", Modifier.width(18.dp), fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = if (c.ok) UiColors.Success else UiColors.Error,
                                        )
                                        Text(
                                            "${tr(c.key)}：${c.detail}",
                                            fontSize = 11.5.sp,
                                            color = if (c.ok) MaterialTheme.colorScheme.onSurfaceVariant
                                            else MaterialTheme.colorScheme.error,
                                        )
                                    }
                                }

                                Spacer(Modifier.height(12.dp))
                                val hasHey = selected?.orderedFiles()?.any {
                                    it.name.endsWith(".hey", true) ||
                                        (it.name.endsWith(".hex", true) &&
                                            (it.kind == FirmwareFileKind.MAIN || it.kind == FirmwareFileKind.BOOT))
                                } == true
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    M3Button(
                                        if (flashing) tr("fw.page.flashing") else tr("fw.page.start"),
                                        tone = BtnTone.Success,
                                        enabled = !busy && !flashing && blocking == 0 && selectedHost != null,
                                        onClick = { showConfirm = true },
                                    )
                                    Spacer(Modifier.width(12.dp))
                                    Text(
                                        if (hasHey) tr("fw.page.heyAuto") else tr("fw.page.engine"),
                                        fontSize = 10.5.sp,
                                        color = if (hasHey) UiColors.Warn
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (hasHey) {
                                    Spacer(Modifier.height(8.dp))
                                    M3Button(
                                        tr("fw.page.vendorFlash"),
                                        tone = BtnTone.Primary,
                                        enabled = !busy && selectedHost != null,
                                        onClick = {
                                            val host = selectedHost ?: return@M3Button
                                            val device = deviceFor(host) ?: ScaleDevice(
                                                id = 0, name = host.ip, brand = ScaleBrand.DIGI,
                                                model = targetModel, commType = CommType.UDP, ip = host.ip,
                                            )
                                            state.scaleService.launchDigiProgrammer(device, selected, rootPath)
                                                .fold(
                                                    onSuccess = { exe ->
                                                        message = tr("fw.page.started")
                                                            .replace("%s", exe.absolutePath)
                                                            .replace("%ip%", host.ip)
                                                    },
                                                    onFailure = { message = it.message ?: "launch failed" },
                                                )
                                        },
                                    )
                                }
                                if (flashing) {
                                    Spacer(Modifier.height(8.dp))
                                    androidx.compose.material3.LinearProgressIndicator(
                                        progress = { progress },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Text(
                                        progressText, fontSize = 10.5.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (message.isNotBlank()) {
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        message, fontSize = 11.sp,
                                        color = when {
                                            flashResult?.first == false -> MaterialTheme.colorScheme.error
                                            flashResult?.first == true -> UiColors.Success
                                            blocking > 0 -> MaterialTheme.colorScheme.error
                                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                }

                                if (flashDone) {
                                    Spacer(Modifier.height(10.dp))
                                    Text(
                                        tr("fw.page.after.title"), fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium, color = UiColors.Success,
                                    )
                                    listOf("fw.page.after.1", "fw.page.after.2", "fw.page.after.3")
                                        .forEachIndexed { i, key ->
                                            Text(
                                                "${i + 1}. ${tr(key)}", fontSize = 10.5.sp,
                                                lineHeight = 16.sp,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                }
                            }

                            Spacer(Modifier.height(10.dp))
                            // 操作步骤收进折叠，默认不占版面
                            var showSteps by remember { mutableStateOf(false) }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    tr("firmware.steps.title"), fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                                Spacer(Modifier.weight(1f))
                                M3Button(
                                    if (showSteps) tr("fw.wizard.collapse") else tr("fw.wizard.details"),
                                    tone = BtnTone.Ghost, small = true,
                                    onClick = { showSteps = !showSteps },
                                )
                            }
                            if (showSteps) {
                                listOf(
                                    "firmware.step.1", "firmware.step.2", "firmware.step.3",
                                    "firmware.step.4", "firmware.step.5", "firmware.step.6",
                                ).forEachIndexed { i, key ->
                                    Text(
                                        "${i + 1}. ${tr(key)}", fontSize = 10.5.sp, lineHeight = 16.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 底部导航
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when (step) {
                        1 -> selectedHost?.let { "${it.ip} · $targetModel" } ?: tr("fw.wizard.needHost")
                        2 -> if (brand == FlashBrand.METTLER) {
                            mettlerFile?.let { "${it.name} · ${formatSize(it.length())}" }
                                ?: tr("mt.noFile")
                        } else {
                            selected?.let {
                                "${it.model} v${it.version} · ${it.files.size}${tr("firmware.filesUnit")}"
                            } ?: tr("fw.wizard.needPackage")
                        }
                        else -> ""
                    },
                    fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.weight(1f))
                if (step > 1) {
                    M3Button(tr("fw.wizard.prev"), tone = BtnTone.Outlined, onClick = { step-- })
                    Spacer(Modifier.width(8.dp))
                }
                if (step < 3) {
                    M3Button(
                        tr("fw.wizard.next"),
                        tone = BtnTone.Primary,
                        enabled = when (step) {
                            1 -> selectedHost != null
                            2 -> if (brand == FlashBrand.METTLER) mettlerFile != null else selected != null
                            else -> true
                        },
                        onClick = { step++ },
                    )
                }
            }
        }
    }

    // ---------- 刷写确认（destructive，需二次确认） ----------
    val confirmHost = selectedHost
    val confirmPkg = selected
    if (showConfirm && confirmHost != null && confirmPkg != null) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { if (!flashing) showConfirm = false },
            title = { Text(tr("fw.page.confirmTitle")) },
            text = {
                Column(Modifier.width(460.dp)) {
                    Text(
                        tr("fw.page.confirmBody")
                            .replace("%ip%", confirmHost.ip)
                            .replace("%pkg%", "${confirmPkg.model} v${confirmPkg.version}"),
                        fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    confirmPkg.orderedFiles().forEach { f ->
                        Text(
                            "· ${tr("firmware.kind.${f.kind.key}")}  ${f.name}  ${formatSize(f.size)}",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (confirmPkg.orderedFiles().any {
                            it.name.endsWith(".hey", true) ||
                                (it.name.endsWith(".hex", true) &&
                                    (it.kind == FirmwareFileKind.MAIN || it.kind == FirmwareFileKind.BOOT))
                        }
                    ) {
                        Spacer(Modifier.height(6.dp))
                        Text(tr("fw.page.heyConfirmHint"), fontSize = 11.sp,
                            lineHeight = 16.sp, color = UiColors.Warn)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(tr("fw.page.confirmWarn"), fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.error, lineHeight = 16.sp)
                }
            },
            confirmButton = {
                M3Button(tr("fw.page.confirmYes"), tone = BtnTone.Danger, onClick = {
                    showConfirm = false
                    flashing = true
                    progress = 0f
                    progressText = ""
                    message = ""
                    flashResult = null
                    finalProgress = ""
                    scope.launch {
                        val r = state.scaleService.flashDigiFirmware(
                            ip = confirmHost.ip,
                            model = targetModel,
                            pkg = confirmPkg,
                            allowHey = true,
                            onProgress = { p ->
                                val now = System.currentTimeMillis()
                                // 节流，避免每 16KB 都触发重组
                                if (p.stage == "done" || now - lastSentAt > 120) {
                                    lastSentAt = now
                                    progress = (p.sent.toFloat() / p.total.coerceAtLeast(1)).coerceIn(0f, 1f)
                                    val stage = if (p.stage == "done") tr("fw.page.stageDone")
                                    else tr("fw.page.stageSending")
                                    progressText = "$stage  ${p.file} → ${p.target}  " +
                                        "${formatSize(p.sent)} / ${formatSize(p.total)}"
                                }
                            },
                        )
                        flashing = false
                        flashDone = r.ok
                        message = if (r.ok) {
                            tr("fw.page.done").replace("%s", r.written.toString())
                        } else {
                            val reason = r.error.ifBlank { "failed=${r.failed}" }
                            val hint = if (reason.contains("553") || reason.contains("550")) {
                                "\n" + tr("fw.page.hint553")
                            } else ""
                            tr("fw.page.failed").replace("%s", reason) + hint
                        }
                        finalProgress = progressText
                        flashResult = r.ok to message
                    }
                })
            },
            dismissButton = {
                M3Button(tr("common.no"), tone = BtnTone.Ghost, enabled = !flashing,
                    onClick = { showConfirm = false })
            },
        )
    }

    // ---------- 单文件刷写确认（逐文件刷；主程序须校验通过） ----------
    val one = singleFile
    if (showSingleConfirm && one != null) {
        val host = selectedHost
        // SM101 用混淆的 .hey，SM100 用明文 .hex；两者都要先转 1024K Fast Format 镜像。
        val isHey = one.name.endsWith(".hey", true) ||
            (one.name.endsWith(".hex", true) &&
                (one.kind == FirmwareFileKind.MAIN || one.kind == FirmwareFileKind.BOOT))
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { if (!flashing) showSingleConfirm = false },
            title = { Text(tr("fw.page.singleTitle")) },
            text = {
                Column(Modifier.width(430.dp)) {
                    Text(
                        "${tr("firmware.kind.${one.kind.key}")}  ${one.name}",
                        fontSize = 12.5.sp, fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "v${one.version.ifBlank { "-" }}  ·  ${formatSize(one.size)}  ·  ${one.addressRange}",
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (one.kind == FirmwareFileKind.MAIN) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            if (one.valid) tr("fw.page.mainChecked") else tr("fw.page.mainNotChecked"),
                            fontSize = 11.sp,
                            color = if (one.valid) UiColors.Success else UiColors.Error,
                        )
                    }
                    if (isHey) {
                        Spacer(Modifier.height(6.dp))
                        Text(tr("fw.page.heyNativeLong"), fontSize = 11.sp,
                            lineHeight = 16.sp, color = UiColors.Warn)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(tr("fw.page.confirmWarn"), fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.error, lineHeight = 16.sp)
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // `.hey` 额外保留原厂工具入口作为兜底；主按钮走软件内 1024K 转换刷写。
                    if (isHey) {
                        M3Button(tr("fw.page.vendorFlash"), tone = BtnTone.Outlined, small = true,
                            enabled = !busy && !flashing && host != null,
                            onClick = {
                                showSingleConfirm = false
                                if (host != null) {
                                    val device = deviceFor(host) ?: ScaleDevice(
                                        id = 0, name = host.ip, brand = ScaleBrand.DIGI,
                                        model = targetModel, commType = CommType.UDP, ip = host.ip,
                                    )
                                    val pkg = DigiFirmwarePackage(
                                        name = one.name, location = one.path, model = targetModel,
                                        version = one.version, files = listOf(one), complete = one.valid,
                                    )
                                    state.scaleService.launchDigiProgrammer(device, pkg, rootPath).fold(
                                        onSuccess = { exe ->
                                            message = tr("fw.page.started")
                                                .replace("%s", exe.absolutePath)
                                                .replace("%ip%", host.ip)
                                        },
                                        onFailure = { message = it.message ?: "launch failed" },
                                    )
                                }
                            })
                    }
                    M3Button(
                        if (isHey) tr("fw.page.heyNative") else tr("fw.page.confirmYes"),
                        tone = BtnTone.Danger,
                        small = isHey,
                        enabled = !flashing && host != null && (!isHey || one.valid),
                        onClick = {
                            showSingleConfirm = false
                            flashing = true
                            progress = 0f
                            progressText = ""
                            message = ""
                            flashResult = null
                            finalProgress = ""
                            val ip = host?.ip ?: return@M3Button
                            val pkg = DigiFirmwarePackage(
                                name = one.name, location = one.path, model = targetModel,
                                version = one.version, files = listOf(one), complete = one.valid,
                            )
                            scope.launch {
                                val r = state.scaleService.flashDigiFirmware(
                                    ip = ip,
                                    model = targetModel,
                                    pkg = pkg,
                                    // 单文件弹窗已是二次确认：.hey 与 SM100 的 .hex
                                    // 都需要先转 1024K Fast Format 镜像再发送。
                                    allowHey = true,
                                    onProgress = { pg ->
                                        val now = System.currentTimeMillis()
                                        if (pg.stage == "done" || now - lastSentAt > 120) {
                                            lastSentAt = now
                                            progress = (pg.sent.toFloat() / pg.total.coerceAtLeast(1)).coerceIn(0f, 1f)
                                            val stage = if (pg.stage == "done") tr("fw.page.stageDone")
                                            else tr("fw.page.stageSending")
                                            progressText = "$stage  ${pg.file} → ${pg.target}  " +
                                                "${formatSize(pg.sent)} / ${formatSize(pg.total)}"
                                        }
                                    },
                                )
                                flashing = false
                                flashDone = r.ok
                                message = if (r.ok) {
                                    tr("fw.page.singleDone").replace("%s", one.name)
                                } else {
                                    tr("fw.page.failed").replace("%s", r.error.ifBlank { "failed=${r.failed}" })
                                }
                                finalProgress = progressText
                                flashResult = r.ok to message
                            }
                        })
                }
            },
            dismissButton = {
                M3Button(tr("common.no"), tone = BtnTone.Ghost, enabled = !flashing,
                    onClick = { showSingleConfirm = false })
            },
        )
    }

    // ---------- 远程进入更新模式确认 ----------
    if (showEnterModeConfirm && selectedHost != null) {
        val emHost = selectedHost!!
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showEnterModeConfirm = false },
            title = { Text(tr("mt.enterTitle")) },
            text = {
                Column(Modifier.width(460.dp)) {
                    Text(tr("mt.enterBody"), fontSize = 13.sp, lineHeight = 19.sp)
                    Spacer(Modifier.height(8.dp))
                    Text(tr("mt.enterWarn"), fontSize = 11.sp, lineHeight = 16.sp, color = UiColors.Warn)
                }
            },
            confirmButton = {
                M3Button(
                    tr("mt.enterMode"), tone = BtnTone.Primary,
                    onClick = {
                        showEnterModeConfirm = false
                        mtEntering = true
                        scope.launch {
                            val r = state.scaleService.requestMettlerUpdateMode(emHost.ip)
                            mtEntering = false
                            message = r.fold(
                                { tr("mt.enterSent") },
                                { tr("mt.enterFail").replace("%s", it.message ?: "failed") },
                            )
                        }
                    },
                )
            },
            dismissButton = {
                M3Button(
                    tr("common.no"), tone = BtnTone.Ghost,
                    onClick = { showEnterModeConfirm = false },
                )
            },
        )
    }

    // ---------- 托利多刷写确认 ----------
    if (showMettlerConfirm && selectedHost != null && mettlerFile != null) {
        val mtHost = selectedHost!!
        val mtFile = mettlerFile!!
        val mtFrames = MettlerUdpFlasher.frameCount(mtFile.length())
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { if (!mettlerFlashing) showMettlerConfirm = false },
            title = { Text(tr("mt.confirmTitle")) },
            text = {
                Column(Modifier.width(440.dp)) {
                    Text(
                        tr("mt.confirmBody")
                            .replace("%file%", mtFile.name)
                            .replace("%ip%", mtHost.ip)
                            .replace("%frames%", mtFrames.toString()),
                        fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(tr("mt.needConfirm"), fontSize = 11.sp, color = UiColors.Warn)
                }
            },
            confirmButton = {
                M3Button(tr("mt.start"), tone = BtnTone.Success, onClick = { startMettlerFlash() })
            },
            dismissButton = {
                M3Button(tr("common.no"), tone = BtnTone.Ghost,
                    enabled = !mettlerFlashing, onClick = { showMettlerConfirm = false })
            },
        )
    }
}


/** 托利多第 2 步：选择固件文件（本地 .dat / 无扩展名都可）。 */
@Composable
private fun MettlerFirmwareStep(file: java.io.File?, onPick: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.width(720.dp)) {
            Text(
                tr("mt.hint"),
                fontSize = 11.sp, lineHeight = 16.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            M3Card(modifier = Modifier.fillMaxWidth(), padding = PaddingValues(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    M3Button(tr("mt.pickFile"), tone = BtnTone.Primary, onClick = onPick)
                    Spacer(Modifier.width(12.dp))
                    Text(
                        file?.let { "${it.name}  ·  ${formatSize(it.length())}" } ?: tr("mt.noFile"),
                        fontSize = 12.sp,
                        color = if (file == null) MaterialTheme.colorScheme.onSurfaceVariant
                        else MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (file != null) {
                    Spacer(Modifier.height(10.dp))
                    val frames = MettlerUdpFlasher.frameCount(file.length())
                    val secs = frames * 46 / 1000
                    Text(
                        tr("mt.frames")
                            .replace("%frames%", frames.toString())
                            .replace("%secs%", secs.toString()),
                        fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        file.absolutePath, fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** 托利多第 3 步：前置检查 + 开始刷写 + 进度 + 结果。 */
@Composable
private fun MettlerFlashStep(
    file: java.io.File?,
    host: DigiUpgradeDiscovery.UpgradeHost?,
    flashing: Boolean,
    progress: Float,
    progressText: String,
    result: Pair<Boolean, String>?,
    message: String,
    onStart: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.width(720.dp)) {
            result?.let { (ok, detail) ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (ok) UiColors.Success.copy(alpha = 0.14f)
                    else MaterialTheme.colorScheme.errorContainer,
                    border = androidx.compose.foundation.BorderStroke(
                        1.dp,
                        if (ok) UiColors.Success else MaterialTheme.colorScheme.error,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.Top) {
                        Text(
                            if (ok) "✓" else "✕", fontSize = 20.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (ok) UiColors.Success else MaterialTheme.colorScheme.error,
                        )
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(
                                if (ok) tr("fw.page.resultOk") else tr("fw.page.resultFail"),
                                fontSize = 14.sp, fontWeight = FontWeight.Bold,
                                color = if (ok) UiColors.Success else MaterialTheme.colorScheme.error,
                            )
                            Spacer(Modifier.height(3.dp))
                            Text(detail, fontSize = 11.5.sp, lineHeight = 16.sp)
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
            }

            Text(
                tr("mt.hint"),
                fontSize = 11.sp, lineHeight = 16.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "⚠ " + tr("mt.closeTools"),
                fontSize = 11.sp, lineHeight = 16.sp,
                color = UiColors.Warn,
            )
            Spacer(Modifier.height(10.dp))

            Surface(
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        host?.let { "${it.ip} : ${MettlerUdpFlasher.PORT} (UDP)" } ?: tr("fw.wizard.noHost"),
                        fontSize = 12.sp, fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        file?.name ?: tr("mt.noFile"),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))

            M3Card(modifier = Modifier.fillMaxWidth(), padding = PaddingValues(16.dp)) {
                Text(
                    tr("firmware.section.preflight"),
                    fontSize = 13.sp, fontWeight = FontWeight.Medium,
                )
                Spacer(Modifier.height(6.dp))
                listOf(
                    (file != null) to "${tr("mt.pickFile")}：${file?.let { formatSize(it.length()) } ?: tr("mt.noFile")}",
                    (host != null) to "${tr("fw.wizard.noHost")}：${host?.ip ?: "-"}",
                ).forEach { (ok, text) ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.Top) {
                        Text(
                            if (ok) "✓" else "✕", Modifier.width(18.dp), fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (ok) UiColors.Success else UiColors.Error,
                        )
                        Text(
                            text, fontSize = 11.5.sp,
                            color = if (ok) MaterialTheme.colorScheme.onSurfaceVariant
                            else MaterialTheme.colorScheme.error,
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    M3Button(
                        if (flashing) tr("fw.page.flashing") else tr("mt.start"),
                        tone = BtnTone.Success,
                        enabled = !flashing && file != null && host != null,
                        onClick = onStart,
                    )
                    Spacer(Modifier.width(12.dp))
                    Text(
                        tr("mt.hint"), fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (flashing) {
                    Spacer(Modifier.height(8.dp))
                    androidx.compose.material3.LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        progressText, fontSize = 10.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (message.isNotBlank() && result == null) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        message, fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
