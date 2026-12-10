package com.scaleplex.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.scaleplex.app.AppState
import com.scaleplex.app.ui.table.ScrollableTable
import com.scaleplex.app.ui.table.TableHeader
import com.scaleplex.app.ui.table.TableRow
import com.scaleplex.app.ui.table.cellPadding
import com.scaleplex.app.ui.table.rememberRowHover
import com.scaleplex.app.ui.table.rememberTableState
import com.scaleplex.core.i18n.tr
import com.scaleplex.core.model.BatchResult
import com.scaleplex.core.model.DeviceStatus
import com.scaleplex.core.model.PluItem
import com.scaleplex.core.model.PluUnit
import com.scaleplex.core.model.ScaleBrand
import com.scaleplex.core.model.ScaleDevice
import com.scaleplex.core.model.ShelfLifeUnit
import com.scaleplex.core.util.Numbers
import com.scaleplex.db.dao.PluDao
import com.scaleplex.service.WritePlan
import com.scaleplex.service.io.ImportExportService
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.swing.JFileChooser
import kotlinx.coroutines.launch

/**
 * PLU 管理面板（界面功能对齐顶尖 LiNK64 商品资料）：
 * - 顶部标题栏放主操作（新增 / 下发），筛选与次要操作分区展示，窗口变窄自动换行；
 * - 列顺序对齐顶尖：类别/货号/条码起始号/名称1/单价/条码类型/主标签编号/生产日期/保质期/保质期单位/名称2/信息1/修改时间/热键/类别编号；
 * - 表格支持拖拽列宽、行悬停高亮、横纵滚动条（内容超出可滚动查看）；
 * - 勾选商品下发、从秤回收、自动生成热键、Excel 导入导出、类别资料管理。
 */
