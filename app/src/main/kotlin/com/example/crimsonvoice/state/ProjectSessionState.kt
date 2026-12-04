package com.example.crimsonvoice.state

import com.example.crimsonvoice.data.AppSettings
import com.example.crimsonvoice.data.PitchPoint
import com.example.crimsonvoice.data.ProjectRepository
import com.example.crimsonvoice.data.VocalNote
import com.example.crimsonvoice.data.VocalProject
import com.example.crimsonvoice.data.VocalTrack
import com.example.crimsonvoice.data.VoicebankLink
import com.example.crimsonvoice.engine.AudioSnapshotHandle
import com.example.crimsonvoice.engine.VocalEngineBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

data class TransportState(
    val isPlaying: Boolean = false,
    val playheadTick: Long = 0L,
    val loopEnabled: Boolean = false,
    val loopStartTick: Long = 0L,
    val loopEndTick: Long = 1920L * 4L,
)

private data class ScoreHistoryEntry(
    val project: VocalProject,
    val selectedTrackId: String?,
    val affectedTrackId: String?,
    val dirtyStartTick: Long,
    val dirtyEndTick: Long,
)

private data class PendingDirtySpan(
    val projectId: String,
    val trackId: String,
    val startTick: Long,
    val endTick: Long,
)

/**
 * Process-level shared session state holding the active score project, selected track,
 * transport state, buffering flags, RAM Undo/Redo stacks (50 score steps, 3 undo + 3 redo
 * audio snapshot slots), 500 ms debounced dirty-span notifications, and Rust engine bridge hooks.
 *
 * UI components (especially the Piano Roll) only observe score/transport StateFlows and never
 * hold or read raw audio RAM buffers.
 */
