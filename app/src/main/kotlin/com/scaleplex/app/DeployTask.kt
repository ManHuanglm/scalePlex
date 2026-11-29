package com.scaleplex.app

import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** 下发任务状态（对应设计稿 进行中 / 完成 / 部分失败）。 */
enum class DeployTaskStatus { Running, Done, Partial }

/**
 * 一次下发任务的运行态记录：任务表、总览统计、报表同步历史共用。
 * [progress] 取 0f..1f；[deviceIds] 保留目标设备，便于失败重试。
 */
data class DeployTask(
    val id: Long,
    val name: String,
    val target: String,
    val count: Int,
    val progress: Float,
    val status: DeployTaskStatus,
    val success: Int,
    val fail: Int,
    val time: LocalDateTime = LocalDateTime.now(),
    val deviceIds: List<Long> = emptyList(),
)

/** 日志语义色：普通 / 发送 / 接收 / 警告 / 错误。 */
enum class DeployLogTone { Info, Send, Recv, Warn, Error }

data class DeployLogLine(
    val time: LocalTime,
    val text: String,
    val tone: DeployLogTone,
) {
    fun stamp(): String = time.format(DateTimeFormatter.ofPattern("HH:mm:ss"))
}
