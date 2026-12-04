package com.example.crimsonvoice.engine

import android.util.Log
import java.util.UUID

/**
 * Lightweight opaque handle representing an audio cache snapshot slot held on the native/session
 * side for top-3 undo/redo restoration. Never exposes raw audio PCM buffers to UI layers.
 */
data class AudioSnapshotHandle(
    val snapshotId: String,
    val trackId: String,
    val startTick: Long,
    val endTick: Long,
    val multichunkMode: Boolean,
)

/**
 * Safe JNI/stub bridge for the Rust synthesis engine (`libvocal_engine.so`).
 *
 * In Phase 2 this compiles and runs purely via safe Kotlin stubs when `libvocal_engine.so`
 * is not yet packaged, while enforcing the exact Phase 3 hook boundaries.
 */
class VocalEngineBridge {
    val isNativeLoaded: Boolean = tryLoadNativeLibrary()

    @Volatile
    private var multichunkUseEnabled: Boolean = true

    @Volatile
    private var multichunkLoadEnabled: Boolean = true

    @Volatile
    private var chunkSizeBytes: Int = 4096

    fun configureBuffering(
        enableUseMultichunkBuffer: Boolean,
        enableLoadMultichunkBuffer: Boolean,
        chunkSizeBytes: Int,
    ) {
        multichunkUseEnabled = enableUseMultichunkBuffer
        multichunkLoadEnabled = enableLoadMultichunkBuffer
        this.chunkSizeBytes = chunkSizeBytes
        if (isNativeLoaded) {
            runCatching {
                nativeConfigureBuffering(
                    enableUseMultichunkBuffer,
                    enableLoadMultichunkBuffer,
                    chunkSizeBytes,
                )
            }
        } else {
            Log.d(
                TAG,
                "configureBuffering(use=$enableUseMultichunkBuffer, load=$enableLoadMultichunkBuffer, chunkBytes=$chunkSizeBytes) [stub]",
            )
        }
    }

    fun notifyDirtySpan(
        projectId: String,
        trackId: String,
        startTick: Long,
        endTick: Long,
    ) {
        val safeStart = startTick.coerceAtLeast(0L)
        val safeEnd = endTick.coerceAtLeast(safeStart)
        if (isNativeLoaded) {
            runCatching {
                nativeNotifyDirtySpan(projectId, trackId, safeStart, safeEnd)
            }
        } else {
            Log.d(
                TAG,
                "notifyDirtySpan(project=$projectId, track=$trackId, ticks=$safeStart..$safeEnd) [stub]",
            )
        }
    }

    fun triggerLiveNotePreview(
        trackId: String,
        midiNote: Int,
        lyric: String,
        phonemes: List<String>,
        voicebankPath: String?,
    ) {
        val safeMidi = midiNote.coerceIn(0, 127)
        if (isNativeLoaded) {
            runCatching {
                nativePreviewNote(
                    trackId = trackId,
                    midiNote = safeMidi,
                    lyric = lyric,
                    phonemesCsv = phonemes.joinToString(","),
                    voicebankPath = voicebankPath.orEmpty(),
                )
            }
        } else {
            Log.d(
                TAG,
                "triggerLiveNotePreview(track=$trackId, midi=$safeMidi, lyric='$lyric', phonemes=$phonemes) [stub]",
            )
        }
    }

    fun setTransport(
        isPlaying: Boolean,
        playheadTick: Long,
        loopEnabled: Boolean,
        loopStartTick: Long,
        loopEndTick: Long,
        tempoBpm: Double,
        ppq: Int,
    ) {
        if (isNativeLoaded) {
            runCatching {
                nativeSetTransport(
                    isPlaying = isPlaying,
                    playheadTick = playheadTick.coerceAtLeast(0L),
                    loopEnabled = loopEnabled,
                    loopStartTick = loopStartTick.coerceAtLeast(0L),
                    loopEndTick = loopEndTick.coerceAtLeast(0L),
                    tempoBpm = tempoBpm,
                    ppq = ppq,
                )
            }
        }
    }

    fun syncMixerChannel(
        trackId: String,
        volume: Float,
        pan: Float,
        mute: Boolean,
        solo: Boolean,
    ) {
        if (isNativeLoaded) {
            runCatching {
                nativeSyncMixerChannel(trackId, volume, pan, mute, solo)
            }
        }
    }

