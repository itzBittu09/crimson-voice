package com.example.crimsonvoice.data

import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Atomic repository for application-wide synthesis and project defaults.
 */
class SettingsRepository(filesDir: File) {
    private val settingsFile = File(filesDir, "settings.json")

    fun load(): AppSettings {
        if (!settingsFile.isFile) return AppSettings()
        return runCatching {
            AppSettings.fromJsonString(settingsFile.readText(StandardCharsets.UTF_8))
        }.getOrDefault(AppSettings())
    }

    fun save(settings: AppSettings): AppSettings {
        val normalized = settings.copy(
            defaultPpq = settings.defaultPpq.coerceIn(96, 1920),
            defaultBpm = settings.defaultBpm.coerceIn(30.0, 300.0),
            chunkSizeBytes = AppSettings.coerceAlignedChunkSize(settings.chunkSizeBytes),
        )
        AtomicFileStorage.writeUtf8Atomic(settingsFile, normalized.toJsonString())
        return normalized
    }
}
