package com.example.crimsonvoice

import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.crimsonvoice.data.AppSettings
import com.example.crimsonvoice.data.ImportedVoicebank
import com.example.crimsonvoice.ui.theme.CrimsonVoiceTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SettingsActivity : ComponentActivity() {
    private val app by lazy { application as CrimsonVoiceApp }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CrimsonVoiceTheme {
                SettingsScreen(
                    app = app,
                    onBack = { finish() },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun SettingsScreen(
    app: CrimsonVoiceApp,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val settings by app.settings.collectAsState()
    var voicebanks by remember { mutableStateOf(app.voicebankRepository.listVoicebanks()) }
    var bpmText by remember(settings.defaultBpm) { mutableStateOf(settings.defaultBpm.toInt().toString()) }
    var isImporting by remember { mutableStateOf(false) }

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        isImporting = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    app.voicebankRepository.importFromTreeUri(context.contentResolver, uri)
                }
            }
            isImporting = false
            voicebanks = app.voicebankRepository.listVoicebanks()
            result.onSuccess { imported ->
                snackbarHostState.showSnackbar(
                    "Imported '${imported.displayName}' (${imported.wavFileCount} .wav)"
                )
            }.onFailure { err ->
                snackbarHostState.showSnackbar("Import failed: ${err.message ?: "unknown error"}")
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings & Voicebanks", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                SectionCard(title = "Chunked RAM Cache & Buffers") {
                    ToggleRow(
                        title = "Use Multi-Chunk Buffer",
                        subtitle = "enable_use_multichunk_buffer (parallel multi-chunk rendering)",
                        checked = settings.enableUseMultichunkBuffer,
                        onCheckedChange = { checked ->
                            app.updateSettings { it.copy(enableUseMultichunkBuffer = checked) }
                        },
                    )
                    Spacer(Modifier.height(8.dp))
                    ToggleRow(
                        title = "Load Multi-Chunk Buffer",
                        subtitle = "enable_load_multichunk_buffer (batch chunk loading)",
                        checked = settings.enableLoadMultichunkBuffer,
                        onCheckedChange = { checked ->
                            app.updateSettings { it.copy(enableLoadMultichunkBuffer = checked) }
                        },
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = "Page-Aligned Chunk Size (4096-byte / 4 KB boundary)",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Spacer(Modifier.height(6.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        AppSettings.SUPPORTED_CHUNK_SIZES.forEach { sizeBytes ->
                            FilterChip(
                                selected = settings.chunkSizeBytes == sizeBytes,
                                onClick = {
                                    app.updateSettings { it.copy(chunkSizeBytes = sizeBytes) }
                                },
                                label = { Text("${sizeBytes / 1024} KB ($sizeBytes B)") },
                            )
                        }
                    }
                }
            }

            item {
                SectionCard(title = "Project Defaults") {
                    Text("Default PPQ (Ticks per Quarter Note)", style = MaterialTheme.typography.labelLarge)
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        AppSettings.SUPPORTED_PPQS.forEach { ppq ->
                            FilterChip(
                                selected = settings.defaultPpq == ppq,
                                onClick = { app.updateSettings { it.copy(defaultPpq = ppq) } },
                                label = { Text("$ppq PPQ") },
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        OutlinedTextField(
                            value = bpmText,
                            onValueChange = { value ->
                                bpmText = value.filter { it.isDigit() || it == '.' }
                                val parsed = bpmText.toDoubleOrNull()
                                if (parsed != null && parsed in 30.0..300.0) {
                                    app.updateSettings { it.copy(defaultBpm = parsed) }
                                }
                            },
                            label = { Text("Default Tempo (BPM)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "30–300 BPM",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            item {
                SectionCard(title = "Imported UTAU Voicebanks") {
                    Text(
                        text = "Voicebanks are copied into internal storage (filesDir/voicebanks/) so the Rust engine reads local oto.ini and .wav paths directly.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(10.dp))
                    Button(
                        enabled = !isImporting,
                        onClick = { folderPicker.launch(null) },
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null)
                        Text(if (isImporting) "  Importing..." else "  Import Voicebank Folder")
                    }
                    Spacer(Modifier.height(12.dp))
                    if (voicebanks.isEmpty()) {
                        Text(
                            text = "No voicebanks imported yet.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            voicebanks.forEach { vb ->
                                VoicebankRow(
                                    voicebank = vb,
                                    onDelete = {
                                        app.voicebankRepository.deleteVoicebank(vb.voicebankId)
                                        voicebanks = app.voicebankRepository.listVoicebanks()
                                    },
                                )
                            }
                        }
                    }
                }
            }

            item {
                SectionCard(title = "Audio Engine Info") {
                    val nativeLoaded = remember { isNativeEngineAvailable() }
                    InfoLine("Synthesis Mode", "G2P + UTAU oto.ini / Vocaloid DSP (No ML)")
                    InfoLine("Target ABI", Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a")
                    InfoLine("AAudio Stream", "Single Mixed Stream (LowLatency/Exclusive + Shared fallback)")
                    InfoLine("Chunk Alignment", "${settings.chunkSizeBytes} bytes (${AppSettings.PAGE_SIZE_BYTES}-byte pages)")
                    InfoLine("Dirty Re-synth Debounce", "500 ms")
                    InfoLine("RAM Undo / Redo", "50 score steps / 3+3 audio snapshots")
                    InfoLine(
                        "Native Library (libvocal_engine.so)",
                        if (nativeLoaded) "Loaded" else "Pending Phase 3 Rust build",
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun VoicebankRow(
    voicebank: ImportedVoicebank,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(voicebank.displayName, fontWeight = FontWeight.Medium)
            Text(
                text = "${if (voicebank.hasOtoIni) "oto.ini found" else "no oto.ini"} • ${voicebank.wavFileCount} .wav • ${voicebank.totalBytes / 1024} KB",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = onDelete) {
            Icon(Icons.Default.Delete, contentDescription = "Delete Voicebank")
        }
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.45f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(0.55f),
        )
    }
}

private fun isNativeEngineAvailable(): Boolean = runCatching {
    System.loadLibrary("vocal_engine")
    true
}.getOrDefault(false)
