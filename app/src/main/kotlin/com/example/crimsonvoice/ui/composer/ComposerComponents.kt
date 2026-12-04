package com.example.crimsonvoice.ui.composer

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.crimsonvoice.data.ImportedVoicebank
import com.example.crimsonvoice.data.TimeSignature
import com.example.crimsonvoice.data.VocalTrack
import com.example.crimsonvoice.state.TransportState
import kotlin.math.roundToInt

enum class VoicebankStatus {
    LINKED,
    BROKEN,
    UNASSIGNED,
}

@Composable
fun TrackChannelCard(
    track: VocalTrack,
    index: Int,
    isSelected: Boolean,
    voicebankStatus: VoicebankStatus,
    canDelete: Boolean,
    onSelect: () -> Unit,
    onOpenPianoRoll: () -> Unit,
    onChangeVoicebank: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    onVolumeChange: (Float) -> Unit,
    onPanChange: (Float) -> Unit,
    onToggleMute: () -> Unit,
    onToggleSolo: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect),
        border = if (isSelected) {
            BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
        } else {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f))
        },
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.30f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "${index + 1}. ${track.name}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${track.notes.size} note(s)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onRename) {
                    Icon(Icons.Default.Edit, contentDescription = "Rename Track")
                }
                if (canDelete) {
                    IconButton(onClick = onDelete) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = "Remove Track",
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                Button(onClick = onOpenPianoRoll) {
                    Text("Piano Roll")
                }
            }

            VoicebankStatusBadge(
                track = track,
                status = voicebankStatus,
                onClick = onChangeVoicebank,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                FilterChip(
                    selected = track.mute,
                    onClick = onToggleMute,
                    label = { Text("Mute") },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.errorContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                )
                FilterChip(
                    selected = track.solo,
                    onClick = onToggleSolo,
                    label = { Text("Solo") },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        selectedLabelColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    ),
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = "Vol ${(track.volume * 100).roundToInt()}% • Pan ${formatPan(track.pan)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Volume",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Slider(
                        value = track.volume,
                        onValueChange = onVolumeChange,
                        valueRange = 0f..1.5f,
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Pan",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Slider(
                        value = track.pan,
                        onValueChange = onPanChange,
                        valueRange = -1f..1f,
                    )
                }
            }
        }
    }
}

@Composable
fun VoicebankStatusBadge(
    track: VocalTrack,
    status: VoicebankStatus,
    onClick: () -> Unit,
) {
    val (label, containerColor, contentColor) = when (status) {
        VoicebankStatus.LINKED -> Triple(
            "Voicebank: ${track.voicebankLink?.displayName ?: "Linked"}",
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
        )
        VoicebankStatus.BROKEN -> Triple(
            "Missing Voicebank: ${track.voicebankLink?.displayName ?: "Unresolvable"} (Tap to Relink)",
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
        )
        VoicebankStatus.UNASSIGNED -> Triple(
            "No Voicebank Assigned (Tap to Select)",
            MaterialTheme.colorScheme.surface,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(8.dp),
        color = containerColor,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (status != VoicebankStatus.LINKED) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    tint = contentColor,
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun TransportControlBar(
    transport: TransportState,
    ppq: Int,
    tempoBpm: Double,
    timeSignature: TimeSignature,
    onTogglePlayPause: () -> Unit,
    onStop: () -> Unit,
    onToggleLoop: () -> Unit,
    onEditLoopRange: () -> Unit,
    onAddTrack: () -> Unit,
) {
    val positionText = remember(transport.playheadTick, ppq, timeSignature) {
        formatTickPosition(transport.playheadTick, ppq, timeSignature)
    }
    val loopRangeText = remember(transport.loopStartTick, transport.loopEndTick, ppq, timeSignature) {
        val barTicks = (ppq * timeSignature.numerator).coerceAtLeast(1)
        val startBar = (transport.loopStartTick / barTicks) + 1
        val endBar = ((transport.loopEndTick + barTicks - 1) / barTicks).coerceAtLeast(startBar)
        "Bars $startBar-$endBar"
    }

    Surface(
        tonalElevation = 4.dp,
        shadowElevation = 6.dp,
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = positionText,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "${tempoBpm.toInt()} BPM • ${timeSignature.numerator}/${timeSignature.denominator}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(onClick = onTogglePlayPause) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text(if (transport.isPlaying) "Pause" else "Play")
                }
                OutlinedButton(onClick = onStop) {
                    Text("Stop")
                }
                FilterChip(
                    selected = transport.loopEnabled,
                    onClick = onToggleLoop,
                    leadingIcon = {
                        Icon(Icons.Default.Refresh, contentDescription = null)
                    },
                    label = { Text(if (transport.loopEnabled) "Loop $loopRangeText" else "Loop") },
                )
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onEditLoopRange) {
                    Text("Range")
                }
                IconButton(onClick = onAddTrack) {
                    Icon(Icons.Default.Add, contentDescription = "Add Track")
                }
            }
        }
    }
}

