package com.example.crimsonvoice

import android.app.Application
import com.example.crimsonvoice.data.AppSettings
import com.example.crimsonvoice.data.ProjectRepository
import com.example.crimsonvoice.data.SettingsRepository
import com.example.crimsonvoice.data.VocalProject
import com.example.crimsonvoice.data.VoicebankRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide singleton preserving repositories, settings, active project, and (in Phases 2-3)
 * the active AAudio stream, chunked RAM cache, and Undo/Redo stack across activity transitions.
 */
class CrimsonVoiceApp : Application() {
    lateinit var projectRepository: ProjectRepository
        private set
    lateinit var settingsRepository: SettingsRepository
        private set
    lateinit var voicebankRepository: VoicebankRepository
        private set

    private val _settings = MutableStateFlow(AppSettings())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _activeProjectId = MutableStateFlow<String?>(null)
    val activeProjectId: StateFlow<String?> = _activeProjectId.asStateFlow()

    private val _activeProject = MutableStateFlow<VocalProject?>(null)
    val activeProject: StateFlow<VocalProject?> = _activeProject.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        projectRepository = ProjectRepository(filesDir)
        settingsRepository = SettingsRepository(filesDir)
        voicebankRepository = VoicebankRepository(filesDir)
        _settings.value = settingsRepository.load()
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val saved = settingsRepository.save(transform(_settings.value))
        _settings.value = saved
    }

    fun openProjectInSession(projectId: String): VocalProject? {
        val loaded = projectRepository.loadProject(projectId) ?: return null
        _activeProjectId.value = projectId
        _activeProject.value = loaded
        return loaded
    }

    fun updateActiveProject(projectId: String, updated: VocalProject) {
        _activeProjectId.value = projectId
        _activeProject.value = updated
        projectRepository.saveProject(projectId, updated)
    }

    fun clearActiveProjectIfMatches(projectId: String) {
        if (_activeProjectId.value == projectId) {
            _activeProjectId.value = null
            _activeProject.value = null
        }
    }
}
