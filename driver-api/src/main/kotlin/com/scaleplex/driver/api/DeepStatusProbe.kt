package com.scaleplex.driver.api

/**
 * 慢速「深度」在线探测通道。
 *
 * 心跳必须使用 [IScaleDriver.getStatus] 的**快路径**（纯 Kotlin Socket，毫秒级），
 * 绝不调用依赖进程外桥接/32 位 DLL 的慢探测——后者单次可能 20s，必然撞上心跳
 * 8s 超时，导致「结果算出来了但协程已被取消」的假离线（2026-12-01 真机复核）。
 *
 * 只有用户**手动扫描**（`probeStatus(force = true)`）才走这里，用于确认主通道
 * （如托利多 `MTScaleAPI.dll CheckOnline`）是否已恢复。未实现本接口的驱动，
 * 手动扫描回落到普通 [IScaleDriver.getStatus]。
 */
interface DeepStatusProbe {
    suspend fun probeDeep(): Result<ScaleStatus>
}
