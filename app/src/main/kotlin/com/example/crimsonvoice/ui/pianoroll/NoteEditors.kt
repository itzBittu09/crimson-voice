package com.example.crimsonvoice.ui.pianoroll

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.crimsonvoice.data.PitchCurveMode
import com.example.crimsonvoice.data.PitchPoint
import com.example.crimsonvoice.data.VocalNote
import com.example.crimsonvoice.score.SimpleG2pConverter
import kotlin.math.roundToInt

@Composable
fun LyricG2pDialog(
    note: VocalNote,
    onPreview: (lyric: String, phonemes: List<String>) -> Unit,
    onApply: (lyric: String, phonemes: List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    var lyric by remember(note.id) { mutableStateOf(note.lyric) }
    var manualOverride by remember(note.id) { mutableStateOf(note.phonemes.isNotEmpty()) }
    var phonemesText by remember(note.id) {
        val initial = if (note.phonemes.isNotEmpty()) {
            note.phonemes
        } else {
            SimpleG2pConverter.convertToPhonemes(note.lyric)
        }
        mutableStateOf(initial.joinToString(" "))
    }

    val resolvedPhonemes = remember(lyric, phonemesText, manualOverride) {
        if (manualOverride) {
            SimpleG2pConverter.parseManualPhonemes(phonemesText)
        } else {
            emptyList()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Lyric & G2P Phonemes") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = lyric,
                    onValueChange = { next ->
                        lyric = next
                        if (!manualOverride) {
                            phonemesText = SimpleG2pConverter.convertToPhonemes(next).joinToString(" ")
                        }
                    },
                    label = { Text("Lyric") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    listOf("a", "i", "u", "e", "o", "la").forEach { preset ->
                        FilterChip(
                            selected = lyric == preset,
                            onClick = {
                                lyric = preset
                                manualOverride = false
                                phonemesText = SimpleG2pConverter.convertToPhonemes(preset).joinToString(" ")
                            },
                            label = { Text(preset) },
                        )
                    }
                }

                OutlinedTextField(
                    value = phonemesText,
                    onValueChange = { next ->
                        manualOverride = true
                        phonemesText = next
                    },
                    label = { Text("Phonemes (space/comma separated)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = if (manualOverride) "Tokens: ${resolvedPhonemes.joinToString(", ")}" else "Auto (CMUdict / G2P)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = {
                            manualOverride = false
                            phonemesText = SimpleG2pConverter.convertToPhonemes(lyric).joinToString(" ")
                        },
                    ) {
                        Text("Auto G2P")
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    onClick = { onPreview(lyric.ifBlank { "a" }, resolvedPhonemes) },
                ) {
                    Text("Preview")
                }
                Button(
                    onClick = { onApply(lyric.ifBlank { "a" }, resolvedPhonemes) },
                ) {
                    Text("Apply")
                }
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
fun PitchInspectorBar(
    selectedNote: VocalNote,
    activeCurveMode: PitchCurveMode,
    onSelectCurveMode: (PitchCurveMode) -> Unit,
    onUpdatePitchPoints: (List<PitchPoint>) -> Unit,
) {
    var selectedPointIndex by remember(selectedNote.id, selectedNote.pitchPoints.size) {
        mutableStateOf((selectedNote.pitchPoints.size - 1).coerceAtLeast(0))
    }
    val points = selectedNote.pitchPoints
    val activePoint = points.getOrNull(selectedPointIndex)
    var sliderCents by remember(selectedNote.id, selectedPointIndex, activePoint?.offsetCents) {
        mutableFloatStateOf(activePoint?.offsetCents ?: 0f)
    }

    Surface(
        tonalElevation = 3.dp,
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "Pitch (${points.size} pt)",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                PitchCurveMode.entries.forEach { mode ->
                    FilterChip(
                        selected = activeCurveMode == mode,
                        onClick = {
                            onSelectCurveMode(mode)
                            if (activePoint != null) {
                                val next = points.toMutableList()
                                next[selectedPointIndex] = activePoint.copy(mode = mode)
                                onUpdatePitchPoints(next)
                            }
                        },
                        label = {
                            Text(
                                when (mode) {
                                    PitchCurveMode.LINEAR -> "Linear"
                                    PitchCurveMode.S_CURVE -> "S-Curve"
                                    PitchCurveMode.STEP -> "Step"
                                },
                            )
                        },
                    )
                }
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = {
                        val nextTick = if (points.isEmpty()) {
                            selectedNote.durationTicks / 2L
                        } else {
                            (points.last().tick + (selectedNote.durationTicks / 4L).coerceAtLeast(1L))
                                .coerceAtMost(selectedNote.durationTicks)
                        }
                        val next = (points + PitchPoint(nextTick, 0f, activeCurveMode))
                            .sortedBy { it.tick }
                        onUpdatePitchPoints(next)
                    },
                ) {
                    Text("+Pt")
                }
                if (points.isNotEmpty()) {
                    TextButton(
                        onClick = {
                            val next = points.toMutableList().apply { removeAt(selectedPointIndex) }
                            onUpdatePitchPoints(next)
                        },
                    ) {
                        Text("Del Pt")
                    }
                    TextButton(onClick = { onUpdatePitchPoints(emptyList()) }) {
                        Text("Clear")
                    }
                }
            }

            if (activePoint != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "+${activePoint.tick}t • ${sliderCents.roundToInt()}¢",
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.width(100.dp),
                    )
                    Slider(
                        value = sliderCents,
                        onValueChange = { sliderCents = it },
                        onValueChangeFinished = {
                            val next = points.toMutableList()
                            if (selectedPointIndex in next.indices) {
                                next[selectedPointIndex] = activePoint.copy(
                                    offsetCents = sliderCents.coerceIn(-1200f, 1200f),
                                )
                                onUpdatePitchPoints(next)
                            }
                        },
                        valueRange = -600f..600f,
                        modifier = Modifier.weight(1f),
                    )
                    if (points.size > 1) {
                        TextButton(
                            onClick = {
                                selectedPointIndex = (selectedPointIndex + 1) % points.size
                            },
                        ) {
                            Text("${selectedPointIndex + 1}/${points.size}")
                        }
                    }
                }
            } else {
                Text(
                    text = "Tap Pitch tool on the note or '+Pt' to draw pitch curves (offset in cents).",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
