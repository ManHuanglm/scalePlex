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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.scaleplex.app.AppState
import com.scaleplex.app.ui.label.LabelCanvas
import com.scaleplex.app.ui.label.LabelEditorDialog
import com.scaleplex.core.i18n.tr
import com.scaleplex.core.model.BatchResult
import com.scaleplex.core.model.LabelElement
import com.scaleplex.core.model.LabelFieldEntry
import com.scaleplex.core.model.LabelSystem
import com.scaleplex.core.model.LabelTemplate
import kotlinx.coroutines.launch

/**
 * 标签模板（设计稿 #view-label）：
 *   工具条（新建模板 / 保存模板 / 应用到分类）
 *   左：组件库 + 纸张规格　中：毫米画布（点阵底板）　右：选中元素属性 + 模板信息。
 * 组件库来自当前标签体系（通用 / 寺冈 / 托利多 …）的可用字段与形状。
 */
@Composable
fun LabelPanel(state: AppState, refresh: MutableState<Int>) {
    var templates by remember(refresh.value) { mutableStateOf(state.labelService.list()) }
    var templateId by remember { mutableStateOf(templates.firstOrNull()?.id ?: 0L) }
    var template by remember(templateId) {
        mutableStateOf(templates.firstOrNull { it.id == templateId } ?: LabelTemplate(name = tr("label.new")))
    }
    var selected by remember { mutableStateOf<Int?>(null) }
    var showAdvanced by remember { mutableStateOf(false) }
    var showPick by remember { mutableStateOf(false) }
    var batchResults by remember { mutableStateOf<Map<Long, BatchResult>?>(null) }
    var message by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    fun updateElements(transform: (List<LabelElement>) -> List<LabelElement>) {
        template = template.copy(elements = transform(template.elements))
    }

    /** 组件库点击：把元素放到纸上（按行自动换列，与编辑器默认落位一致）。 */
    fun addElement(entry: LabelFieldEntry) {
        val kind = entry.kind
        val isFrame = kind == com.scaleplex.core.model.LabelElementKind.FRAME
        val rowsPerColumn = ((template.heightMm - 8) / 5).coerceAtLeast(1)
        val index = template.elements.size
        val element = LabelElement(
            kind = kind,
            xMm = 4f + (index / rowsPerColumn) * 28f,
            yMm = 4f + (index % rowsPerColumn) * 5f,
            widthMm = (if (isFrame) 30f else 24f).coerceAtMost((template.widthMm - 8).coerceAtLeast(8).toFloat()),
            heightMm = (if (isFrame) 20f else 6f).coerceAtMost((template.heightMm - 8).coerceAtLeast(4).toFloat()),
            text = entry.defaultText,
        )
        updateElements { it + element }
        selected = template.elements.size
    }

    Column(modifier = Modifier.fillMaxSize()) {
        M3Toolbar {
            M3Button(tr("label.newTemplate"), onClick = {
                val seq = templates.size + 1
                val fresh = LabelTemplate(name = tr("label.new") + " $seq")
                val id = state.labelService.save(fresh)
                templates = state.labelService.list()
                templateId = id
                template = fresh.copy(id = id)
                selected = null
                message = tr("label.newDone")
            })
            M3Button(tr("label.saveTemplate"), tone = BtnTone.Success, onClick = {
                val id = state.labelService.save(template)
                template = template.copy(id = id)
                templates = state.labelService.list()
                templateId = id
                message = tr("label.saved")
                refresh.value++
            })
            Spacer(Modifier.width(4.dp))
            M3Button(tr("label.advanced"), tone = BtnTone.Ghost, onClick = { showAdvanced = true })
            ToolbarSpacer()
            M3Button(tr("label.download"), tone = BtnTone.Primary, onClick = { showPick = true })
        }

        if (message.isNotBlank()) {
            Text(
                message,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // ---- 左：组件库 ----
            M3Card(
                modifier = Modifier.width(UiDimens.SideColumnWidth).fillMaxHeight(),
                padding = PaddingValues(16.dp),
            ) {
                SectionLabel(tr("label.componentLib"))
                Spacer(Modifier.height(8.dp))
                Column(
                    modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (template.system.fieldEntries.isNotEmpty()) {
                        template.system.fieldEntries.forEach { entry ->
                            LibraryItem(tr(entry.labelKey)) { addElement(entry) }
                        }
                        HorizontalDivider(
                            Modifier.padding(vertical = 6.dp),
                            color = MaterialTheme.colorScheme.outlineVariant,
                        )
                    }
                    template.system.shapeKinds.forEach { kind ->
                        LibraryItem(tr("label.kind." + kind.name)) {
                            addElement(LabelFieldEntry.of(kind))
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
                Column(Modifier.fillMaxWidth()) {
                    SectionLabel(tr("label.paperSize"))
                    Spacer(Modifier.height(8.dp))
                    M3Select(
                        value = "${template.widthMm}mm × ${template.heightMm}mm",
                        options = listOf(
                            "40,30" to "40mm × 30mm",
                            "58,40" to "58mm × 40mm",
                            "60,40" to "60mm × 40mm",
                        ),
                        onSelect = { key ->
                            val (w, h) = key.split(",").map { it.toInt() }
                            template = template.copy(widthMm = w, heightMm = h)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(12.dp))
                    SectionLabel(tr("label.currentTemplate"))
                    Spacer(Modifier.height(8.dp))
                    M3Select(
                        value = template.name,
                        options = templates.map { it.id.toString() to it.name },
                        onSelect = { id -> id.toLongOrNull()?.let { templateId = it } },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // ---- 中：画布 ----
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(12.dp))
                    .drawBehind {
                        val step = 22.dp.toPx()
                        val color = Color(0x33BEC8CB)
                        var y = step
                        while (y < size.height) {
                            var x = step
                            while (x < size.width) {
                                drawCircle(color, radius = 1.4f, center = Offset(x, y))
                                x += step
                            }
                            y += step
                        }
                    }
                    .padding(24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier.size(
                        width = (template.widthMm * 5).dp,
                        height = (template.heightMm * 5).dp,
                    ),
                ) {
                        LabelCanvas(
                        template = template,
                        selectedIndex = selected,
                        onSelect = { selected = it },
                        onMove = { index, dx, dy ->
                            updateElements { list ->
                                list.mapIndexed { i, el ->
                                    if (i != index) el else el.copy(
                                        xMm = (el.xMm + dx).coerceIn(0f, (template.widthMm - el.widthMm).coerceAtLeast(0f)),
                                        yMm = (el.yMm + dy).coerceIn(0f, (template.heightMm - el.heightMm).coerceAtLeast(0f)),
                                    )
                                }
                            }
                        },
                        modifier = Modifier.fillMaxSize(),
                        rulers = false,
                    )
                }
            }

            // ---- 右：元素属性 ----
            M3Card(
                modifier = Modifier.width(previewColumnWidth()).fillMaxHeight(),
                padding = PaddingValues(16.dp),
            ) {
                SectionLabel(tr("label.elementProps"))
                Spacer(Modifier.height(10.dp))
                ElementProps(
                    element = selected?.let { template.elements.getOrNull(it) },
                    onApply = { updated ->
                        selected?.let { index ->
                            updateElements { list -> list.mapIndexed { i, el -> if (i == index) updated else el } }
                            message = tr("label.propApplied")
                        }
                    },
                )
                Spacer(Modifier.weight(1f))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Spacer(Modifier.height(14.dp))
                SectionLabel(tr("label.templateInfo"))
                Spacer(Modifier.height(6.dp))
                Text(
                    tr("label.system." + template.system.name) + " · ${template.widthMm}×${template.heightMm} mm",
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    tr("label.elements") + "：" + template.elements.size,
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (showAdvanced) {
        LabelEditorDialog(
            state = state,
            initial = template,
            onDismiss = { showAdvanced = false },
            onSaved = { saved ->
                template = saved
                templates = state.labelService.list()
                refresh.value++
            },
        )
    }
    if (showPick) {
        DevicePickDialog(
            state = state,
            title = tr("label.download"),
            startLabel = tr("pick.start"),
            onDismiss = { showPick = false },
            onConfirm = { targets ->
                showPick = false
                scope.launch {
                    batchResults = state.scaleService.downloadLabelToDevices(targets, template)
                }
            },
        )
    }
    batchResults?.let { BatchResultDialog(state, it, onDismiss = { batchResults = null }) }
}

@Composable
private fun LibraryItem(label: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
    ) {
        Text(label, fontSize = 13.5.sp, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** 选中元素属性：X / Y / 宽 / 高 / 文本，应用后写回模板（毫米单位）。 */
@Composable
private fun ElementProps(element: LabelElement?, onApply: (LabelElement) -> Unit) {
    if (element == null) {
        Text(
            tr("label.clickElement"),
            fontSize = 13.sp,
            lineHeight = 22.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    var x by remember(element) { mutableStateOf(element.xMm.toString()) }
    var y by remember(element) { mutableStateOf(element.yMm.toString()) }
    var w by remember(element) { mutableStateOf(element.widthMm.toString()) }
    var h by remember(element) { mutableStateOf(element.heightMm.toString()) }
    var text by remember(element) { mutableStateOf(element.text) }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        PropertyRow(tr("label.propX"), x) { x = it }
        PropertyRow(tr("label.propY"), y) { y = it }
        PropertyRow(tr("label.propW"), w) { w = it }
        PropertyRow(tr("label.propH"), h) { h = it }
        SectionLabel(tr("label.propText"))
        M3TextField(text, { text = it }, Modifier.fillMaxWidth())
        M3Button(tr("label.applyProps"), tone = BtnTone.Primary, small = true, onClick = {
            onApply(
                element.copy(
                    xMm = x.toFloatOrNull() ?: element.xMm,
                    yMm = y.toFloatOrNull() ?: element.yMm,
                    widthMm = w.toFloatOrNull() ?: element.widthMm,
                    heightMm = h.toFloatOrNull() ?: element.heightMm,
                    text = text,
                ),
            )
        })
    }
}

@Composable
private fun PropertyRow(label: String, value: String, onChange: (String) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            label,
            fontSize = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(36.dp),
        )
        M3TextField(value, onChange, Modifier.weight(1f))
    }
}
