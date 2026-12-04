package com.example.crimsonvoice.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class PitchCurveMode(val wireValue: String) {
    LINEAR("linear"),
    S_CURVE("s_curve"),
    STEP("step");

    companion object {
        fun fromWire(value: String?): PitchCurveMode =
            entries.firstOrNull { it.wireValue == value } ?: LINEAR
    }
}

data class TimeSignature(
    val numerator: Int = 4,
    val denominator: Int = 4,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("numerator", numerator.coerceIn(1, 32))
        put("denominator", denominator.coerceIn(1, 32))
    }

    companion object {
        fun fromJson(json: JSONObject?): TimeSignature {
            if (json == null) return TimeSignature()
            return TimeSignature(
                numerator = json.optInt("numerator", 4).coerceIn(1, 32),
                denominator = json.optInt("denominator", 4).coerceIn(1, 32),
            )
        }
    }
}

data class PitchPoint(
    val tick: Long,
    val offsetCents: Float,
    val mode: PitchCurveMode = PitchCurveMode.LINEAR,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("tick", tick)
        put("offset_cents", offsetCents.toDouble())
        put("mode", mode.wireValue)
    }

    companion object {
        fun fromJson(json: JSONObject): PitchPoint = PitchPoint(
            tick = json.optLong("tick", 0L).coerceAtLeast(0L),
            offsetCents = json.optDouble("offset_cents", 0.0).toFloat(),
            mode = PitchCurveMode.fromWire(json.optString("mode", "linear")),
        )
    }
}

data class VocalNote(
    val id: String = UUID.randomUUID().toString(),
    val startTick: Long,
    val durationTicks: Long,
    val midiNote: Int,
    val lyric: String = "a",
    val phonemes: List<String> = emptyList(),
    val pitchPoints: List<PitchPoint> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("start_tick", startTick)
        put("duration_ticks", durationTicks)
        put("midi_note", midiNote)
        put("lyric", lyric)
        put("phonemes", JSONArray(phonemes))
        put("pitch_points", JSONArray().apply {
            pitchPoints.forEach { put(it.toJson()) }
        })
    }

    companion object {
        fun fromJson(json: JSONObject): VocalNote {
            val phonemeArray = json.optJSONArray("phonemes")
            val resolvedPhonemes = buildList {
                if (phonemeArray != null) {
                    for (i in 0 until phonemeArray.length()) {
                        val token = phonemeArray.optString(i, "")
                        if (token.isNotEmpty()) add(token)
                    }
                }
            }
            val pitchArray = json.optJSONArray("pitch_points")
            val points = buildList {
                if (pitchArray != null) {
                    for (i in 0 until pitchArray.length()) {
                        pitchArray.optJSONObject(i)?.let { add(PitchPoint.fromJson(it)) }
                    }
                }
            }
            return VocalNote(
                id = json.optString("id", "").ifBlank { UUID.randomUUID().toString() },
                startTick = json.optLong("start_tick", 0L).coerceAtLeast(0L),
                durationTicks = json.optLong("duration_ticks", 480L).coerceAtLeast(1L),
                midiNote = json.optInt("midi_note", 60).coerceIn(0, 127),
                lyric = json.optString("lyric", "a"),
                phonemes = resolvedPhonemes,
                pitchPoints = points,
            )
        }
    }
}

data class VoicebankLink(
    val voicebankId: String,
    val displayName: String,
    val internalPath: String,
    val sourceUriHint: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("voicebank_id", voicebankId)
        put("display_name", displayName)
        put("internal_path", internalPath)
        put("source_uri_hint", sourceUriHint)
    }

    companion object {
        fun fromJson(json: JSONObject?): VoicebankLink? {
            if (json == null) return null
            val id = json.optString("voicebank_id", "")
            val internalPath = json.optString("internal_path", "")
            if (id.isBlank() && internalPath.isBlank()) return null
            return VoicebankLink(
                voicebankId = id,
                displayName = json.optString("display_name", id),
                internalPath = internalPath,
                sourceUriHint = json.optString("source_uri_hint", ""),
            )
        }
    }
}

data class VocalTrack(
    val trackId: String = UUID.randomUUID().toString(),
    val name: String,
    val volume: Float = 1.0f,
    val pan: Float = 0.0f,
    val mute: Boolean = false,
    val solo: Boolean = false,
    val voicebankLink: VoicebankLink? = null,
    val notes: List<VocalNote> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("track_id", trackId)
        put("name", name)
        put("volume", volume.toDouble())
        put("pan", pan.toDouble())
        put("mute", mute)
        put("solo", solo)
        put("voicebank_link", voicebankLink?.toJson() ?: JSONObject.NULL)
        put("notes", JSONArray().apply {
            notes.forEach { put(it.toJson()) }
        })
    }

    companion object {
        fun fromJson(json: JSONObject): VocalTrack {
            val notesArray = json.optJSONArray("notes")
            val parsedNotes = buildList {
                if (notesArray != null) {
                    for (i in 0 until notesArray.length()) {
                        notesArray.optJSONObject(i)?.let { add(VocalNote.fromJson(it)) }
                    }
                }
            }
            return VocalTrack(
                trackId = json.optString("track_id", "").ifBlank { UUID.randomUUID().toString() },
                name = json.optString("name", "Lead Vocal"),
                volume = json.optDouble("volume", 1.0).toFloat().coerceIn(0f, 1.5f),
                pan = json.optDouble("pan", 0.0).toFloat().coerceIn(-1f, 1f),
                mute = json.optBoolean("mute", false),
                solo = json.optBoolean("solo", false),
                voicebankLink = VoicebankLink.fromJson(json.optJSONObject("voicebank_link")),
                notes = parsedNotes,
            )
        }
    }
}

data class VocalProject(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val projectName: String,
    val ppq: Int = 480,
    val tempoBpm: Double = 120.0,
    val timeSignature: TimeSignature = TimeSignature(),
    val tracks: List<VocalTrack> = emptyList(),
) {
    fun toJsonString(): String = JSONObject().apply {
        put("schema_version", schemaVersion)
        put("project_name", projectName)
        put("ppq", ppq)
        put("tempo_bpm", tempoBpm)
        put("time_signature", timeSignature.toJson())
        put("tracks", JSONArray().apply {
            tracks.forEach { put(it.toJson()) }
        })
    }.toString(2)

    companion object {
        const val CURRENT_SCHEMA_VERSION = 1

        fun fromJsonString(raw: String): VocalProject {
            val json = JSONObject(raw)
            val tracksArray = json.optJSONArray("tracks")
            val parsedTracks = buildList {
                if (tracksArray != null) {
                    for (i in 0 until tracksArray.length()) {
                        tracksArray.optJSONObject(i)?.let { add(VocalTrack.fromJson(it)) }
                    }
                }
            }
            return VocalProject(
                schemaVersion = json.optInt("schema_version", CURRENT_SCHEMA_VERSION),
                projectName = json.optString("project_name", "Untitled Project"),
                ppq = json.optInt("ppq", 480).coerceIn(96, 1920),
                tempoBpm = json.optDouble("tempo_bpm", 120.0).coerceIn(30.0, 300.0),
                timeSignature = TimeSignature.fromJson(json.optJSONObject("time_signature")),
                tracks = parsedTracks,
            )
        }
    }
}

data class ProjectSummary(
    val projectId: String,
    val projectName: String,
    val ppq: Int,
    val tempoBpm: Double,
    val trackCount: Int,
    val lastModifiedMs: Long,
)
