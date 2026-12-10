package com.scaleplex.service

import com.scaleplex.core.i18n.I18n
import com.scaleplex.core.model.ScaleBrand
import com.scaleplex.core.model.ScaleConfig
import com.scaleplex.db.Database
import com.scaleplex.db.dao.ConfigDao
import java.util.Locale

/**
 * Global configuration service backed by `app_config`. Changes propagate to
 * [ScaleConfig] and apply language switching live via [I18n].
 */
class ConfigService(db: Database) {

    private val dao = ConfigDao(db)

    fun load(): ScaleConfig {
        val g = { k: String, d: String -> dao.get(k) ?: d }
        val config = ScaleConfig(
            language = g("language", "zh-CN"),
            darkMode = g("darkMode", "false").toBoolean(),
            navCollapsed = g("navCollapsed", "false").toBoolean(),
            priceDecimals = (g("priceDecimals", "2")).toIntOrNull() ?: 2,
            weightDecimals = (g("weightDecimals", "3")).toIntOrNull() ?: 3,
            connectTimeoutMs = (g("connectTimeoutMs", "3000")).toIntOrNull() ?: 3000,
            readTimeoutMs = (g("readTimeoutMs", "2000")).toIntOrNull() ?: 2000,
            retries = (g("retries", "3")).toIntOrNull() ?: 3,
            heartbeatIntervalMs = (g("heartbeatIntervalMs", "60000")).toIntOrNull()?.coerceIn(5000, 600000) ?: 60000,
            defaultBrand = ScaleBrand.fromId(g("defaultBrand", "digi")),
            rawPacketLog = g("rawPacketLog", "false").toBoolean(),
            logLevel = g("logLevel", "INFO"),
            autoBackup = g("autoBackup", "true").toBoolean(),
            backupPath = g("backupPath", ""),
            autoDownload = g("autoDownload", "false").toBoolean(),
            barcodeFormat = (g("barcodeFormat", "0")).toIntOrNull() ?: 0,
            mtApiDllPath = g("mtApiDllPath", ""),
            digiToolsPath = g("digiToolsPath", ""),
            aclasToolsPath = g("aclasToolsPath", ""),
            mtScaleManagerPath = g("mtScaleManagerPath", ""),
            digiFirmwarePath = g("digiFirmwarePath", ""),
            digiFirmwareFamily = g("digiFirmwareFamily", ""),
            mettlerPort = (g("mettlerPort", "5001")).toIntOrNull() ?: 5001,
            mettlerFirmwarePath = g("mettlerFirmwarePath", ""),
            mettlerFirmwareHistory = g("mettlerFirmwareHistory", ""),
            mettlerIpPrefix = g("mettlerIpPrefix", ""),
            mettlerIpStart = g("mettlerIpStart", "1"),
            mettlerIpEnd = g("mettlerIpEnd", "254"),
            mettlerTargets = g("mettlerTargets", ""),
            bplusFirmwarePath = g("bplusFirmwarePath", ""),
            bplusFirmwareHistory = g("bplusFirmwareHistory", ""),
            bplusIpPrefix = g("bplusIpPrefix", ""),
            bplusIpStart = g("bplusIpStart", "1"),
            bplusIpEnd = g("bplusIpEnd", "254"),
            bplusPort = (g("bplusPort", "3001")).toIntOrNull() ?: 3001,
            bplusTargets = g("bplusTargets", ""),
        )
        // 启动时同步官方工具链路径（托利多 MTScaleKey / 寺冈 TWS / 顶尖 AclasSDK）
        if (config.mtApiDllPath.isNotBlank()) {
            System.setProperty("scaleplex.mt.dll", config.mtApiDllPath)
        }
        if (config.digiToolsPath.isNotBlank()) {
            System.setProperty("scaleplex.digi.tools", config.digiToolsPath)
        }
        if (config.aclasToolsPath.isNotBlank()) {
            System.setProperty("scaleplex.aclas.tools", config.aclasToolsPath)
        }
        return config
    }

    fun save(cfg: ScaleConfig) {
        dao.put("language", cfg.language)
        dao.put("darkMode", cfg.darkMode.toString())
        dao.put("navCollapsed", cfg.navCollapsed.toString())
        dao.put("priceDecimals", cfg.priceDecimals.toString())
        dao.put("weightDecimals", cfg.weightDecimals.toString())
        dao.put("connectTimeoutMs", cfg.connectTimeoutMs.toString())
        dao.put("readTimeoutMs", cfg.readTimeoutMs.toString())
        dao.put("retries", cfg.retries.toString())
        dao.put("heartbeatIntervalMs", cfg.heartbeatIntervalMs.toString())
        dao.put("defaultBrand", cfg.defaultBrand.id)
        dao.put("rawPacketLog", cfg.rawPacketLog.toString())
        dao.put("logLevel", cfg.logLevel)
        dao.put("autoBackup", cfg.autoBackup.toString())
        dao.put("backupPath", cfg.backupPath)
        dao.put("autoDownload", cfg.autoDownload.toString())
        dao.put("barcodeFormat", cfg.barcodeFormat.toString())
        dao.put("mtApiDllPath", cfg.mtApiDllPath)
        dao.put("digiToolsPath", cfg.digiToolsPath)
        dao.put("aclasToolsPath", cfg.aclasToolsPath)
        dao.put("mtScaleManagerPath", cfg.mtScaleManagerPath)
        dao.put("digiFirmwarePath", cfg.digiFirmwarePath)
        dao.put("digiFirmwareFamily", cfg.digiFirmwareFamily)
        dao.put("mettlerPort", cfg.mettlerPort.toString())
        dao.put("mettlerFirmwarePath", cfg.mettlerFirmwarePath)
        dao.put("mettlerFirmwareHistory", cfg.mettlerFirmwareHistory)
        dao.put("mettlerIpPrefix", cfg.mettlerIpPrefix)
        dao.put("mettlerIpStart", cfg.mettlerIpStart)
        dao.put("mettlerIpEnd", cfg.mettlerIpEnd)
        dao.put("mettlerTargets", cfg.mettlerTargets)
        dao.put("bplusFirmwarePath", cfg.bplusFirmwarePath)
        dao.put("bplusFirmwareHistory", cfg.bplusFirmwareHistory)
        dao.put("bplusIpPrefix", cfg.bplusIpPrefix)
        dao.put("bplusIpStart", cfg.bplusIpStart)
        dao.put("bplusIpEnd", cfg.bplusIpEnd)
        dao.put("bplusPort", cfg.bplusPort.toString())
        dao.put("bplusTargets", cfg.bplusTargets)
        // 同步官方工具链路径（托利多 MTScaleKey / 寺冈 TWS / 顶尖 AclasSDK）
        if (cfg.mtApiDllPath.isNotBlank()) {
            System.setProperty("scaleplex.mt.dll", cfg.mtApiDllPath)
        }
        if (cfg.digiToolsPath.isNotBlank()) {
            System.setProperty("scaleplex.digi.tools", cfg.digiToolsPath)
        }
        if (cfg.aclasToolsPath.isNotBlank()) {
            System.setProperty("scaleplex.aclas.tools", cfg.aclasToolsPath)
        }
        applyLocale(cfg.language)
    }

    fun applyLocale(language: String) {
        val locale = when (language) {
            "en", "en-US", "en_US" -> Locale.US
            else -> Locale.SIMPLIFIED_CHINESE
        }
        I18n.setLocale(locale)
    }
}
