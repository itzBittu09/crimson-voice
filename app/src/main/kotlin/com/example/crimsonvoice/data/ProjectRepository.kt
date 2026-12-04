package com.example.crimsonvoice.data

import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Repository for reading and atomically writing .vproj.json files in filesDir/projects/.
 */
class ProjectRepository(filesDir: File) {
    private val projectsDir = File(filesDir, "projects").apply { mkdirs() }

    fun listProjects(): List<ProjectSummary> {
        projectsDir.mkdirs()
        val files = projectsDir.listFiles { file ->
            file.isFile && file.name.endsWith(EXTENSION)
        } ?: return emptyList()

        return files.mapNotNull { file ->
            runCatching {
                val id = file.name.removeSuffix(EXTENSION)
                val project = VocalProject.fromJsonString(file.readText(StandardCharsets.UTF_8))
                ProjectSummary(
                    projectId = id,
                    projectName = project.projectName,
                    ppq = project.ppq,
                    tempoBpm = project.tempoBpm,
                    trackCount = project.tracks.size,
                    lastModifiedMs = file.lastModified(),
                )
            }.getOrNull()
        }.sortedByDescending { it.lastModifiedMs }
    }

    fun createProject(name: String, ppq: Int, tempoBpm: Double): Pair<String, VocalProject> {
        val cleanName = name.trim().ifBlank { "Untitled Song" }
        val projectId = buildProjectId(cleanName)
        val project = VocalProject(
            schemaVersion = VocalProject.CURRENT_SCHEMA_VERSION,
            projectName = cleanName,
            ppq = ppq.coerceIn(96, 1920),
            tempoBpm = tempoBpm.coerceIn(30.0, 300.0),
            timeSignature = TimeSignature(4, 4),
            tracks = listOf(
                VocalTrack(
                    trackId = UUID.randomUUID().toString(),
                    name = "Lead Vocal",
                )
            ),
        )
        saveProject(projectId, project)
        return projectId to project
    }

    fun loadProject(projectId: String): VocalProject? {
        val file = projectFile(projectId)
        if (!file.isFile) return null
        return runCatching {
            VocalProject.fromJsonString(file.readText(StandardCharsets.UTF_8))
        }.getOrNull()
    }

    fun saveProject(projectId: String, project: VocalProject) {
        projectsDir.mkdirs()
        AtomicFileStorage.writeUtf8Atomic(projectFile(projectId), project.toJsonString())
    }

    fun renameProject(projectId: String, newName: String): VocalProject? {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return null
        val current = loadProject(projectId) ?: return null
        val updated = current.copy(projectName = trimmed)
        saveProject(projectId, updated)
        return updated
    }

    fun deleteProject(projectId: String): Boolean {
        val file = projectFile(projectId)
        val tmp = File(projectsDir, "${file.name}.tmp")
        if (tmp.exists()) tmp.delete()
        return file.exists() && file.delete()
    }

    fun projectFile(projectId: String): File {
        val sanitized = projectId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(projectsDir, "$sanitized$EXTENSION")
    }

    private fun buildProjectId(name: String): String {
        val slug = name.lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .take(24)
            .ifBlank { "project" }
        val suffix = UUID.randomUUID().toString().take(8)
        return "${slug}_$suffix"
    }

    companion object {
        const val EXTENSION = ".vproj.json"
    }
}
