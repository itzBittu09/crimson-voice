package com.example.crimsonvoice.data

import org.json.JSONObject

data class AppSettings(
    val enableUseMultichunkBuffer: Boolean = true,
    val enableLoadMultichunkBuffer: Boolean = true,
    val defaultPpq: Int = 480,
    val defaultBpm: Double = 120.0,
    val chunkSizeBytes: Int = PAGE_SIZE_BYTES,
) {
    fun toJsonString(): String = JSONObject().apply {
        put("enable_use_multichunk_buffer", enableUseMultichunkBuffer)
        put("enable_load_multichunk_buffer", enableLoadMultichunkBuffer)
        put("default_ppq", defaultPpq)
        put("default_bpm", defaultBpm)
        put("chunk_size_bytes", coerceAlignedChunkSize(chunkSizeBytes))
    }.toString(2)

    companion object {
        const val PAGE_SIZE_BYTES = 4096
        val SUPPORTED_CHUNK_SIZES = listOf(4096, 8192, 16384, 32768)
        val SUPPORTED_PPQS = listOf(240, 480, 960)

        fun coerceAlignedChunkSize(bytes: Int): Int {
            val clamped = bytes.coerceIn(PAGE_SIZE_BYTES, 65536)
            val pages = ((clamped + PAGE_SIZE_BYTES - 1) / PAGE_SIZE_BYTES).coerceAtLeast(1)
            return pages * PAGE_SIZE_BYTES
        }

        fun fromJsonString(raw: String): AppSettings {
            val json = JSONObject(raw)
            return AppSettings(
                enableUseMultichunkBuffer = json.optBoolean("enable_use_multichunk_buffer", true),
                enableLoadMultichunkBuffer = json.optBoolean("enable_load_multichunk_buffer", true),
                defaultPpq = json.optInt("default_ppq", 480).coerceIn(96, 1920),
                defaultBpm = json.optDouble("default_bpm", 120.0).coerceIn(30.0, 300.0),
                chunkSizeBytes = coerceAlignedChunkSize(
                    json.optInt("chunk_size_bytes", PAGE_SIZE_BYTES)
                ),
            )
        }
    }
}
