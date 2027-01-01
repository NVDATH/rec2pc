package com.nvdath.rec2pc

import android.content.Context
import org.json.JSONObject
import java.io.File

data class AppConfig(
    val pcIp: String = "192.168.1.100",
    val pcPort: Int = 8765,
    val secretKey: String = "rec2pc_secret",
    val startHour: Int = 20,      // เริ่มเฝ้าฟัง 20:00 น.
    val endHour: Int = 6,         // หยุดเฝ้าฟัง 06:00 น.
    val recordSeconds: Int = 15,  // อัดครั้งละ 15 วินาที
    val intervalSeconds: Int = 60, // พัก 60 วินาทีต่อรอบ
    val loadError: Boolean = false // config.json อ่านไม่ได้
)

object ConfigLoader {
    fun load(context: Context): AppConfig {
        val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
        val file = File(baseDir, "config.json")
        if (!file.exists()) {
            val defaultConfig = AppConfig()
            save(file, defaultConfig)
            return defaultConfig
        }
        return try {
            val json = JSONObject(file.readText())
            AppConfig(
                pcIp = json.optString("pc_ip", "192.168.1.100"),
                pcPort = json.optInt("pc_port", 8765),
                secretKey = json.optString("secret_key", "rec2pc_secret"),
                startHour = json.optInt("start_hour", 20),
                endHour = json.optInt("end_hour", 6),
                recordSeconds = json.optInt("record_seconds", 15),
                intervalSeconds = json.optInt("interval_seconds", 60)
            )
        } catch (e: Exception) {
            AppConfig(loadError = true)
        }
    }

    fun update(context: Context, cfg: AppConfig) {
        val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
        save(File(baseDir, "config.json"), cfg)
    }

    private fun save(file: File, cfg: AppConfig) {
        try {
            val json = JSONObject().apply {
                put("pc_ip", cfg.pcIp)
                put("pc_port", cfg.pcPort)
                put("secret_key", cfg.secretKey)
                put("start_hour", cfg.startHour)
                put("end_hour", cfg.endHour)
                put("record_seconds", cfg.recordSeconds)
                put("interval_seconds", cfg.intervalSeconds)
            }
            file.writeText(json.toString(2))
        } catch (_: Exception) {}
    }
}
