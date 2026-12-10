package com.scaleplex.service

import com.scaleplex.driver.api.ScaleDetection

/** 网段扫描命中的一台秤（尚未入库）。 */
data class DiscoveredScale(
    val ip: String,
    val detection: ScaleDetection,
)