@Composable
fun MissingVoicebankDialog(
    trackName: String,
    isBrokenLink: Boolean,
    missingName: String?,
    onSelectVoicebankAgain: () -> Unit,
    onSetVoicebankLater: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onSetVoicebankLater,
        title = {
            Text(if (isBrokenLink) "Missing Voicebank Link" else "Voicebank Not Set")
        },
        text = {
            Text(
                if (isBrokenLink) {
                    "Track '$trackName' references voicebank '${missingName ?: "Unknown"}', which could not be resolved in internal storage."
                } else {
                    "Track '$trackName' does not have a voicebank assigned yet. Select or import an UTAU voicebank now, or set one later."
                },
            )
        },
        confirmButton = {
            Button(onClick = onSelectVoicebankAgain) {
                Text("Select Voicebank Again")
            }
        },
        dismissButton = {
            TextButton(onClick = onSetVoicebankLater) {
                Text("Set Voicebank Later")
            }
        },
    )
}

@Composable
fun VoicebankPickerDialog(
    trackName: String,
    voicebanks: List<ImportedVoicebank>,
    isImporting: Boolean,
    onSelectVoicebank: (ImportedVoicebank) -> Unit,
    onImportFolder: () -> Unit,
    onClearVoicebank: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Voicebank for $trackName") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = onImportFolder,
                    enabled = !isImporting,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(if (isImporting) "Importing into filesDir/voicebanks..." else "Import Voicebank Folder")
                }

                if (voicebanks.isEmpty()) {
                    Text(
                        text = "No imported voicebanks found in internal storage yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 260.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(voicebanks, key = { it.voicebankId }) { vb ->
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onSelectVoicebank(vb) },
                                colors = CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                                ),
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Text(
                                        text = vb.displayName,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = "${vb.wavFileCount} .wav • ${if (vb.hasOtoIni) "oto.ini ready" else "no oto.ini"}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        },
        dismissButton = {
            TextButton(onClick = onClearVoicebank) {
                Text("Unassign")
            }
        },
    )
}

@Composable
fun TrackRenameDialog(
    initialName: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by remember(initialName) { mutableStateOf(initialName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Rename Track") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Track Name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = { onConfirm(name) }) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
fun LoopRangeDialog(
    ppq: Int,
    timeSignature: TimeSignature,
    currentStartTick: Long,
    currentEndTick: Long,
    onDismiss: () -> Unit,
    onConfirm: (startTick: Long, endTick: Long) -> Unit,
) {
    val barTicks = (ppq * timeSignature.numerator).coerceAtLeast(1).toLong()
    var startBarText by remember(currentStartTick) {
        mutableStateOf(((currentStartTick / barTicks) + 1L).toString())
    }
    var endBarText by remember(currentEndTick) {
        mutableStateOf((((currentEndTick + barTicks - 1L) / barTicks).coerceAtLeast(1L)).toString())
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Loop Range (Bars)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = startBarText,
                    onValueChange = { startBarText = it.filter { ch -> ch.isDigit() } },
                    label = { Text("Start Bar (1-based)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = endBarText,
                    onValueChange = { endBarText = it.filter { ch -> ch.isDigit() } },
                    label = { Text("End Bar (inclusive)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val startBar = (startBarText.toLongOrNull() ?: 1L).coerceAtLeast(1L)
                    val endBar = (endBarText.toLongOrNull() ?: startBar).coerceAtLeast(startBar)
                    onConfirm((startBar - 1L) * barTicks, endBar * barTicks)
                },
            ) {
                Text("Apply")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

private fun formatPan(pan: Float): String {
    val pct = (pan * 100f).roundToInt()
    return when {
        pct < -2 -> "L${-pct}"
        pct > 2 -> "R$pct"
        else -> "C"
    }
}

fun formatTickPosition(tick: Long, ppq: Int, timeSignature: TimeSignature): String {
    val safePpq = ppq.coerceAtLeast(1)
    val beatsPerBar = timeSignature.numerator.coerceAtLeast(1)
    val totalBeats = tick / safePpq
    val bar = (totalBeats / beatsPerBar) + 1
    val beat = (totalBeats % beatsPerBar) + 1
    val subTick = tick % safePpq
    return "Bar $bar • Beat $beat • +$subTick"
}