@Composable
fun PluPanel(state: AppState, refresh: MutableState<Int>) {
    var keyword by remember { mutableStateOf("") }
    var filterField by remember { mutableStateOf(PluDao.FIELD_ALL) }
    var categoryFilter by remember { mutableStateOf<Int?>(null) }
    val checked = remember { mutableStateListOf<Int>() }

    // 顶栏全局搜索：消费请求后置空，避免进入本页时反复覆盖用户手动输入的关键字
    LaunchedEffect(state.pluSearchRequest) {
        val request = state.pluSearchRequest ?: return@LaunchedEffect
        keyword = request
        filterField = PluDao.FIELD_ALL
        categoryFilter = null
        state.pluSearchRequest = null
    }

    val categoryNames = remember(refresh.value) { state.categoryService.nameMap() }
    val categories = remember(refresh.value) { state.categoryService.all() }

    var plus by remember(keyword, refresh.value, categoryFilter, filterField) {
        mutableStateOf(
            state.pluService.list(keyword, page = 0, pageSize = 500, field = filterField)
                .filter { categoryFilter == null || it.mainGroup == categoryFilter },
        )
    }
    var editing by remember { mutableStateOf<PluItem?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var showCategory by remember { mutableStateOf(false) }
    var showRecall by remember { mutableStateOf(false) }
    var showDownloadPick by remember { mutableStateOf(false) }
    var showBatch by remember { mutableStateOf(false) }
    var batchResults by remember { mutableStateOf<Map<Long, BatchResult>?>(null) }
    var recallMessage by remember { mutableStateOf("") }
    var selectedPluNo by remember { mutableStateOf<Int?>(null) }
    var inlineEdit by remember { mutableStateOf<InlineEdit?>(null) }
    var inlineMessage by remember { mutableStateOf("") }
    val density = LocalDensity.current

    /** 提交单格编辑：解析失败或保存失败时保留列表原值并提示原因。 */
    fun saveInline(updated: PluItem?) {
        if (updated == null) {
            inlineMessage = tr("plu.inlineInvalid")
        } else {
            state.pluService.save(updated).fold(
                onSuccess = { inlineMessage = ""; refresh.value++ },
                onFailure = { inlineMessage = tr("plu.inlineSaveFailed") + (it.message ?: "") },
            )
        }
        inlineEdit = null
    }

    fun commitInlineEdit(plu: PluItem, column: Int, input: String) {
        saveInline(applyCellEdit(plu, column, input, state.config.priceDecimals))
    }

    /** 是/否类单元格双击直接切换并保存。 */
    fun commitCellToggle(plu: PluItem, column: Int) {
        saveInline(toggleCell(plu, column))
    }

    val table = rememberTableState(
        listOf(
            36.dp, 60.dp, 60.dp, 160.dp, 70.dp, 70.dp, 80.dp, 70.dp, 65.dp, 65.dp,
            90.dp, 110.dp, 100.dp, 50.dp, 60.dp,
            // 托利多商品维护列（对齐 Scale Manager 商品维护）
            70.dp, 75.dp, 75.dp, 75.dp, 80.dp, 90.dp, 90.dp, 90.dp, 90.dp, 95.dp,
        ),
    )

    Column(modifier = Modifier.fillMaxSize()) {
        M3Toolbar {
            M3Button(tr("plu.importExcel"), tone = BtnTone.Success, onClick = {
                val chooser = JFileChooser()
                if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                    state.pluService.saveAll(
                        ImportExportService.importPluXlsx(chooser.selectedFile, state.config.priceDecimals),
                    )
                    refresh.value++
                }
            })
            M3Button(tr("plu.exportCsv"), onClick = {
                val chooser = JFileChooser()
                chooser.selectedFile = File("plu_export.xlsx")
                if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) {
                    ImportExportService.exportPluXlsx(
                        chooser.selectedFile,
                        state.pluService.all(),
                        state.config.priceDecimals,
                    )
                }
            })
            M3Button(tr("plu.batchEdit"), tone = BtnTone.Ghost, onClick = {
                if (checked.isEmpty()) inlineMessage = tr("plu.selectFirst") else showBatch = true
            })
            Text(
                tr("plu.selectedPrefix") + " ${checked.size} " + tr("common.count"),
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp),
            )
            ToolbarSpacer()
            M3Button(tr("plu.addGoods"), onClick = {
                editing = PluItem(pluNo = (state.pluService.count() + 1))
                showEditor = true
            })
            M3Button(tr("plu.download.selected"), tone = BtnTone.Primary, onClick = { showDownloadPick = true })
        }

        if (recallMessage.isNotBlank()) {
            Text(
                recallMessage,
                fontSize = 12.sp,
                color = UiColors.Success,
                modifier = Modifier.padding(bottom = 6.dp),
            )
        }
        if (inlineMessage.isNotBlank()) {
            Text(
                inlineMessage,
                fontSize = 12.sp,
                color = UiColors.Error,
                modifier = Modifier.padding(bottom = 6.dp),
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // ---- 左：商品分类 ----
            M3Card(
                modifier = Modifier.width(UiDimens.SideColumnWidth).fillMaxHeight(),
                padding = PaddingValues(16.dp),
            ) {
                SectionLabel(tr("goods.categories"))
                Spacer(Modifier.height(6.dp))
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    CategorySideItem(tr("category.all"), categoryFilter == null) { categoryFilter = null }
                    categories.forEach { cat ->
                        CategorySideItem(cat.name, categoryFilter == cat.no) { categoryFilter = cat.no }
                    }
                }
                Spacer(Modifier.height(6.dp))
                M3Button(
                    tr("goods.addCategory"),
                    tone = BtnTone.Ghost,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { showCategory = true },
                )
                M3Button(
                    tr("plu.upload"),
                    tone = BtnTone.Ghost,
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { showRecall = true },
                )
                Spacer(Modifier.weight(1f))
            }

            // ---- 中：商品表格 ----
            M3Card(
                modifier = Modifier.weight(1f).fillMaxHeight(),
                padding = PaddingValues(0.dp),
            ) {
                GoodsTableHeader(plus, checked)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (plus.isEmpty()) {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        EmptyHint(tr("plu.empty"))
                    }
                } else {
                    LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                        items(plus.size, key = { plus[it].pluNo }) { i ->
                            val p = plus[i]
                            GoodsTableRow(
                                plu = p,
                                categoryName = categoryNames[p.mainGroup] ?: p.mainGroup.toString(),
                                price = Numbers.minorToDisplay(p.unitPrice, state.config.priceDecimals),
                                checked = checked.contains(p.pluNo),
                                selected = selectedPluNo == p.pluNo,
                                onCheck = { c -> if (c) checked.add(p.pluNo) else checked.remove(p.pluNo) },
                                onSelect = { selectedPluNo = p.pluNo },
                                onEdit = { editing = p; showEditor = true },
                                onDelete = {
                                    state.pluService.delete(p.pluNo)
                                    checked.remove(p.pluNo)
                                    if (selectedPluNo == p.pluNo) selectedPluNo = null
                                    inlineMessage = tr("plu.deleted")
                                    refresh.value++
                                },
                            )
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        }
                    }
                }
            }

            // ---- 右：标签预览 + 商品详情 ----
            GoodsPreview(
                plu = plus.firstOrNull { it.pluNo == selectedPluNo } ?: plus.firstOrNull(),
                state = state,
                categoryName = (plus.firstOrNull { it.pluNo == selectedPluNo } ?: plus.firstOrNull())
                    ?.let { categoryNames[it.mainGroup] } ?: "",
            )
        }
    }

    if (showEditor && editing != null) {
        PluEditorDialog(state, editing!!, onDismiss = { showEditor = false }, onSave = { item ->
            val error = state.pluService.save(item).fold(
                onSuccess = { refresh.value++; showEditor = false; null },
                onFailure = { it.message ?: "save failed" },
            )
            error
        })
    }
    if (showCategory) {
        CategoryDialog(state, onDismiss = { showCategory = false; refresh.value++ })
    }
    if (showRecall) {
        RecallDevicesDialog(state, onDismiss = { showRecall = false }) { total ->
            recallMessage = tr("plu.recallDone") + total
            showRecall = false
            refresh.value++
        }
    }
    if (showDownloadPick) {
        // 勾选为空时下发当前筛选结果（参考银豹：勾选商品 → 下发传秤）
        val plusTargets = plus.filter { checked.contains(it.pluNo) }.ifEmpty { plus }
        DownloadDevicesDialog(state, plusTargets, onDismiss = { showDownloadPick = false }) { results ->
            batchResults = results
            showDownloadPick = false
        }
    }
    batchResults?.let {
        BatchResultDialog(state, it, onDismiss = { batchResults = null })
    }
    if (showBatch) {
        BatchEditDialog(
            categories = categories,
            count = checked.size,
            onDismiss = { showBatch = false },
            onApply = { group, labelFormat ->
                state.pluService.bulkEdit(checked.toList()) {
                    it.copy(
                        mainGroup = group ?: it.mainGroup,
                        label1Format = labelFormat ?: it.label1Format,
                    )
                }
                showBatch = false
                inlineMessage = tr("plu.batchDone")
                refresh.value++
            },
        )
    }
}

