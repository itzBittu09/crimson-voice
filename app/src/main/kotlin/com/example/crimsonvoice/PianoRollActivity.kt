package com.example.crimsonvoice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.crimsonvoice.data.PitchCurveMode
import com.example.crimsonvoice.ui.pianoroll.LyricG2pDialog
import com.example.crimsonvoice.ui.pianoroll.PianoRollCanvas
import com.example.crimsonvoice.ui.pianoroll.PianoRollTool
import com.example.crimsonvoice.ui.pianoroll.PitchInspectorBar
import com.example.crimsonvoice.ui.theme.CrimsonVoiceTheme
import kotlinx.coroutines.launch

class PianoRollActivity : ComponentActivity() {
    private val app by lazy { application as CrimsonVoiceApp }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val projectId = intent.getStringExtra(EXTRA_PROJECT_ID).orEmpty()
        val trackId = intent.getStringExtra(EXTRA_TRACK_ID).orEmpty()
        val loaded = if (projectId.isNotBlank()) app.openProjectInSession(projectId) else null
        if (loaded != null && trackId.isNotBlank()) {
            app.sessionState.selectTrack(trackId)
        }

        setContent {
            CrimsonVoiceTheme {
                val trackExists = loaded?.tracks?.any { it.trackId == trackId } == true
                if (projectId.isBlank() || loaded == null || !trackExists) {
                    MissingTrackFallback(
                        onBack = { finish() },
                    )
                } else {
                    PianoRollScreen(
                        app = app,
                        projectId = projectId,
                        trackId = trackId,
                        onBack = {
                            app.sessionState.saveActiveProjectIfDirty()
                            finish()
                        },
                    )
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        app.sessionState.saveActiveProjectIfDirty()
    }

    override fun onStop() {
        super.onStop()
        app.sessionState.saveActiveProjectIfDirty()
    }

    companion object {
        const val EXTRA_PROJECT_ID = "project_id"
        const val EXTRA_TRACK_ID = "track_id"

        fun createIntent(context: Context, projectId: String, trackId: String): Intent =
            Intent(context, PianoRollActivity::class.java).apply {
                putExtra(EXTRA_PROJECT_ID, projectId)
                putExtra(EXTRA_TRACK_ID, trackId)
            }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MissingTrackFallback(onBack: () -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Piano Roll") },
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
                Text("Track or project could not be resolved.", style = MaterialTheme.typography.titleMedium)
                Button(onClick = onBack) { Text("Back to Composer") }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PianoRollScreen(
    app: CrimsonVoiceApp,
    projectId: String,
    trackId: String,
    onBack: () -> Unit,
) {
    // Only score + transport flows are observed here; Piano Roll never reads or holds audio RAM buffers.
    val session = app.sessionState
    val project by session.activeProject.collectAsState()
    val transport by session.transport.collectAsState()
    val canUndo by session.canUndo.collectAsState()
    val canRedo by session.canRedo.collectAsState()
    val undoCount by session.undoCount.collectAsState()
    val redoCount by session.redoCount.collectAsState()
    val dirtySummary by session.lastDirtyNotificationSummary.collectAsState()

    val activeProject = project ?: return
    val track = activeProject.tracks.firstOrNull { it.trackId == trackId } ?: return

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var activeTool by remember { mutableStateOf(PianoRollTool.DRAW) }
    var activeCurveMode by remember { mutableStateOf(PitchCurveMode.S_CURVE) }
    var snapDivisor by remember { mutableIntStateOf(4) } // 1/4 beat = 16th note
    var dpPerBeat by remember { mutableFloatStateOf(72f) }
    var selectedNoteId by remember { mutableStateOf<String?>(null) }
    var showLyricDialog by remember { mutableStateOf(false) }

    val snapTicks = (activeProject.ppq.toLong() / snapDivisor.toLong()).coerceAtLeast(1L)
    val selectedNote = remember(track.notes, selectedNoteId) {
        track.notes.firstOrNull { it.id == selectedNoteId }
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
                            text = track.name,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = dirtySummary
                                ?: "${activeProject.projectName} • ${activeProject.tempoBpm.toInt()} BPM • ${activeProject.ppq} PPQ",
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
                        Text("Undo($undoCount)")
                    }
                    TextButton(
                        enabled = canRedo,
                        onClick = { session.redo() },
                    ) {
                        Text("Redo($redoCount)")
                    }
                    IconButton(onClick = { session.togglePlayPause() }) {
                        Icon(
                            Icons.Default.PlayArrow,
                            contentDescription = if (transport.isPlaying) "Pause" else "Play",
                            tint = if (transport.isPlaying) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                    IconButton(
                        onClick = {
                            if (session.saveActiveProject()) {
                                scope.launch {
                                    snackbarHostState.showSnackbar("Saved $projectId.vproj.json")
                                }
                            }
                        },
                    ) {
                        Icon(Icons.Default.Check, contentDescription = "Save")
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
            // Tool & grid bar
            Surface(color = MaterialTheme.colorScheme.surface) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PianoRollTool.entries.forEach { tool ->
                        FilterChip(
                            selected = activeTool == tool,
                            onClick = { activeTool = tool },
                            label = { Text(tool.label) },
                        )
                    }
                    listOf(2 to "1/2", 4 to "1/4", 8 to "1/8").forEach { (div, label) ->
                        FilterChip(
                            selected = snapDivisor == div,
                            onClick = { snapDivisor = div },
                            label = { Text("Snap $label") },
                        )
                    }
                    OutlinedButton(
                        onClick = { dpPerBeat = (dpPerBeat - 16f).coerceAtLeast(36f) },
                    ) {
                        Text("-")
                    }
                    OutlinedButton(
                        onClick = { dpPerBeat = (dpPerBeat + 16f).coerceAtMost(160f) },
                    ) {
                        Text("+")
                    }
                }
            }

            // Selected note score actions
            if (selectedNote != null) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Note ${formatMidiName(selectedNote.midiNote)} • '${selectedNote.lyric}'",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "Phonemes: [${selectedNote.phonemes.joinToString(" ")}] • ${selectedNote.durationTicks}t",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        OutlinedButton(onClick = { showLyricDialog = true }) {
                            Icon(Icons.Default.Edit, contentDescription = null)
                            Text(" Lyric/G2P")
                        }
                        TextButton(onClick = { session.triggerLiveNotePreview(trackId, selectedNote) }) {
                            Text("Preview")
                        }
                        IconButton(
                            onClick = {
                                val id = selectedNote.id
                                selectedNoteId = null
                                session.deleteNote(trackId, id)
                            },
                        ) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = "Delete Note",
                                tint = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }

            // Score-only Piano Roll Canvas
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                PianoRollCanvas(
                    notes = track.notes,
                    ppq = activeProject.ppq,
                    timeSignature = activeProject.timeSignature,
                    playheadTick = transport.playheadTick,
                    selectedNoteId = selectedNoteId,
                    activeTool = activeTool,
                    activeCurveMode = activeCurveMode,
                    snapTicks = snapTicks,
                    dpPerBeat = dpPerBeat,
                    onSelectNote = { selectedNoteId = it },
                    onAddNote = { created ->
                        session.addNote(trackId, created)
                    },
                    onUpdateNote = { updated ->
                        session.updateNote(trackId, updated, previewNote = true)
                    },
                    onDeleteNote = { noteId ->
                        session.deleteNote(trackId, noteId)
                    },
                    onUpdatePitchPoints = { noteId, points ->
                        session.updateNotePitchPoints(trackId, noteId, points)
                    },
                    onPreviewNote = { note ->
                        session.triggerLiveNotePreview(trackId, note)
                    },
                    onPreviewMidiKey = { midi ->
                        session.triggerMidiKeyPreview(trackId, midi)
                    },
                    onSeekTick = { tick ->
                        session.seekToTick(tick)
                    },
                )
            }

            // Pitch curve inspector when a note is selected (or Pitch tool is active)
            if (selectedNote != null && (activeTool == PianoRollTool.PITCH || selectedNote.pitchPoints.isNotEmpty())) {
                PitchInspectorBar(
                    selectedNote = selectedNote,
                    activeCurveMode = activeCurveMode,
                    onSelectCurveMode = { activeCurveMode = it },
                    onUpdatePitchPoints = { points ->
                        session.updateNotePitchPoints(trackId, selectedNote.id, points)
                    },
                )
            }
        }
    }

    if (showLyricDialog && selectedNote != null) {
        LyricG2pDialog(
            note = selectedNote,
            onPreview = { lyric, phonemes ->
                session.triggerLiveNotePreview(
                    trackId,
                    selectedNote.copy(lyric = lyric, phonemes = phonemes),
                )
            },
            onApply = { lyric, phonemes ->
                session.updateNote(
                    trackId = trackId,
                    updatedNote = selectedNote.copy(lyric = lyric, phonemes = phonemes),
                    previewNote = true,
                )
                showLyricDialog = false
            },
            onDismiss = { showLyricDialog = false },
        )
    }
}

private fun formatMidiName(midi: Int): String {
    val names = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
    val safe = midi.coerceIn(0, 127)
    val octave = (safe / 12) - 1
    return "${names[safe % 12]}$octave"
}
