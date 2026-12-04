package com.example.crimsonvoice

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.crimsonvoice.data.ImportedVoicebank
import com.example.crimsonvoice.data.VocalTrack
import com.example.crimsonvoice.ui.composer.LoopRangeDialog
import com.example.crimsonvoice.ui.composer.MissingVoicebankDialog
import com.example.crimsonvoice.ui.composer.TrackChannelCard
import com.example.crimsonvoice.ui.composer.TrackRenameDialog
import com.example.crimsonvoice.ui.composer.TransportControlBar
import com.example.crimsonvoice.ui.composer.VoicebankPickerDialog
import com.example.crimsonvoice.ui.composer.VoicebankStatus
import com.example.crimsonvoice.ui.theme.CrimsonVoiceTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ProjectComposerActivity : ComponentActivity() {
    private val app by lazy { application as CrimsonVoiceApp }
    private var resumeTick by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val projectId = intent.getStringExtra(EXTRA_PROJECT_ID).orEmpty()
        val loaded = if (projectId.isNotBlank()) app.openProjectInSession(projectId) else null

        setContent {
            CrimsonVoiceTheme {
                if (projectId.isBlank() || loaded == null) {
                    MissingProjectFallback(
                        projectId = projectId,
                        onBack = { finish() },
                    )
                } else {
                    ProjectComposerScreen(
                        app = app,
                        projectId = projectId,
                        refreshTrigger = resumeTick,
                        onBack = {
                            app.sessionState.pausePlayback()
                            app.sessionState.saveActiveProjectIfDirty()
                            finish()
                        },
                        onOpenSettings = {
                            startActivity(Intent(this, SettingsActivity::class.java))
                        },
                        onOpenPianoRoll = { trackId ->
                            app.sessionState.selectTrack(trackId)
                            startActivity(
                                PianoRollActivity.createIntent(
                                    context = this,
                                    projectId = projectId,
                                    trackId = trackId,
                                ),
                            )
                        },
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumeTick++
    }

    override fun onPause() {
        super.onPause()
        app.sessionState.saveActiveProjectIfDirty()
    }

    override fun onDestroy() {
        if (isFinishing) {
            app.sessionState.pausePlayback()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PROJECT_ID = "project_id"

        fun createIntent(context: Context, projectId: String): Intent =
            Intent(context, ProjectComposerActivity::class.java).apply {
                putExtra(EXTRA_PROJECT_ID, projectId)
            }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MissingProjectFallback(
    projectId: String,
    onBack: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Project Composer") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "Unable to load project",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = if (projectId.isBlank()) {
                        "No project_id was provided in the launch intent."
                    } else {
                        "Could not read filesDir/projects/$projectId.vproj.json."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = onBack) {
                    Text("Return to Projects")
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProjectComposerScreen(
    app: CrimsonVoiceApp,
    projectId: String,
    refreshTrigger: Int,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenPianoRoll: (trackId: String) -> Unit,
) {
    val context = LocalContext.current
    val session = app.sessionState
    val project by session.activeProject.collectAsState()
    val selectedTrackId by session.selectedTrackId.collectAsState()
    val transport by session.transport.collectAsState()
    val canUndo by session.canUndo.collectAsState()
    val canRedo by session.canRedo.collectAsState()
    val undoAudioSlots by session.undoAudioSlotCount.collectAsState()
    val redoAudioSlots by session.redoAudioSlotCount.collectAsState()
    val hasUnsavedChanges by session.hasUnsavedChanges.collectAsState()
    val useMultichunk by session.enableUseMultichunkBuffer.collectAsState()
    val loadMultichunk by session.enableLoadMultichunkBuffer.collectAsState()
    val dirtySummary by session.lastDirtyNotificationSummary.collectAsState()

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var voicebanks by remember { mutableStateOf<List<ImportedVoicebank>>(emptyList()) }
    var voicebanksLoaded by remember { mutableStateOf(false) }
    var deferredVoicebankTrackIds by rememberSaveable(projectId) { mutableStateOf(emptyList<String>()) }
    var voicebankPickerTrack by remember { mutableStateOf<VocalTrack?>(null) }
    var renameTrackTarget by remember { mutableStateOf<VocalTrack?>(null) }
    var deleteTrackTarget by remember { mutableStateOf<VocalTrack?>(null) }
    var showLoopRangeDialog by remember { mutableStateOf(false) }
    var isImportingVoicebank by remember { mutableStateOf(false) }

    val activeProject = project ?: return

    fun trackVoicebankStatus(track: VocalTrack): VoicebankStatus {
        val link = track.voicebankLink ?: return VoicebankStatus.UNASSIGNED
        val matched = voicebanks.any {
            (it.internalPath == link.internalPath || it.voicebankId == link.voicebankId) &&
                it.wavFileCount > 0
        }
        return if (matched) VoicebankStatus.LINKED else VoicebankStatus.BROKEN
    }

    val pendingMissingTrack = remember(activeProject.tracks, voicebanks, voicebanksLoaded, deferredVoicebankTrackIds) {
        if (!voicebanksLoaded) {
            null
        } else {
            activeProject.tracks.firstOrNull { track ->
                track.trackId !in deferredVoicebankTrackIds &&
                    trackVoicebankStatus(track) != VoicebankStatus.LINKED
            }
        }
    }

    LaunchedEffect(projectId, refreshTrigger) {
        voicebanks = withContext(Dispatchers.IO) {
            app.voicebankRepository.listVoicebanks()
        }
        voicebanksLoaded = true
    }

    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        isImportingVoicebank = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    app.voicebankRepository.importFromTreeUri(context.contentResolver, uri)
                }
            }
            isImportingVoicebank = false
            voicebanks = app.voicebankRepository.listVoicebanks()
            result.onSuccess { imported ->
                val targetTrack = voicebankPickerTrack
                if (targetTrack != null) {
                    session.setTrackVoicebank(targetTrack.trackId, imported.toVoicebankLink())
                    deferredVoicebankTrackIds = deferredVoicebankTrackIds - targetTrack.trackId
                    voicebankPickerTrack = null
                }
                snackbarHostState.showSnackbar(
                    "Imported '${imported.displayName}' (${imported.wavFileCount} .wav)",
                )
            }.onFailure { err ->
                snackbarHostState.showSnackbar("Voicebank import failed: ${err.message ?: "unknown error"}")
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                title = {
                    Column {
                        Text(
                            text = activeProject.projectName,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = buildString {
                                append(if (app.engineBridge.isNativeLoaded) "Rust Engine" else "Engine Stub")
                                append(" • Multichunk ")
                                append(if (useMultichunk && loadMultichunk) "On" else "Partial/Off")
                                if (hasUnsavedChanges) append(" • Unsaved")
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                actions = {
                    TextButton(
                        enabled = canUndo,
                        onClick = { session.undo() },
                    ) {
                        Text("Undo")
                    }
                    TextButton(
                        enabled = canRedo,
                        onClick = { session.redo() },
                    ) {
                        Text("Redo")
                    }
                    IconButton(
                        onClick = {
                            if (session.saveActiveProject()) {
                                scope.launch {
                                    snackbarHostState.showSnackbar("Saved $projectId.vproj.json atomically")
                                }
                            }
                        },
                    ) {
                        Icon(Icons.Default.Check, contentDescription = "Save Project")
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings")
                    }
                },
            )
        },
        bottomBar = {
            TransportControlBar(
                transport = transport,
                ppq = activeProject.ppq,
                tempoBpm = activeProject.tempoBpm,
                timeSignature = activeProject.timeSignature,
                onTogglePlayPause = { session.togglePlayPause() },
                onStop = { session.stopPlayback() },
                onToggleLoop = { session.setLoopEnabled(!transport.loopEnabled) },
                onEditLoopRange = { showLoopRangeDialog = true },
                onAddTrack = {
                    val created = session.addTrack()
                    if (created != null) {
                        deferredVoicebankTrackIds = deferredVoicebankTrackIds + created.trackId
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = dirtySummary
                            ?: "Tracks: ${activeProject.tracks.size} • Audio slots U:$undoAudioSlots/3 R:$redoAudioSlots/3",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val targetTrackId = selectedTrackId ?: activeProject.tracks.firstOrNull()?.trackId
                    if (targetTrackId != null) {
                        OutlinedButton(
                            onClick = { onOpenPianoRoll(targetTrackId) },
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        ) {
                            Text("Edit Selected")
                        }
                    }
                }
            }

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .weight(1f),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                itemsIndexed(activeProject.tracks, key = { _, t -> t.trackId }) { index, track ->
                    TrackChannelCard(
                        track = track,
                        index = index,
                        isSelected = track.trackId == selectedTrackId,
                        voicebankStatus = trackVoicebankStatus(track),
                        canDelete = activeProject.tracks.size > 1,
                        onSelect = { session.selectTrack(track.trackId) },
                        onOpenPianoRoll = { onOpenPianoRoll(track.trackId) },
                        onChangeVoicebank = {
                            voicebanks = app.voicebankRepository.listVoicebanks()
                            voicebankPickerTrack = track
                        },
                        onRename = { renameTrackTarget = track },
                        onDelete = { deleteTrackTarget = track },
                        onVolumeChange = { vol -> session.updateTrackMixer(track.trackId, volume = vol) },
                        onPanChange = { pan -> session.updateTrackMixer(track.trackId, pan = pan) },
                        onToggleMute = { session.updateTrackMixer(track.trackId, mute = !track.mute) },
                        onToggleSolo = { session.updateTrackMixer(track.trackId, solo = !track.solo) },
                    )
                }

                item {
                    Spacer(Modifier.height(4.dp))
                    OutlinedButton(
                        onClick = {
                            val created = session.addTrack()
                            if (created != null) {
                                deferredVoicebankTrackIds = deferredVoicebankTrackIds + created.trackId
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null)
                        Text("  Add Singer Track")
                    }
                }
            }
        }
    }

    if (voicebankPickerTrack == null && pendingMissingTrack != null) {
        MissingVoicebankDialog(
            trackName = pendingMissingTrack.name,
            isBrokenLink = pendingMissingTrack.voicebankLink != null,
            missingName = pendingMissingTrack.voicebankLink?.displayName,
            onSelectVoicebankAgain = {
                voicebanks = app.voicebankRepository.listVoicebanks()
                voicebankPickerTrack = pendingMissingTrack
            },
            onSetVoicebankLater = {
                deferredVoicebankTrackIds = deferredVoicebankTrackIds + pendingMissingTrack.trackId
            },
        )
    }

    voicebankPickerTrack?.let { target ->
        VoicebankPickerDialog(
            trackName = target.name,
            voicebanks = voicebanks,
            isImporting = isImportingVoicebank,
            onSelectVoicebank = { imported ->
                session.setTrackVoicebank(target.trackId, imported.toVoicebankLink())
                deferredVoicebankTrackIds = deferredVoicebankTrackIds - target.trackId
                voicebankPickerTrack = null
            },
            onImportFolder = { folderPicker.launch(null) },
            onClearVoicebank = {
                session.setTrackVoicebank(target.trackId, null)
                deferredVoicebankTrackIds = deferredVoicebankTrackIds + target.trackId
                voicebankPickerTrack = null
            },
            onDismiss = {
                deferredVoicebankTrackIds = deferredVoicebankTrackIds + target.trackId
                voicebankPickerTrack = null
            },
        )
    }

    renameTrackTarget?.let { target ->
        TrackRenameDialog(
            initialName = target.name,
            onDismiss = { renameTrackTarget = null },
            onConfirm = { newName ->
                session.renameTrack(target.trackId, newName)
                renameTrackTarget = null
            },
        )
    }

    deleteTrackTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTrackTarget = null },
            title = { Text("Remove Track?") },
            text = { Text("Remove '${target.name}' and its ${target.notes.size} note(s)?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        session.removeTrack(target.trackId)
                        deleteTrackTarget = null
                    },
                ) {
                    Text("Remove", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTrackTarget = null }) {
                    Text("Cancel")
                }
            },
        )
    }

    if (showLoopRangeDialog) {
        LoopRangeDialog(
            ppq = activeProject.ppq,
            timeSignature = activeProject.timeSignature,
            currentStartTick = transport.loopStartTick,
            currentEndTick = transport.loopEndTick,
            onDismiss = { showLoopRangeDialog = false },
            onConfirm = { startTick, endTick ->
                session.setLoopRange(startTick, endTick)
                session.setLoopEnabled(true)
                showLoopRangeDialog = false
            },
        )
    }
}
