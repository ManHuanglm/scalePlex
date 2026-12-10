package com.scaleplex.service

import com.scaleplex.core.model.PluItem

/** 一条将被覆盖的 PLU 的新旧值。 */
data class PluChange(
    val pluNo: Int,
    val oldName: String,
    val newName: String,
    val oldPrice: Long,
    val newPrice: Long,
)

/**
 * 下发前的差异预览：让用户在点「确认」之前看到这次写入会动哪些货号。
 * 特别是托利多每批都是 Delete + Update，货号算错就是无声删除，必须显式呈现。
 */
data class PluDiff(
    val added: List<Int>,
    val changed: List<PluChange>,
    val unchanged: Int,
    val scaleTotal: Int,
) {
    val hasChanges: Boolean get() = added.isNotEmpty() || changed.isNotEmpty()
}

/** 一台秤的一次写前准备结果：快照 id + 差异预览。 */
data class WritePlan(
    val deviceId: Long,
    val snapshotId: Long?,
    val diff: PluDiff,
    val snapshotCount: Int,
    /** 未能创建快照时的原因，UI 需要显式告知"本次操作无回滚保护"。 */
    val warning: String = "",
) {
    val protected: Boolean get() = snapshotId != null
}

/** 回滚后的逐条校验结果。 */
data class RestoreReport(
    val expect: Int,
    val actual: Int,
    val missing: List<Int>,
    val mismatch: List<Int>,
) {
    val ok: Boolean get() = missing.isEmpty() && mismatch.isEmpty() && actual == expect
}

/** 纯函数：按货号比对秤端现状与待下发清单。 */
fun diffPlu(existing: List<PluItem>, incoming: List<PluItem>): PluDiff {
    val onScale = existing.associateBy { it.pluNo }
    val added = mutableListOf<Int>()
    val changed = mutableListOf<PluChange>()
    var unchanged = 0
    incoming.forEach { p ->
        val old = onScale[p.pluNo]
        when {
            old == null -> added += p.pluNo
            old.displayName.trim() != p.displayName.trim() || old.unitPrice != p.unitPrice ->
                changed += PluChange(
                    pluNo = p.pluNo,
                    oldName = old.displayName,
                    newName = p.displayName,
                    oldPrice = old.unitPrice,
                    newPrice = p.unitPrice,
                )
            else -> unchanged++
        }
    }
    return PluDiff(added, changed, unchanged, existing.size)
}