    fun captureAudioSnapshot(
        trackId: String,
        startTick: Long,
        endTick: Long,
    ): AudioSnapshotHandle {
        val snapshotId = UUID.randomUUID().toString()
        val multichunk = multichunkUseEnabled || multichunkLoadEnabled
        val safeStart = startTick.coerceAtLeast(0L)
        val safeEnd = endTick.coerceAtLeast(safeStart)
        if (isNativeLoaded) {
            runCatching {
                nativeCaptureAudioSnapshot(snapshotId, trackId, safeStart, safeEnd, multichunk)
            }
        }
        return AudioSnapshotHandle(
            snapshotId = snapshotId,
            trackId = trackId,
            startTick = safeStart,
            endTick = safeEnd,
            multichunkMode = multichunk,
        )
    }

    fun restoreAudioSnapshot(handle: AudioSnapshotHandle): Boolean {
        return if (isNativeLoaded) {
            runCatching { nativeRestoreAudioSnapshot(handle.snapshotId) }.getOrDefault(false)
        } else {
            Log.d(TAG, "restoreAudioSnapshot(${handle.snapshotId}) [stub]")
            true
        }
    }

    fun releaseAudioSnapshot(handle: AudioSnapshotHandle) {
        if (isNativeLoaded) {
            runCatching { nativeReleaseAudioSnapshot(handle.snapshotId) }
        }
    }

    fun loadProjectJson(projectId: String, projectJson: String): Boolean {
        return if (isNativeLoaded) {
            runCatching { nativeLoadProjectJson(projectId, projectJson) }.getOrDefault(false)
        } else {
            Log.d(TAG, "loadProjectJson($projectId) [stub]")
            true
        }
    }

    fun updateProjectJson(projectId: String, projectJson: String): Boolean {
        return if (isNativeLoaded) {
            runCatching { nativeUpdateProjectJson(projectId, projectJson) }.getOrDefault(false)
        } else {
            true
        }
    }

    fun setAndroidPauseRequested(paused: Boolean) {
        if (isNativeLoaded) {
            runCatching { nativeSetAndroidPauseRequested(paused) }
        } else {
            Log.d(TAG, "setAndroidPauseRequested($paused) [stub]")
        }
    }

    fun getPlayheadTick(): Long {
        return if (isNativeLoaded) {
            runCatching { nativeGetPlayheadTick() }.getOrDefault(0L)
        } else {
            0L
        }
    }

    private external fun nativeConfigureBuffering(
        enableUseMultichunkBuffer: Boolean,
        enableLoadMultichunkBuffer: Boolean,
        chunkSizeBytes: Int,
    )

    private external fun nativeNotifyDirtySpan(
        projectId: String,
        trackId: String,
        startTick: Long,
        endTick: Long,
    )

    private external fun nativePreviewNote(
        trackId: String,
        midiNote: Int,
        lyric: String,
        phonemesCsv: String,
        voicebankPath: String,
    )

    private external fun nativeSetTransport(
        isPlaying: Boolean,
        playheadTick: Long,
        loopEnabled: Boolean,
        loopStartTick: Long,
        loopEndTick: Long,
        tempoBpm: Double,
        ppq: Int,
    )

    private external fun nativeSyncMixerChannel(
        trackId: String,
        volume: Float,
        pan: Float,
        mute: Boolean,
        solo: Boolean,
    )

    private external fun nativeCaptureAudioSnapshot(
        snapshotId: String,
        trackId: String,
        startTick: Long,
        endTick: Long,
        multichunkMode: Boolean,
    )

    private external fun nativeRestoreAudioSnapshot(snapshotId: String): Boolean

    private external fun nativeReleaseAudioSnapshot(snapshotId: String)

    private external fun nativeLoadProjectJson(projectId: String, projectJson: String): Boolean

    private external fun nativeUpdateProjectJson(projectId: String, projectJson: String): Boolean

    private external fun nativeSetAndroidPauseRequested(paused: Boolean)

    private external fun nativeGetPlayheadTick(): Long

    companion object {
        private const val TAG = "VocalEngineBridge"

        private fun tryLoadNativeLibrary(): Boolean = try {
            System.loadLibrary("vocal_engine")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (_: SecurityException) {
            false
        }
    }
}
