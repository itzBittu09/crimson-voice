package com.example.crimsonvoice

import android.app.Application
import com.example.crimsonvoice.data.AppSettings
import com.example.crimsonvoice.data.ProjectRepository
import com.example.crimsonvoice.data.SettingsRepository
import com.example.crimsonvoice.data.VocalProject
import com.example.crimsonvoice.data.VoicebankRepository
import com.example.crimsonvoice.engine.AndroidAudioFocusController
import com.example.crimsonvoice.engine.VocalEngineBridge
import com.example.crimsonvoice.state.ProjectSessionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide singleton preserving repositories, settings, shared score/transport session state,
 * chunked RAM cache bridge, and Undo/Redo stack across activity transitions.
 */
class CrimsonVoiceApp : Application() {
    lateinit var projectRepository: ProjectRepository
        private set
    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var voicebankRepository: VoicebankRepository
        private set
    lateinit var engineBridge: VocalEngineBridge
        private set
    lateinit var audioFocusController: AndroidAudioFocusController
        private set
    lateinit var sessionState: ProjectSessionState
        private set

    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    val activeProjectId: StateFlow<String?>
        get() = sessionState.activeProjectId

    val activeProject: StateFlow<VocalProject?>
        get() = sessionState.activeProject

    override fun onCreate() {
        super.onCreate()
        projectRepository = ProjectRepository(filesDir)
        settingsRepository = SettingsRepository(filesDir)
        voicebankRepository = VoicebankRepository(filesDir)
        val loadedSettings = settingsRepository.load()
        _settings.value = loadedSettings
        engineBridge = VocalEngineBridge()
        sessionState = ProjectSessionState(
            projectRepository = projectRepository,
            engineBridge = engineBridge,
            initialSettings = loadedSettings,
        )
        audioFocusController = AndroidAudioFocusController(
            context = this,
            engineBridge = engineBridge,
            onSystemPauseRequested = { sessionState.pausePlayback() },
        )
        sessionState.onBeforeStartPlayback = { audioFocusController.requestFocusForPlayback() }
        sessionState.onPlaybackStopped = { audioFocusController.abandonFocus() }
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val saved = settingsRepository.save(transform(_settings.value))
        _settings.value = saved
        sessionState.applySettings(saved)
    }

    fun openProjectInSession(projectId: String, forceReload: Boolean = false): VocalProject? =
        sessionState.openProject(projectId, forceReloadFromDisk = forceReload)

    fun updateActiveProject(projectId: String, updated: VocalProject) {
        sessionState.updateActiveProjectMetadata(projectId, updated)
    }

    fun clearActiveProjectIfMatches(projectId: String) {
        sessionState.clearActiveProjectIfMatches(projectId)
    }
}