class ProjectSessionState(
    private val projectRepository: ProjectRepository,
    val engineBridge: VocalEngineBridge,
    initialSettings: AppSettings = AppSettings(),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stateLock = Any()

    private val _activeProjectId = MutableStateFlow<String?>(null)
    val activeProjectId: StateFlow<String?> = _activeProjectId.asStateFlow()

    private val _activeProject = MutableStateFlow<VocalProject?>(null)
    val activeProject: StateFlow<VocalProject?> = _activeProject.asStateFlow()

    private val _selectedTrackId = MutableStateFlow<String?>(null)
    val selectedTrackId: StateFlow<String?> = _selectedTrackId.asStateFlow()

    private val _transport = MutableStateFlow(TransportState())
    val transport: StateFlow<TransportState> = _transport.asStateFlow()

    private val _enableUseMultichunkBuffer = MutableStateFlow(initialSettings.enableUseMultichunkBuffer)
    val enableUseMultichunkBuffer: StateFlow<Boolean> = _enableUseMultichunkBuffer.asStateFlow()

    private val _enableLoadMultichunkBuffer = MutableStateFlow(initialSettings.enableLoadMultichunkBuffer)
    val enableLoadMultichunkBuffer: StateFlow<Boolean> = _enableLoadMultichunkBuffer.asStateFlow()

    private val _canUndo = MutableStateFlow(false)
    val canUndo: StateFlow<Boolean> = _canUndo.asStateFlow()

    private val _canRedo = MutableStateFlow(false)
    val canRedo: StateFlow<Boolean> = _canRedo.asStateFlow()

    private val _undoCount = MutableStateFlow(0)
    val undoCount: StateFlow<Int> = _undoCount.asStateFlow()

    private val _redoCount = MutableStateFlow(0)
    val redoCount: StateFlow<Int> = _redoCount.asStateFlow()

    private val _undoAudioSlotCount = MutableStateFlow(0)
    val undoAudioSlotCount: StateFlow<Int> = _undoAudioSlotCount.asStateFlow()

    private val _redoAudioSlotCount = MutableStateFlow(0)
    val redoAudioSlotCount: StateFlow<Int> = _redoAudioSlotCount.asStateFlow()

    private val _hasUnsavedChanges = MutableStateFlow(false)
    val hasUnsavedChanges: StateFlow<Boolean> = _hasUnsavedChanges.asStateFlow()

    private val _lastSavedEpochMs = MutableStateFlow<Long?>(null)
    val lastSavedEpochMs: StateFlow<Long?> = _lastSavedEpochMs.asStateFlow()

    private val _lastDirtyNotificationSummary = MutableStateFlow<String?>(null)
    val lastDirtyNotificationSummary: StateFlow<String?> = _lastDirtyNotificationSummary.asStateFlow()

    private val undoScoreStack = ArrayDeque<ScoreHistoryEntry>()
    private val redoScoreStack = ArrayDeque<ScoreHistoryEntry>()
    private val undoAudioSlots = ArrayDeque<AudioSnapshotHandle>()
    private val redoAudioSlots = ArrayDeque<AudioSnapshotHandle>()

    private var dirtyDebounceJob: Job? = null
    private var pendingDirtySpan: PendingDirtySpan? = null
    private var playbackJob: Job? = null

    var onBeforeStartPlayback: (() -> Boolean)? = null
    var onPlaybackStopped: (() -> Unit)? = null

    init {
        applySettings(initialSettings)
    }

    fun applySettings(settings: AppSettings) {
        _enableUseMultichunkBuffer.value = settings.enableUseMultichunkBuffer
        _enableLoadMultichunkBuffer.value = settings.enableLoadMultichunkBuffer
        engineBridge.configureBuffering(
            enableUseMultichunkBuffer = settings.enableUseMultichunkBuffer,
            enableLoadMultichunkBuffer = settings.enableLoadMultichunkBuffer,
            chunkSizeBytes = settings.chunkSizeBytes,
        )
    }

    fun openProject(projectId: String, forceReloadFromDisk: Boolean = false): VocalProject? {
        if (!forceReloadFromDisk && _activeProjectId.value == projectId && _activeProject.value != null) {
            return _activeProject.value
        }
        val loaded = projectRepository.loadProject(projectId) ?: return null
        setLoadedProject(projectId, loaded)
        return loaded
    }

    fun setLoadedProject(projectId: String, project: VocalProject) {
        stopPlaybackInternal(resetPlayhead = true)
        cancelPendingDirtyDebounce()
        synchronized(stateLock) {
            clearHistoryLocked()
            _activeProjectId.value = projectId
            _activeProject.value = project
            _selectedTrackId.value = project.tracks.firstOrNull()?.trackId
            val barTicks = project.ppq.toLong() * project.timeSignature.numerator.toLong()
            _transport.value = TransportState(
                isPlaying = false,
                playheadTick = 0L,
                loopEnabled = false,
                loopStartTick = 0L,
                loopEndTick = (barTicks * 4L).coerceAtLeast(project.ppq.toLong() * 4L),
            )
            _hasUnsavedChanges.value = false
            _lastDirtyNotificationSummary.value = null
            publishHistoryCountsLocked()
        }
        engineBridge.loadProjectJson(projectId, project.toJsonString())
        syncTransportToBridge()
        project.tracks.forEach { track ->
            engineBridge.syncMixerChannel(track.trackId, track.volume, track.pan, track.mute, track.solo)
        }
    }

    fun updateActiveProjectMetadata(projectId: String, updated: VocalProject) {
        if (_activeProjectId.value == projectId) {
            _activeProject.value = updated
            engineBridge.updateProjectJson(projectId, updated.toJsonString())
        }
        projectRepository.saveProject(projectId, updated)
        if (_activeProjectId.value == projectId) {
            _hasUnsavedChanges.value = false
            _lastSavedEpochMs.value = System.currentTimeMillis()
        }
    }

    fun clearActiveProjectIfMatches(projectId: String) {
        if (_activeProjectId.value == projectId) {
            stopPlaybackInternal(resetPlayhead = true)
            cancelPendingDirtyDebounce()
            synchronized(stateLock) {
                clearHistoryLocked()
                _activeProjectId.value = null
                _activeProject.value = null
                _selectedTrackId.value = null
                _hasUnsavedChanges.value = false
                publishHistoryCountsLocked()
            }
        }
    }

    fun selectTrack(trackId: String) {
        val project = _activeProject.value ?: return
        if (project.tracks.any { it.trackId == trackId }) {
            _selectedTrackId.value = trackId
        }
    }

    fun addTrack(name: String? = null, voicebankLink: VoicebankLink? = null): VocalTrack? {
        val current = _activeProject.value ?: return null
        val trackNumber = current.tracks.size + 1
        val newTrack = VocalTrack(
            trackId = UUID.randomUUID().toString(),
            name = name?.trim()?.ifBlank { null } ?: "Vocal $trackNumber",
            voicebankLink = voicebankLink,
        )
        commitScoreMutation(
            trackId = newTrack.trackId,
            dirtyStartTick = 0L,
            dirtyEndTick = 0L,
            newSelectedTrackId = newTrack.trackId,
            captureAudioSlot = false,
        ) { project ->
            project.copy(tracks = project.tracks + newTrack)
        }
        engineBridge.syncMixerChannel(newTrack.trackId, newTrack.volume, newTrack.pan, newTrack.mute, newTrack.solo)
        return newTrack
    }

    fun removeTrack(trackId: String): Boolean {
        val current = _activeProject.value ?: return false
        if (current.tracks.size <= 1) return false
        val remaining = current.tracks.filterNot { it.trackId == trackId }
        if (remaining.size == current.tracks.size) return false
        val nextSelected = if (_selectedTrackId.value == trackId) {
            remaining.firstOrNull()?.trackId
        } else {
            _selectedTrackId.value
        }
        val maxTick = current.tracks.firstOrNull { it.trackId == trackId }
            ?.notes?.maxOfOrNull { it.startTick + it.durationTicks } ?: 0L
        commitScoreMutation(
            trackId = trackId,
            dirtyStartTick = 0L,
            dirtyEndTick = maxTick,
            newSelectedTrackId = nextSelected,
            captureAudioSlot = true,
        ) { project ->
            project.copy(tracks = project.tracks.filterNot { it.trackId == trackId })
        }
        return true
    }

    fun renameTrack(trackId: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return
        commitScoreMutation(
            trackId = trackId,
            dirtyStartTick = 0L,
            dirtyEndTick = 0L,
            captureAudioSlot = false,
        ) { project ->
            project.copy(
                tracks = project.tracks.map { track ->
                    if (track.trackId == trackId) track.copy(name = trimmed) else track
                },
            )
        }
    }

    fun setTrackVoicebank(trackId: String, link: VoicebankLink?) {
        val current = _activeProject.value ?: return
        val target = current.tracks.firstOrNull { it.trackId == trackId } ?: return
        val maxTick = target.notes.maxOfOrNull { it.startTick + it.durationTicks } ?: 0L
        commitScoreMutation(
            trackId = trackId,
            dirtyStartTick = 0L,
            dirtyEndTick = maxTick,
            captureAudioSlot = false,
        ) { project ->
            project.copy(
                tracks = project.tracks.map { track ->
                    if (track.trackId == trackId) track.copy(voicebankLink = link) else track
                },
            )
        }
        scheduleDirtySpan(trackId, 0L, maxTick)
    }

    fun updateTrackMixer(
        trackId: String,
        volume: Float? = null,
        pan: Float? = null,
        mute: Boolean? = null,
        solo: Boolean? = null,
    ) {
        var updatedTrack: VocalTrack? = null
        synchronized(stateLock) {
            val current = _activeProject.value ?: return
            val nextTracks = current.tracks.map { track ->
                if (track.trackId == trackId) {
                    track.copy(
                        volume = (volume ?: track.volume).coerceIn(0f, 1.5f),
                        pan = (pan ?: track.pan).coerceIn(-1f, 1f),
                        mute = mute ?: track.mute,
                        solo = solo ?: track.solo,
                    ).also { updatedTrack = it }
                } else {
                    track
                }
            }
            if (updatedTrack == null) return
            _activeProject.value = current.copy(tracks = nextTracks)
            _hasUnsavedChanges.value = true
        }
        updatedTrack?.let { t ->
            engineBridge.syncMixerChannel(t.trackId, t.volume, t.pan, t.mute, t.solo)
        }
    }

    fun addNote(trackId: String, note: VocalNote) {
        commitScoreMutation(
            trackId = trackId,
            dirtyStartTick = note.startTick,
            dirtyEndTick = note.startTick + note.durationTicks,
        ) { project ->
            project.copy(
                tracks = project.tracks.map { track ->
                    if (track.trackId == trackId) {
                        track.copy(notes = (track.notes + note).sortedBy { it.startTick })
                    } else {
                        track
                    }
                },
            )
        }
        scheduleDirtySpan(trackId, note.startTick, note.startTick + note.durationTicks)
        triggerLiveNotePreview(trackId, note)
    }

    fun updateNote(
        trackId: String,
        updatedNote: VocalNote,
        previewNote: Boolean = true,
    ) {
        val current = _activeProject.value ?: return
        val existing = current.tracks
            .firstOrNull { it.trackId == trackId }
            ?.notes
            ?.firstOrNull { it.id == updatedNote.id }
            ?: return
        val dirtyStart = min(existing.startTick, updatedNote.startTick)
        val dirtyEnd = max(
            existing.startTick + existing.durationTicks,
            updatedNote.startTick + updatedNote.durationTicks,
        )
        val sanitizedNote = updatedNote.copy(
            startTick = updatedNote.startTick.coerceAtLeast(0L),
            durationTicks = updatedNote.durationTicks.coerceAtLeast(1L),
            midiNote = updatedNote.midiNote.coerceIn(0, 127),
            pitchPoints = updatedNote.pitchPoints
                .map { it.copy(tick = it.tick.coerceAtLeast(0L), offsetCents = it.offsetCents.coerceIn(-1200f, 1200f)) }
                .sortedBy { it.tick },
        )
        commitScoreMutation(
            trackId = trackId,
            dirtyStartTick = dirtyStart,
            dirtyEndTick = dirtyEnd,
        ) { project ->
            project.copy(
                tracks = project.tracks.map { track ->
                    if (track.trackId == trackId) {
                        track.copy(
                            notes = track.notes
                                .map { if (it.id == sanitizedNote.id) sanitizedNote else it }
                                .sortedBy { it.startTick },
                        )
                    } else {
                        track
                    }
                },
            )
        }
        scheduleDirtySpan(trackId, dirtyStart, dirtyEnd)
        if (previewNote) {
            triggerLiveNotePreview(trackId, sanitizedNote)
        }
    }

    fun updateNotePitchPoints(
        trackId: String,
        noteId: String,
        pitchPoints: List<PitchPoint>,
    ) {
        val current = _activeProject.value ?: return
        val existing = current.tracks
            .firstOrNull { it.trackId == trackId }
            ?.notes
            ?.firstOrNull { it.id == noteId }
            ?: return
        updateNote(
            trackId = trackId,
            updatedNote = existing.copy(pitchPoints = pitchPoints),
            previewNote = false,
        )
    }

    fun deleteNote(trackId: String, noteId: String) {
        val current = _activeProject.value ?: return
        val existing = current.tracks
            .firstOrNull { it.trackId == trackId }
            ?.notes
            ?.firstOrNull { it.id == noteId }
            ?: return
        val dirtyStart = existing.startTick
        val dirtyEnd = existing.startTick + existing.durationTicks
        commitScoreMutation(
            trackId = trackId,
            dirtyStartTick = dirtyStart,
            dirtyEndTick = dirtyEnd,
        ) { project ->
            project.copy(
                tracks = project.tracks.map { track ->
                    if (track.trackId == trackId) {
                        track.copy(notes = track.notes.filterNot { it.id == noteId })
                    } else {
                        track
                    }
                },
            )
        }
        scheduleDirtySpan(trackId, dirtyStart, dirtyEnd)
    }

    fun triggerLiveNotePreview(trackId: String, note: VocalNote) {
        val track = _activeProject.value?.tracks?.firstOrNull { it.trackId == trackId }
        val voicebankPath = track?.voicebankLink?.internalPath
        scope.launch(Dispatchers.Default) {
            engineBridge.triggerLiveNotePreview(
                trackId = trackId,
                midiNote = note.midiNote,
                lyric = note.lyric,
                phonemes = note.phonemes,
                voicebankPath = voicebankPath,
            )
        }
    }

    fun triggerMidiKeyPreview(trackId: String, midiNote: Int) {
        val track = _activeProject.value?.tracks?.firstOrNull { it.trackId == trackId }
        val voicebankPath = track?.voicebankLink?.internalPath
        val safeMidi = midiNote.coerceIn(0, 127)
        scope.launch(Dispatchers.Default) {
            engineBridge.triggerLiveNotePreview(
                trackId = trackId,
                midiNote = safeMidi,
                lyric = "a",
                phonemes = listOf("a"),
                voicebankPath = voicebankPath,
            )
        }
    }

    fun undo(): Boolean {
        var dirtyTrack: String? = null
        var dirtyStart = 0L
        var dirtyEnd = 0L
        var restoredAudio = false
        synchronized(stateLock) {
            val previous = undoScoreStack.removeLastOrNull() ?: return false
            val current = _activeProject.value ?: return false
            pushLimited(
                redoScoreStack,
                ScoreHistoryEntry(
                    project = current,
                    selectedTrackId = _selectedTrackId.value,
                    affectedTrackId = previous.affectedTrackId,
                    dirtyStartTick = previous.dirtyStartTick,
                    dirtyEndTick = previous.dirtyEndTick,
                ),
                MAX_SCORE_HISTORY,
            )

            val audioSlot = undoAudioSlots.removeLastOrNull()
            if (audioSlot != null) {
                val redoHandle = engineBridge.captureAudioSnapshot(
                    trackId = audioSlot.trackId,
                    startTick = audioSlot.startTick,
                    endTick = audioSlot.endTick,
                )
                pushAudioSlotLimited(redoAudioSlots, redoHandle)
                restoredAudio = engineBridge.restoreAudioSnapshot(audioSlot)
                engineBridge.releaseAudioSnapshot(audioSlot)
            }

            _activeProject.value = previous.project
            if (previous.selectedTrackId != null &&
                previous.project.tracks.any { it.trackId == previous.selectedTrackId }
            ) {
                _selectedTrackId.value = previous.selectedTrackId
            } else {
                _selectedTrackId.value = previous.project.tracks.firstOrNull()?.trackId
            }
            _hasUnsavedChanges.value = true
            dirtyTrack = previous.affectedTrackId
            dirtyStart = previous.dirtyStartTick
            dirtyEnd = previous.dirtyEndTick
            publishHistoryCountsLocked()
        }
        _activeProjectId.value?.let { pid ->
            _activeProject.value?.let { proj ->
                engineBridge.updateProjectJson(pid, proj.toJsonString())
            }
        }
        if (!restoredAudio && dirtyTrack != null) {
            scheduleDirtySpan(dirtyTrack!!, dirtyStart, dirtyEnd)
        }
        return true
    }

    fun redo(): Boolean {
        var dirtyTrack: String? = null
        var dirtyStart = 0L
        var dirtyEnd = 0L
        var restoredAudio = false
        synchronized(stateLock) {
            val next = redoScoreStack.removeLastOrNull() ?: return false
            val current = _activeProject.value ?: return false
            pushLimited(
                undoScoreStack,
                ScoreHistoryEntry(
                    project = current,
                    selectedTrackId = _selectedTrackId.value,
                    affectedTrackId = next.affectedTrackId,
                    dirtyStartTick = next.dirtyStartTick,
                    dirtyEndTick = next.dirtyEndTick,
                ),
                MAX_SCORE_HISTORY,
            )

            val audioSlot = redoAudioSlots.removeLastOrNull()
            if (audioSlot != null) {
                val undoHandle = engineBridge.captureAudioSnapshot(
                    trackId = audioSlot.trackId,
                    startTick = audioSlot.startTick,
                    endTick = audioSlot.endTick,
                )
                pushAudioSlotLimited(undoAudioSlots, undoHandle)
                restoredAudio = engineBridge.restoreAudioSnapshot(audioSlot)
                engineBridge.releaseAudioSnapshot(audioSlot)
            }

            _activeProject.value = next.project
            if (next.selectedTrackId != null &&
                next.project.tracks.any { it.trackId == next.selectedTrackId }
            ) {
                _selectedTrackId.value = next.selectedTrackId
            } else {
                _selectedTrackId.value = next.project.tracks.firstOrNull()?.trackId
            }
            _hasUnsavedChanges.value = true
            dirtyTrack = next.affectedTrackId
            dirtyStart = next.dirtyStartTick
            dirtyEnd = next.dirtyEndTick
            publishHistoryCountsLocked()
        }
        _activeProjectId.value?.let { pid ->
            _activeProject.value?.let { proj ->
                engineBridge.updateProjectJson(pid, proj.toJsonString())
            }
        }
        if (!restoredAudio && dirtyTrack != null) {
            scheduleDirtySpan(dirtyTrack!!, dirtyStart, dirtyEnd)
        }
        return true
    }

    fun togglePlayPause() {
        if (_transport.value.isPlaying) {
            pausePlayback()
        } else {
            startPlayback()
        }
    }

    fun startPlayback() {
        val project = _activeProject.value ?: return
        if (onBeforeStartPlayback?.invoke() == false) {
            return
        }
        val current = _transport.value
        val startTick = if (current.loopEnabled && current.playheadTick >= current.loopEndTick) {
            current.loopStartTick
        } else {
            current.playheadTick
        }
        _transport.value = current.copy(isPlaying = true, playheadTick = startTick)
        syncTransportToBridge()
        startPlaybackTicker(project.ppq, project.tempoBpm)
    }

    fun pausePlayback() {
        stopPlaybackInternal(resetPlayhead = false)
        syncTransportToBridge()
        onPlaybackStopped?.invoke()
    }

    fun stopPlayback() {
        stopPlaybackInternal(resetPlayhead = true)
        syncTransportToBridge()
        onPlaybackStopped?.invoke()
    }

    fun seekToTick(tick: Long) {
        val clamped = tick.coerceAtLeast(0L)
        _transport.update { it.copy(playheadTick = clamped) }
        syncTransportToBridge()
    }

    fun setLoopEnabled(enabled: Boolean) {
        _transport.update { it.copy(loopEnabled = enabled) }
        syncTransportToBridge()
    }

    fun setLoopRange(startTick: Long, endTick: Long) {
        val ppq = (_activeProject.value?.ppq ?: 480).toLong()
        val safeStart = startTick.coerceAtLeast(0L)
        val safeEnd = endTick.coerceAtLeast(safeStart + ppq)
        _transport.update {
            it.copy(loopStartTick = safeStart, loopEndTick = safeEnd)
        }
        syncTransportToBridge()
    }

    fun saveActiveProject(): Boolean {
        val projectId = _activeProjectId.value ?: return false
        val project = _activeProject.value ?: return false
        projectRepository.saveProject(projectId, project)
        _hasUnsavedChanges.value = false
        _lastSavedEpochMs.value = System.currentTimeMillis()
        return true
    }

    fun saveActiveProjectIfDirty(): Boolean {
        if (!_hasUnsavedChanges.value) return false
        return saveActiveProject()
    }

    private fun commitScoreMutation(
        trackId: String?,
        dirtyStartTick: Long,
        dirtyEndTick: Long,
        newSelectedTrackId: String? = null,
        captureAudioSlot: Boolean = true,
        transform: (VocalProject) -> VocalProject,
    ) {
        synchronized(stateLock) {
            val current = _activeProject.value ?: return
            val updated = transform(current)
            if (updated == current) return

            val safeStart = dirtyStartTick.coerceAtLeast(0L)
            val safeEnd = dirtyEndTick.coerceAtLeast(safeStart)

            pushLimited(
                undoScoreStack,
                ScoreHistoryEntry(
                    project = current,
                    selectedTrackId = _selectedTrackId.value,
                    affectedTrackId = trackId,
                    dirtyStartTick = safeStart,
                    dirtyEndTick = safeEnd,
                ),
                MAX_SCORE_HISTORY,
            )

            if (captureAudioSlot && trackId != null) {
                val snapshot = engineBridge.captureAudioSnapshot(
                    trackId = trackId,
                    startTick = safeStart,
                    endTick = safeEnd,
                )
                pushAudioSlotLimited(undoAudioSlots, snapshot)
            }

            redoScoreStack.clear()
            while (redoAudioSlots.isNotEmpty()) {
                engineBridge.releaseAudioSnapshot(redoAudioSlots.removeFirst())
            }

            _activeProject.value = updated
            if (newSelectedTrackId != null) {
                _selectedTrackId.value = newSelectedTrackId
            }
            _hasUnsavedChanges.value = true
            publishHistoryCountsLocked()
        }
        val pid = _activeProjectId.value
        val updatedProj = _activeProject.value
        if (pid != null && updatedProj != null) {
            engineBridge.updateProjectJson(pid, updatedProj.toJsonString())
        }
    }

    private fun scheduleDirtySpan(trackId: String, startTick: Long, endTick: Long) {
        val projectId = _activeProjectId.value ?: return
        val safeStart = startTick.coerceAtLeast(0L)
        val safeEnd = endTick.coerceAtLeast(safeStart)

        synchronized(stateLock) {
            val existing = pendingDirtySpan
            pendingDirtySpan = if (existing != null && existing.projectId == projectId && existing.trackId == trackId) {
                existing.copy(
                    startTick = min(existing.startTick, safeStart),
                    endTick = max(existing.endTick, safeEnd),
                )
            } else {
                PendingDirtySpan(projectId, trackId, safeStart, safeEnd)
            }
            dirtyDebounceJob?.cancel()
            dirtyDebounceJob = scope.launch {
                delay(DIRTY_SPAN_DEBOUNCE_MS)
                val toDispatch = synchronized(stateLock) {
                    val span = pendingDirtySpan
                    pendingDirtySpan = null
                    span
                } ?: return@launch
                engineBridge.notifyDirtySpan(
                    projectId = toDispatch.projectId,
                    trackId = toDispatch.trackId,
                    startTick = toDispatch.startTick,
                    endTick = toDispatch.endTick,
                )
                _lastDirtyNotificationSummary.value =
                    "Dirty span ${toDispatch.startTick}..${toDispatch.endTick} ticks"
            }
        }
    }

    private fun cancelPendingDirtyDebounce() {
        dirtyDebounceJob?.cancel()
        dirtyDebounceJob = null
        pendingDirtySpan = null
    }

    private fun startPlaybackTicker(ppq: Int, tempoBpm: Double) {
        playbackJob?.cancel()
        playbackJob = scope.launch {
            var lastNs = System.nanoTime()
            while (isActive && _transport.value.isPlaying) {
                delay(33L)
                if (engineBridge.isNativeLoaded) {
                    val nativeTick = engineBridge.getPlayheadTick().coerceAtLeast(0L)
                    _transport.update { state ->
                        if (!state.isPlaying) return@update state
                        state.copy(playheadTick = nativeTick)
                    }
                    continue
                }
                val nowNs = System.nanoTime()
                val elapsedSec = ((nowNs - lastNs).coerceAtLeast(0L)) / 1_000_000_000.0
                lastNs = nowNs

                val currentProject = _activeProject.value ?: break
                val activePpq = currentProject.ppq.coerceAtLeast(96)
                val activeBpm = currentProject.tempoBpm.coerceIn(30.0, 300.0)
                val ticksPerSec = (activeBpm / 60.0) * activePpq
                val deltaTicks = (elapsedSec * ticksPerSec).toLong().coerceAtLeast(1L)

                _transport.update { state ->
                    if (!state.isPlaying) return@update state
                    var nextTick = state.playheadTick + deltaTicks
                    if (state.loopEnabled && state.loopEndTick > state.loopStartTick && nextTick >= state.loopEndTick) {
                        val loopLen = state.loopEndTick - state.loopStartTick
                        nextTick = state.loopStartTick + ((nextTick - state.loopStartTick) % loopLen)
                    }
                    state.copy(playheadTick = nextTick)
                }
            }
        }
    }

    private fun stopPlaybackInternal(resetPlayhead: Boolean) {
        playbackJob?.cancel()
        playbackJob = null
        _transport.update { state ->
            val targetTick = if (resetPlayhead) {
                if (state.loopEnabled) state.loopStartTick else 0L
            } else {
                state.playheadTick
            }
            state.copy(isPlaying = false, playheadTick = targetTick)
        }
    }

    private fun syncTransportToBridge() {
        val project = _activeProject.value ?: return
        val t = _transport.value
        engineBridge.setTransport(
            isPlaying = t.isPlaying,
            playheadTick = t.playheadTick,
            loopEnabled = t.loopEnabled,
            loopStartTick = t.loopStartTick,
            loopEndTick = t.loopEndTick,
            tempoBpm = project.tempoBpm,
            ppq = project.ppq,
        )
    }

    private fun <T> pushLimited(deque: ArrayDeque<T>, item: T, maxItems: Int) {
        while (deque.size >= maxItems) {
            deque.removeFirst()
        }
        deque.addLast(item)
    }

    private fun pushAudioSlotLimited(deque: ArrayDeque<AudioSnapshotHandle>, handle: AudioSnapshotHandle) {
        while (deque.size >= MAX_AUDIO_SNAPSHOT_SLOTS) {
            val evicted = deque.removeFirst()
            engineBridge.releaseAudioSnapshot(evicted)
        }
        deque.addLast(handle)
    }

    private fun clearHistoryLocked() {
        undoScoreStack.clear()
        redoScoreStack.clear()
        while (undoAudioSlots.isNotEmpty()) {
            engineBridge.releaseAudioSnapshot(undoAudioSlots.removeFirst())
        }
        while (redoAudioSlots.isNotEmpty()) {
            engineBridge.releaseAudioSnapshot(redoAudioSlots.removeFirst())
        }
    }

    private fun publishHistoryCountsLocked() {
        _undoCount.value = undoScoreStack.size
        _redoCount.value = redoScoreStack.size
        _canUndo.value = undoScoreStack.isNotEmpty()
        _canRedo.value = redoScoreStack.isNotEmpty()
        _undoAudioSlotCount.value = undoAudioSlots.size
        _redoAudioSlotCount.value = redoAudioSlots.size
    }

    companion object {
        const val MAX_SCORE_HISTORY = 50
        const val MAX_AUDIO_SNAPSHOT_SLOTS = 3
        const val DIRTY_SPAN_DEBOUNCE_MS = 500L
    }
}
