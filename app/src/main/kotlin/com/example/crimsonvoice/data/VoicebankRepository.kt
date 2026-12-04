package com.example.crimsonvoice.data

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.UUID

data class ImportedVoicebank(
    val voicebankId: String,
    val displayName: String,
    val internalPath: String,
    val sourceUriHint: String,
    val hasOtoIni: Boolean,
    val wavFileCount: Int,
    val totalBytes: Long,
) {
    fun toVoicebankLink(): VoicebankLink = VoicebankLink(
        voicebankId = voicebankId,
        displayName = displayName,
        internalPath = internalPath,
        sourceUriHint = sourceUriHint,
    )
}

/**
 * Imports UTAU voicebanks (oto.ini, .wav) into filesDir/voicebanks/<id>/ so Rust reads local paths.
 */
class VoicebankRepository(filesDir: File) {
    private val voicebanksDir = File(filesDir, "voicebanks").apply { mkdirs() }

    fun listVoicebanks(): List<ImportedVoicebank> {
        voicebanksDir.mkdirs()
        val dirs = voicebanksDir.listFiles { file -> file.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { dir -> inspectDirectory(dir) }
            .sortedBy { it.displayName.lowercase() }
    }

    fun validateVoicebank(link: VoicebankLink?): Boolean {
        if (link == null) return false
        val targetDir = File(link.internalPath)
        if (!targetDir.isDirectory || !targetDir.canRead()) return false
        return targetDir.walkTopDown().any { it.isFile && it.extension.equals("wav", ignoreCase = true) }
    }

    fun importFromTreeUri(contentResolver: ContentResolver, treeUri: Uri): ImportedVoicebank {
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocId)
        val displayName = queryDocumentName(contentResolver, rootDocUri)
            ?.takeIf { it.isNotBlank() }
            ?: treeDocId.substringAfterLast('/').substringAfterLast(':').ifBlank { "Voicebank" }

        val voicebankId = buildVoicebankId(displayName)
        val targetDir = File(voicebanksDir, voicebankId).apply { mkdirs() }

        var copiedCount = 0
        try {
            copiedCount = copyTreeRecursive(
                contentResolver = contentResolver,
                treeUri = treeUri,
                parentDocId = treeDocId,
                targetDir = targetDir,
            )
            if (copiedCount == 0) {
                throw IllegalStateException("Selected folder contains no oto.ini or .wav files.")
            }
            val meta = JSONObject().apply {
                put("voicebank_id", voicebankId)
                put("display_name", displayName)
                put("internal_path", targetDir.absolutePath)
                put("source_uri_hint", treeUri.toString())
            }
            AtomicFileStorage.writeUtf8Atomic(File(targetDir, META_FILE_NAME), meta.toString(2))
            return inspectDirectory(targetDir)
                ?: throw IllegalStateException("Failed to inspect imported voicebank.")
        } catch (e: Exception) {
            targetDir.deleteRecursively()
            throw e
        }
    }

    fun deleteVoicebank(voicebankId: String): Boolean {
        val sanitized = voicebankId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val dir = File(voicebanksDir, sanitized)
        return dir.isDirectory && dir.deleteRecursively()
    }

    private fun inspectDirectory(dir: File): ImportedVoicebank? {
        if (!dir.isDirectory) return null
        val metaFile = File(dir, META_FILE_NAME)
        val meta = runCatching {
            if (metaFile.isFile) JSONObject(metaFile.readText(StandardCharsets.UTF_8)) else null
        }.getOrNull()

        var hasOto = false
        var wavCount = 0
        var totalBytes = 0L
        dir.walkTopDown().filter { it.isFile }.forEach { file ->
            if (file.name != META_FILE_NAME) {
                totalBytes += file.length()
            }
            if (file.name.equals("oto.ini", ignoreCase = true)) {
                hasOto = true
                normalizeOtoIniToUtf8(file)
            } else if (file.extension.equals("wav", ignoreCase = true)) {
                wavCount++
            }
        }

        val id = meta?.optString("voicebank_id", "")?.ifBlank { dir.name } ?: dir.name
        val displayName = meta?.optString("display_name", "")?.ifBlank { dir.name } ?: dir.name
        val sourceHint = meta?.optString("source_uri_hint", "") ?: ""

        return ImportedVoicebank(
            voicebankId = id,
            displayName = displayName,
            internalPath = dir.absolutePath,
            sourceUriHint = sourceHint,
            hasOtoIni = hasOto,
            wavFileCount = wavCount,
            totalBytes = totalBytes,
        )
    }

    private fun copyTreeRecursive(
        contentResolver: ContentResolver,
        treeUri: Uri,
        parentDocId: String,
        targetDir: File,
    ): Int {
        var count = 0
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext()) {
                val docId = cursor.getString(idIdx) ?: continue
                val rawName = cursor.getString(nameIdx) ?: continue
                val safeName = sanitizeSegment(rawName)
                val mime = cursor.getString(mimeIdx) ?: ""

                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    val subDir = File(targetDir, safeName).apply { mkdirs() }
                    count += copyTreeRecursive(contentResolver, treeUri, docId, subDir)
                } else if (shouldCopyVoicebankAsset(safeName)) {
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    val destFile = File(targetDir, safeName)
                    contentResolver.openInputStream(docUri)?.use { input ->
                        FileOutputStream(destFile).use { output ->
                            input.copyTo(output, bufferSize = 8192)
                        }
                        count++
                    }
                }
            }
        }
        return count
    }

    private fun queryDocumentName(contentResolver: ContentResolver, docUri: Uri): String? {
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        return contentResolver.query(docUri, projection, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }

    private fun shouldCopyVoicebankAsset(fileName: String): Boolean {
        val lower = fileName.lowercase()
        return lower.endsWith(".wav") || lower == "oto.ini" || lower == "character.txt" || lower == "prefix.map"
    }

    private fun sanitizeSegment(name: String): String =
        name.replace('/', '_').replace('\\', '_').replace("..", "_")

    private fun normalizeOtoIniToUtf8(file: File) {
        runCatching {
            val bytes = file.readBytes()
            val utf8Decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            try {
                utf8Decoder.decode(ByteBuffer.wrap(bytes))
                return // Already valid UTF-8
            } catch (_: Exception) {
                // Not valid UTF-8; decode as Shift_JIS (CP932) and rewrite as UTF-8
            }
            val sjis = runCatching { Charset.forName("Shift_JIS") }.getOrNull() ?: return
            val decoded = sjis.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE)
                .onUnmappableCharacter(CodingErrorAction.REPLACE)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
            AtomicFileStorage.writeUtf8Atomic(file, decoded)
        }
    }

    private fun buildVoicebankId(displayName: String): String {
        val slug = displayName.lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .take(20)
            .ifBlank { "voicebank" }
        val suffix = UUID.randomUUID().toString().take(8)
        return "${slug}_$suffix"
    }

    companion object {
        private const val META_FILE_NAME = "voicebank.meta.json"
    }
}