/** 表头单元格统一样式。 */
@Composable
private fun HeaderCell(text: String) {
    Text(
        text,
        Modifier.cellPadding(),
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** 筛选字段显示名。 */
private fun filterFieldLabel(field: String): String = when (field) {
    PluDao.FIELD_BARCODE -> tr("plu.filter.barcode")
    PluDao.FIELD_PLU -> tr("plu.filter.plu")
    PluDao.FIELD_NAME -> tr("plu.filter.name")
    PluDao.FIELD_CATEGORY -> tr("plu.filter.category")
    else -> tr("plu.filter.all")
}

/** 列标题（第一列为勾选框；列顺序对齐顶尖 LiNK64 商品资料）。 */
private fun pluHeaders(): List<String> = listOf(
    tr("plu.field.group"),       // 类别（名称）
    tr("plu.field.pluNo"),       // 货号
    tr("plu.field.code"),        // 条码起始号
    tr("plu.field.name"),        // 名称1
    tr("plu.field.price"),       // 单价
    tr("plu.field.barcodeType"), // 条码类型1
    tr("plu.field.label1"),      // 主标签编号
    tr("plu.field.packed"),      // 生产日期
    tr("plu.field.shelf"),       // 保质期
    tr("plu.field.shelfUnit"),   // 保质期单位
    tr("plu.field.nameEn"),      // 名称2
    tr("plu.field.specialMsg"),  // 信息1
    tr("plu.field.updated"),     // 修改时间
    tr("plu.hotkey"),            // 热键
    tr("plu.field.groupNo"),     // 类别编号
    // 托利多商品维护列（对齐 Scale Manager 商品维护）
    tr("plu.mt.weightMode"),
    tr("plu.mt.tarePrice"),
    tr("plu.mt.allowMarkdown"),
    tr("plu.mt.allowDiscount"),
    tr("plu.mt.extraText"),
    tr("plu.mt.packedPrint"),
    tr("plu.mt.packedUnit"),
    tr("plu.mt.printPacked"),
    tr("plu.mt.shelfPrint"),
    tr("plu.mt.printShelf"),
)

/** 可双击直接编辑的列（0 起，首列勾选框除外）。 */
private val EDITABLE_COLUMNS = setOf(2, 3, 4, 5, 6, 7, 8, 10, 13, 14, 19)

/** 是/否类列：双击直接切换并保存。 */
private val TOGGLE_COLUMNS = setOf(15, 16, 17, 18, 20, 21, 22, 23, 24)

/** 正在内联编辑的单格。 */
private data class InlineEdit(val pluNo: Int, val column: Int, val value: String)

@Composable
private fun PluCell(
    column: Int,
    p: PluItem,
    state: AppState,
    categoryNames: Map<Int, String>,
    editing: InlineEdit?,
    onCommit: (String) -> Unit,
    onCancel: () -> Unit,
) {
    if (editing != null) {
        InlineCellEditor(initial = editing.value, onCommit = onCommit, onCancel = onCancel)
        return
    }
    Text(
        cellText(column, p, state, categoryNames),
        Modifier.cellPadding().fillMaxWidth(),
        fontSize = 12.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** 单格显示值（列表与内联编辑共用）。 */
private fun cellText(
    column: Int,
    p: PluItem,
    state: AppState,
    categoryNames: Map<Int, String>,
): String = when (column) {
    0 -> categoryNames[p.mainGroup] ?: p.mainGroup.toString()
    1 -> p.pluNo.toString()
    2 -> p.eanCode
    3 -> p.displayName
    4 -> Numbers.minorToDisplay(p.unitPrice, state.config.priceDecimals)
    5 -> barcodeTypeLabel(p)
    6 -> p.label1Format.toString()
    7 -> p.packedDate.toString()
    8 -> p.usedByDate.toString()
    9 -> ShelfLifeUnit.fromId(p.shelfLifeUnit).label
    10 -> p.nameEn
    11 -> summarize(p.specialMsgLines)
    12 -> SimpleDateFormat("yy-MM-dd HH:mm", Locale.ROOT).format(Date(p.updatedAt))
    13 -> p.hotKey.takeIf { it > 0 }?.toString() ?: "-"
    15 -> if (p.weightFlag == 1) tr("plu.weight.count") else tr("plu.weight.weigh")
    16 -> yesNo(p.tarePriceFlag)
    17 -> yesNo(p.allowMarkdown)
    18 -> yesNo(p.allowDiscount)
    19 -> p.extraTextNo.toString()
    20 -> yesNo(p.packedDatePrintFlag)
    21 -> if (p.packedDateUnit == 1) tr("plu.mt.unit.month") else tr("plu.mt.unit.day")
    22 -> yesNo(p.printPackedDate)
    23 -> yesNo(p.shelfLifePrintFlag)
    24 -> yesNo(p.printShelfLifeDate)
    else -> p.mainGroup.toString()
}

/** 是/否显示。 */
private fun yesNo(value: Boolean): String = tr(if (value) "common.yes" else "common.no")

/** 将单格输入写回 PLU；返回 null 表示输入格式不合法。 */
private fun applyCellEdit(p: PluItem, column: Int, input: String, priceDecimals: Int): PluItem? {
    val text = input.trim()
    return when (column) {
        2 -> p.copy(eanCode = text)
        3 -> p.copy(name = text)
        4 -> if (Numbers.parseDouble(text) != null) {
            p.copy(unitPrice = Numbers.displayToMinor(text, priceDecimals))
        } else {
            null
        }
        5 -> text.toIntOrNull()?.let { p.copy(barcodeType = it) }
        6 -> text.toIntOrNull()?.let { p.copy(label1Format = it) }
        7 -> text.toIntOrNull()?.let { p.copy(packedDate = it) }
        8 -> text.toIntOrNull()?.let { p.copy(usedByDate = it.coerceAtLeast(0)) }
        10 -> p.copy(nameEn = text)
        13 -> text.toIntOrNull()?.let { p.copy(hotKey = it.coerceIn(0, 999)) }
        14 -> text.toIntOrNull()?.let { p.copy(mainGroup = it) }
        19 -> text.toIntOrNull()?.let { p.copy(extraTextNo = it.coerceAtLeast(0)) }
        else -> null
    }
}

/** 双击切换是/否类单元格；返回 null 表示该列不支持切换。 */
private fun toggleCell(p: PluItem, column: Int): PluItem? = when (column) {
    15 -> p.copy(
        weightFlag = if (p.weightFlag == 1) 0 else 1,
        unit = if (p.weightFlag == 1) PluUnit.KG.id else PluUnit.PCS.id,
    )
    16 -> p.copy(tarePriceFlag = !p.tarePriceFlag)
    17 -> p.copy(allowMarkdown = !p.allowMarkdown)
    18 -> p.copy(allowDiscount = !p.allowDiscount)
    20 -> p.copy(packedDatePrintFlag = !p.packedDatePrintFlag)
    21 -> p.copy(packedDateUnit = if (p.packedDateUnit == 1) 0 else 1)
    22 -> p.copy(printPackedDate = !p.printPackedDate)
    23 -> p.copy(shelfLifePrintFlag = !p.shelfLifePrintFlag)
    24 -> p.copy(printShelfLifeDate = !p.printShelfLifeDate)
    else -> null
}

/** 单元格内联编辑框：Enter 提交、Esc 取消、失焦提交。 */
@Composable
private fun InlineCellEditor(initial: String, onCommit: (String) -> Unit, onCancel: () -> Unit) {
    var text by remember(initial) { mutableStateOf(initial) }
    var finished by remember { mutableStateOf(false) }
    var hadFocus by remember { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }

    fun commit() {
        if (!finished) {
            finished = true
            onCommit(text)
        }
    }

    fun cancel() {
        if (!finished) {
            finished = true
            onCancel()
        }
    }

    BasicTextField(
        value = text,
        onValueChange = { text = it },
        singleLine = true,
        textStyle = TextStyle(fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 3.dp)
            .border(1.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(2.dp))
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 6.dp, vertical = 5.dp)
            .focusRequester(focusRequester)
            .onFocusChanged { state ->
                if (state.isFocused) {
                    hadFocus = true
                } else if (hadFocus && !finished) {
                    commit()
                }
            }
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.Enter, Key.NumPadEnter -> {
                        commit()
                        true
                    }
                    Key.Escape -> {
                        cancel()
                        true
                    }
                    else -> false
                }
            },
    )
    LaunchedEffect(Unit) { focusRequester.requestFocus() }
}

/** 条码类型显示（0=EAN，9=ITF，其余显示编号）。 */
private fun barcodeTypeLabel(p: PluItem): String = when (p.barcodeType) {
    0 -> "EAN"
    9 -> "ITF"
    else -> p.barcodeType.toString()
}

/** 多行文本取首行做列表摘要，无内容显示 "-"。 */
private fun summarize(lines: List<com.scaleplex.core.model.PluTextLine>): String {
    val first = lines.firstOrNull()?.text ?: return "-"
    return if (first.length > 10) first.take(10) + "…" else first
}

/**
 * 下发选秤弹窗：两阶段确认。先选目标秤，再展示「秤端现状 / 新增 / 覆盖 / 快照」预演，
 * 用户确认后才真正写入。预演与快照共用一次秤端回收，不会重复读秤。
 */
@Composable
private fun DownloadDevicesDialog(
    state: AppState,
    plusTargets: List<PluItem>,
    onDismiss: () -> Unit,
    onDone: (Map<Long, BatchResult>) -> Unit,
) {
    val devices = remember { state.scaleService.devices().filter { it.enabled } }
    // -1 = 全部设备；否则为选中的设备 id（默认第一台在线秤）
    var selected by remember {
        mutableStateOf(devices.firstOrNull { state.deviceRuntimes[it.id]?.status == DeviceStatus.ONLINE }?.id ?: devices.firstOrNull()?.id)
    }
    var busy by remember { mutableStateOf(false) }
    var plans by remember { mutableStateOf<Map<Long, WritePlan>?>(null) }
    val scope = rememberCoroutineScope()
    val preview = plans

    fun targets(): List<ScaleDevice> =
        if (selected == -1L) devices else devices.filter { it.id == selected }

    fun startPreview() {
        busy = true
        scope.launch {
            plans = state.scaleService.prepareWrite(targets(), plusTargets, "download")
            busy = false
        }
    }

    fun startDownload() {
        busy = true
        val job = scope.launch {
            val results = state.scaleService.downloadToDevices(targets(), plusTargets, plans = plans.orEmpty())
            busy = false
            onDone(results)
        }
        state.registerDeployJob(job)
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text(if (preview == null) tr("plu.download.title") else tr("diff.title")) },
        text = {
            Column(
                modifier = Modifier.width(460.dp).heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                if (preview == null) {
                    if (devices.isEmpty()) {
                        Text(
                            tr("plu.download.empty"),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                            modifier = Modifier.padding(vertical = 12.dp),
                        )
                    } else {
                        DevicePickRow(
                            label = tr("plu.download.all"),
                            detail = "${devices.size}${tr("common.count")}",
                            selected = selected == -1L,
                            enabled = !busy,
                            onSelect = { selected = -1L },
                        )
                        devices.forEach { dev ->
                            DevicePickRow(
                                label = dev.name.ifBlank { dev.model },
                                detail = "${dev.brand.displayName} · ${deviceAddress(dev)}",
                                selected = selected == dev.id,
                                enabled = !busy,
                                onSelect = { selected = dev.id },
                                status = state.deviceRuntimes[dev.id]?.status ?: DeviceStatus.UNKNOWN,
                            )
                        }
                    }
                } else {
                    preview.forEach { (id, plan) ->
                        val dev = devices.firstOrNull { it.id == id }
                        val label = dev?.let { d -> d.name.ifBlank { d.model } } ?: "#$id"
                        Text(label, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp))
                        Text(
                            "${tr("diff.scaleTotal").replace("%s", plan.diff.scaleTotal.toString())} · " +
                                "${tr("diff.added").replace("%s", plan.diff.added.size.toString())} · " +
                                "${tr("diff.changed").replace("%s", plan.diff.changed.size.toString())} · " +
                                tr("diff.unchanged").replace("%s", plan.diff.unchanged.toString()),
                            fontSize = 12.sp,
                        )
                        Text(
                            if (plan.protected) tr("diff.snapshot").replace("%s", plan.snapshotId.toString())
                            else plan.warning.ifBlank { tr("diff.noSnapshot") },
                            fontSize = 12.sp,
                            color = if (plan.protected) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.error,
                        )
                        if (plan.diff.changed.isNotEmpty()) {
                            Text(
                                plan.diff.changed.take(6).joinToString("\n") {
                                    "  #${it.pluNo} ${it.oldName} → ${it.newName}  " +
                                        "${it.oldPrice / 100.0} → ${it.newPrice / 100.0}"
                                },
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant,
                            modifier = Modifier.padding(vertical = 6.dp),
                        )
                    }
                }
                if (!busy) {
                    Text(
                        tr("plu.download.timeHint"),
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                }
                if (busy) {
                    Text(
                        if (preview == null) tr("diff.preparing") else tr("plu.download.downloading"),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                        modifier = Modifier.padding(top = 10.dp),
                    )
                }
            }
        },
        confirmButton = {
            if (preview == null) {
                Button(onClick = { startPreview() }, enabled = devices.isNotEmpty() && !busy) {
                    Text(tr("diff.next"))
                }
            } else {
                Button(onClick = { startDownload() }, enabled = !busy) { Text(tr("diff.confirm")) }
            }
        },
        dismissButton = {
            TextButton(onClick = {
                if (!busy) {
                    if (preview != null) plans = null else onDismiss()
                }
            }) { Text(if (preview != null) tr("diff.back") else tr("plu.back")) }
        },
    )
}

/**
 * 从秤回收：弹窗选择要回收的秤（单选，默认选中第一台在线秤；可选「全部设备」）。
 * 回收完成后切换为**结果视图**：按秤的品牌 + 名称 + IP 分组，点击秤行展开该秤回收到的
 * PLU 明细（货号/名称/单价/条码）；商品已即时回写本地库，点「关闭」返回并刷新列表。
 */
@Composable
private fun RecallDevicesDialog(state: AppState, onDismiss: () -> Unit, onDone: (Int) -> Unit) {
    val devices = remember { state.scaleService.devices().filter { it.enabled } }
    // -1 = 全部设备；否则为选中的设备 id（默认第一台在线秤）
    var selected by remember {
        mutableStateOf(devices.firstOrNull { state.deviceRuntimes[it.id]?.status == DeviceStatus.ONLINE }?.id ?: devices.firstOrNull()?.id)
    }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var outcome by remember { mutableStateOf<RecallOutcome?>(null) }
    val scope = rememberCoroutineScope()

    fun startRecall() {
        busy = true
        message = tr("plu.recall.recalling")
        scope.launch {
            val targets = if (selected == -1L) devices else devices.filter { it.id == selected }
            val byScale = mutableListOf<Pair<ScaleDevice, List<PluItem>>>()
            val failures = mutableListOf<String>()
            var total = 0
            for (dev in targets) {
                // 走服务层的会话锁：与心跳/下发串行，避免并发抢连接导致失败
                state.scaleService.uploadPlu(dev).fold(
                    onSuccess = { items ->
                        // 大华：不自动入库，进入导入选择视图由用户决定覆盖/增量导入
                        if (dev.brand != ScaleBrand.DAHUA) state.pluService.saveAll(items)
                        total += items.size
                        byScale.add(dev to items)
                    },
                    onFailure = { failures.add("${dev.name}（${deviceAddress(dev)}）：${it.message ?: "error"}") },
                )
            }
            busy = false
            outcome = RecallOutcome(total, byScale, failures)
        }
    }

    /** 大华回收导入：覆盖 = 清空本地商品库再写入；增量 = upsert 合并。 */
    fun importDahua(picked: List<PluItem>, overwrite: Boolean) {
        busy = true
        scope.launch {
            if (overwrite) state.pluService.deleteAll()
            state.pluService.saveAll(picked)
            busy = false
            onDone(picked.size)
        }
    }

    val done = outcome
    // 回收结果中含大华秤数据 → 进入导入选择视图（表格多选 + 覆盖/增量/重试/取消）
    val hasDahuaPick = done?.byScale?.any { it.first.brand == ScaleBrand.DAHUA } == true
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = {
            Text(
                when {
                    done == null -> tr("plu.recall.title")
                    hasDahuaPick -> tr("plu.recall.pick.title")
                    else -> tr("plu.recall.result")
                },
            )
        },
        text = {
            if (done == null) {
                Column(modifier = Modifier.width(420.dp)) {
                    if (devices.isEmpty()) {
                        Text(
                            tr("plu.recall.empty"),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                            modifier = Modifier.padding(vertical = 12.dp),
                        )
                    } else {
                        DevicePickRow(
                            label = tr("plu.recall.all"),
                            detail = "${devices.size}${tr("common.count")}",
                            selected = selected == -1L,
                            enabled = !busy,
                            onSelect = { selected = -1L },
                        )
                        devices.forEach { dev ->
                            DevicePickRow(
                                label = dev.name.ifBlank { dev.model },
                                detail = "${dev.brand.displayName} · ${deviceAddress(dev)}",
                                selected = selected == dev.id,
                                enabled = !busy,
                                onSelect = { selected = dev.id },
                                status = state.deviceRuntimes[dev.id]?.status ?: DeviceStatus.UNKNOWN,
                            )
                        }
                    }
                    if (message.isNotBlank()) {
                        Text(
                            message,
                            fontSize = 12.sp,
                            color = if (busy) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f) else UiColors.Success,
                            modifier = Modifier.padding(top = 10.dp),
                        )
                    }
                }
            } else if (hasDahuaPick) {
                DahuaImportView(
                    state = state,
                    outcome = done,
                    busy = busy,
                    onImport = { picked, overwrite -> importDahua(picked, overwrite) },
                    onRetry = { outcome = null },
                    onCancel = onDismiss,
                )
            } else {
                RecallResultView(state, done)
            }
        },
        confirmButton = {
            when {
                done == null -> Button(onClick = { startRecall() }, enabled = devices.isNotEmpty() && !busy) {
                    Text(tr("plu.recall.start"))
                }
                hasDahuaPick -> {} // 操作按钮在 DahuaImportView 内
                else -> Button(onClick = { onDone(done.total) }) { Text(tr("common.close")) }
            }
        },
        dismissButton = {
            if (done == null) {
                TextButton(onClick = { if (!busy) onDismiss() }) { Text(tr("plu.back")) }
            }
        },
    )
}

/** 一次回收的结果：按秤分组的商品列表 + 失败信息。 */
private data class RecallOutcome(
    val total: Int,
    val byScale: List<Pair<ScaleDevice, List<PluItem>>>,
    val failures: List<String>,
)

/** 回收结果视图：秤行（品牌·名称·IP）可点击展开该秤回收到的 PLU 明细列表。 */
@Composable
private fun RecallResultView(state: AppState, outcome: RecallOutcome) {
    val expanded = remember { mutableStateMapOf<Long, Boolean>() }
    Column(
        modifier = Modifier
            .width(540.dp)
            .heightIn(max = 420.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        if (outcome.byScale.isEmpty() && outcome.failures.isEmpty()) {
            Text(
                tr("plu.recall.noneScale"),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                modifier = Modifier.padding(vertical = 12.dp),
            )
        }
        outcome.byScale.forEach { (dev, items) ->
            val open = expanded[dev.id] ?: false
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(4.dp))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.08f))
                    .clickable { expanded[dev.id] = !open }
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(if (open) "▾" else "▸", fontSize = 12.sp)
                Spacer(Modifier.width(8.dp))
                Text(
                    "${dev.brand.displayName} · ${dev.name} · ${deviceAddress(dev)}",
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${items.size}${tr("common.count")}",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                )
            }
            if (open) {
                if (items.isEmpty()) {
                    Text(
                        // 0 条有两种含义：秤上真没有 vs 本机型不支持上传，必须区分
                        if (state.scaleService.supportsUpload(dev)) tr("plu.recall.noneScale") else tr("plu.recall.unsupported"),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
                        modifier = Modifier.padding(start = 24.dp, top = 4.dp, bottom = 4.dp),
                    )
                } else {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp)) {
                        Text(tr("plu.field.pluNo"), Modifier.width(60.dp), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        Text(tr("plu.field.name"), Modifier.weight(1f), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        Text(tr("plu.field.price"), Modifier.width(80.dp), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        Text(tr("plu.field.code"), Modifier.width(110.dp), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    }
                    items.forEach { p ->
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp)) {
                            Text(p.pluNo.toString(), Modifier.width(60.dp), fontSize = 12.sp)
                            Text(
                                p.displayName.ifBlank { "-" },
                                Modifier.weight(1f),
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                Numbers.minorToDisplay(p.unitPrice, state.config.priceDecimals),
                                Modifier.width(80.dp),
                                fontSize = 12.sp,
                            )
                            Text(
                                p.eanCode.ifBlank { "-" },
                                Modifier.width(110.dp),
                                fontSize = 12.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
        outcome.failures.forEach { f ->
            Text(f, fontSize = 12.sp, color = UiColors.Error, modifier = Modifier.padding(vertical = 2.dp))
        }
        Text(
            "${tr("plu.recallDone")}${outcome.total}",
            fontSize = 12.sp,
            color = UiColors.Success,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

/**
 * 大华回收导入视图：表格多选回收到的商品（默认全选，整行点击切换勾选），
 * 覆盖导入 = 清空本地商品库后写入选中项；增量导入 = upsert 合并；
 * 重试 = 丢弃本次结果重新回收；取消 = 退出不做任何导入。
 */
@Composable
private fun DahuaImportView(
    state: AppState,
    outcome: RecallOutcome,
    busy: Boolean,
    onImport: (List<PluItem>, Boolean) -> Unit,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
) {
    val flat = remember(outcome) { outcome.byScale.flatMap { (dev, items) -> items.map { dev to it } } }
    var picked by remember(outcome) { mutableStateOf(flat.indices.toSet()) }

    Column(modifier = Modifier.width(560.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 4.dp)) {
            TextButton(onClick = { picked = flat.indices.toSet() }, enabled = !busy) {
                Text(tr("plu.recall.selectAll"), fontSize = 12.sp)
            }
            TextButton(onClick = { picked = emptySet() }, enabled = !busy) {
                Text(tr("plu.recall.selectNone"), fontSize = 12.sp)
            }
            Spacer(Modifier.weight(1f))
            Text(
                "${tr("plu.recall.picked")} ${picked.size}/${flat.size}",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
            )
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
            Spacer(Modifier.width(36.dp))
            Text(tr("plu.recall.device"), Modifier.width(110.dp), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Text(tr("plu.field.pluNo"), Modifier.width(56.dp), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Text(tr("plu.field.name"), Modifier.weight(1f), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Text(tr("plu.field.price"), Modifier.width(72.dp), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            Text(tr("plu.field.code"), Modifier.width(96.dp), fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
        }
        LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp)) {
            items(flat.size) { i ->
                val (dev, p) = flat[i]
                val checked = i in picked
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !busy) { picked = if (checked) picked - i else picked + i }
                        .padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = checked,
                        onCheckedChange = { picked = if (it) picked + i else picked - i },
                        enabled = !busy,
                    )
                    Text(
                        dev.name.ifBlank { deviceAddress(dev) },
                        Modifier.width(110.dp),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(p.pluNo.toString(), Modifier.width(56.dp), fontSize = 12.sp)
                    Text(
                        p.displayName.ifBlank { "-" },
                        Modifier.weight(1f),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        Numbers.minorToDisplay(p.unitPrice, state.config.priceDecimals),
                        Modifier.width(72.dp),
                        fontSize = 12.sp,
                    )
                    Text(
                        p.eanCode.ifBlank { "-" },
                        Modifier.width(96.dp),
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        outcome.failures.forEach { f ->
            Text(f, fontSize = 12.sp, color = UiColors.Error, modifier = Modifier.padding(vertical = 2.dp))
        }
        if (busy) {
            Text(
                tr("plu.recall.importing"),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton(onClick = onCancel, enabled = !busy) { Text(tr("plu.recall.cancel")) }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onRetry, enabled = !busy) { Text(tr("plu.recall.retry")) }
            OutlinedButton(
                onClick = { onImport(picked.map { flat[it].second }, false) },
                enabled = !busy && picked.isNotEmpty(),
            ) { Text(tr("plu.recall.merge")) }
            Button(
                onClick = { onImport(picked.map { flat[it].second }, true) },
                enabled = !busy && picked.isNotEmpty(),
            ) { Text(tr("plu.recall.cover")) }
        }
    }
}
/** 侧栏分类项：20dp 圆角、选中 secondary-container（.side-list div.sel）。 */
@Composable
internal fun CategorySideItem(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                if (selected) colors.secondaryContainer else Color.Transparent,
                RoundedCornerShape(20.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
    ) {
        Text(
            label,
            fontSize = 13.5.sp,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            color = if (selected) colors.onSecondaryContainer else colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 右侧预览栏：标签实物预览 + 商品详情（设计稿 .preview-col）。 */
@Composable
private fun GoodsPreview(plu: PluItem?, state: AppState, categoryName: String) {
    val colors = MaterialTheme.colorScheme
    val decimals = state.config.priceDecimals
    val price = plu?.let { Numbers.minorToDisplay(it.unitPrice, decimals) } ?: "0.00"
    val unitText = if (plu?.weightFlag == 1) "/ 件" else "/ kg"
    M3Card(
        modifier = Modifier.width(previewColumnWidth()).fillMaxHeight(),
        padding = PaddingValues(16.dp),
    ) {
        SectionLabel(tr("goods.labelPreview"))
        Spacer(Modifier.height(6.dp))
        Surface(
            modifier = Modifier.width(180.dp),
            shape = RoundedCornerShape(6.dp),
            color = Color.White,
            border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFDDDDDD)),
            shadowElevation = 1.dp,
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    plu?.name?.ifBlank { tr("goods.unnamed") } ?: tr("goods.unnamed"),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF111111),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "¥ $price $unitText",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFC00000),
                )
                Text(
                    "PLU: ${plu?.pluNo ?: "----"}" + (plu?.eanCode?.takeIf { it.isNotBlank() }?.let { "  $it" } ?: ""),
                    fontSize = 11.sp,
                    color = Color(0xFF333333),
                    modifier = Modifier.padding(top = 6.dp),
                )
                BarcodeStripes(Modifier.fillMaxWidth().height(26.dp).padding(top = 6.dp))
                Text(
                    java.time.LocalDate.now().toString(),
                    fontSize = 11.sp,
                    color = Color(0xFF333333),
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        SectionLabel(tr("goods.detail"))
        Spacer(Modifier.height(4.dp))
        if (plu == null) {
            Text(tr("goods.clickRow"), fontSize = 13.sp, color = colors.onSurfaceVariant)
        } else {
            PreviewLine(tr("plu.field.name"), plu.name)
            PreviewLine("PLU", plu.pluNo.toString())
            PreviewLine(tr("plu.field.price"), "¥ $price $unitText")
            PreviewLine(tr("plu.field.group"), categoryName.ifBlank { plu.mainGroup.toString() })
            PreviewLine(tr("goods.labelFormat"), plu.label1Format.toString())
            PreviewLine(tr("plu.field.barcode"), plu.eanCode.ifBlank { "-" })
        }
    }
}

@Composable
private fun PreviewLine(label: String, value: String) {
    Text(
        "$label：$value",
        fontSize = 13.sp,
        lineHeight = 24.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** 条码示意：黑/白竖条按固定节奏平铺。 */
@Composable
private fun BarcodeStripes(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val widths = listOf(2f, 2f, 1f, 3f, 2f, 4f, 1f, 2f, 3f, 1f, 2f, 2f)
        var x = 0f
        var black = true
        var i = 0
        while (x < size.width) {
            val w = widths[i % widths.size] * density
            if (black) {
                drawRect(
                    color = Color.Black,
                    topLeft = Offset(x, 0f),
                    size = Size(w.coerceAtMost(size.width - x), size.height),
                )
            }
            x += w
            black = !black
            i++
        }
    }
}

/** 批量编辑弹窗：统一分类 / 统一标签格式（对齐设计稿 batchEditGoods）。 */
@Composable
private fun BatchEditDialog(
    categories: List<com.scaleplex.core.model.Category>,
    count: Int,
    onDismiss: () -> Unit,
    onApply: (Int?, Int?) -> Unit,
) {
    var group by remember { mutableStateOf<Int?>(null) }
    var labelFormat by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text(tr("plu.batchEdit"), fontSize = 22.sp) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    tr("plu.batchCount") + " " + count + " " + tr("common.count"),
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SectionLabel(tr("goods.batchCategory"))
                M3Select(
                    value = categories.firstOrNull { it.no == group }?.name ?: tr("goods.keepCategory"),
                    options = listOf("" to tr("goods.keepCategory")) + categories.map { it.no.toString() to it.name },
                    onSelect = { group = it.toIntOrNull() },
                    modifier = Modifier.fillMaxWidth(),
                )
                SectionLabel(tr("goods.labelFormat"))
                M3TextField(labelFormat, { labelFormat = it }, Modifier.fillMaxWidth(), tr("goods.keepFormat"))
            }
        },
        confirmButton = {
            M3Button(tr("common.ok"), tone = BtnTone.Primary, onClick = {
                onApply(group, labelFormat.toIntOrNull())
            })
        },
        dismissButton = { M3Button(tr("common.cancel"), tone = BtnTone.Ghost, onClick = onDismiss) },
    )
}

/** 商品表头：与设计稿 8 列一致（勾选 / PLU / 名称 / 单价 / 分类 / 标签格式 / 条码 / 操作）。 */
@Composable
private fun GoodsTableHeader(plus: List<PluItem>, checked: MutableList<Int>) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().height(UiDimens.TableHeaderHeight)
            .background(colors.surfaceContainerLow).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(32.dp)) {
            Checkbox(
                checked = plus.isNotEmpty() && checked.containsAll(plus.map { it.pluNo }),
                onCheckedChange = { all ->
                    if (all) checked.addAll(plus.map { it.pluNo }.filter { !checked.contains(it) })
                    else checked.removeAll(plus.map { it.pluNo }.toSet())
                },
            )
        }
        HeaderText(tr("plu.field.no"), 90.dp)
        HeaderText(tr("plu.field.name"), weight = 1.4f)
        HeaderText(tr("plu.field.price"), 90.dp)
        HeaderText(tr("goods.categories"), 110.dp)
        HeaderText(tr("goods.labelFormat"), 90.dp)
        HeaderText(tr("plu.field.barcode"), weight = 1.2f)
        HeaderText(tr("common.actions"), 96.dp)
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.HeaderText(
    text: String,
    width: androidx.compose.ui.unit.Dp? = null,
    weight: Float? = null,
) {
    val modifier = when {
        width != null -> Modifier.width(width)
        weight != null -> Modifier.weight(weight)
        else -> Modifier
    }
    Text(
        text,
        modifier,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.5.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** 商品行：52dp 行高、悬停/选中底色，勾选与操作列固定宽。 */
@Composable
private fun GoodsTableRow(
    plu: PluItem,
    categoryName: String,
    price: String,
    checked: Boolean,
    selected: Boolean,
    onCheck: (Boolean) -> Unit,
    onSelect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val (hoverSource, hovered) = rememberRowHover()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(UiDimens.TableRowHeight)
            .background(
                when {
                    selected -> colors.primary.copy(alpha = 0.10f)
                    hovered -> colors.primary.copy(alpha = 0.06f)
                    else -> Color.Transparent
                },
            )
            .hoverable(hoverSource)
            .clickable(onClick = onSelect)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(32.dp)) {
            Checkbox(checked = checked, onCheckedChange = onCheck)
        }
        Text(plu.pluNo.toString(), Modifier.width(90.dp), fontSize = 13.sp, maxLines = 1)
        Text(
            plu.name,
            Modifier.weight(1.4f).padding(end = 8.dp),
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(price, Modifier.width(90.dp), fontSize = 13.sp, maxLines = 1)
        Text(
            categoryName,
            Modifier.width(110.dp).padding(end = 8.dp),
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(plu.label1Format.toString(), Modifier.width(90.dp), fontSize = 13.sp, maxLines = 1)
        Text(
            plu.eanCode.ifBlank { "-" },
            Modifier.weight(1.2f).padding(end = 8.dp),
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(Modifier.width(96.dp), verticalAlignment = Alignment.CenterVertically) {
            M3Button(tr("device.edit"), tone = BtnTone.Ghost, small = true, onClick = onEdit)
            M3Button(tr("device.delete"), tone = BtnTone.Ghost, small = true, onClick = onDelete)
        }
    }
}
