package com.example.crimsonvoice.ui.pianoroll

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.crimsonvoice.data.PitchCurveMode
import com.example.crimsonvoice.data.PitchPoint
import com.example.crimsonvoice.data.TimeSignature
import com.example.crimsonvoice.data.VocalNote
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class PianoRollTool(val label: String) {
    EDIT("Select/Move"),
    DRAW("Draw"),
    PITCH("Pitch"),
    ERASE("Erase"),
}

private const val MIN_MIDI = 36 // C2
private const val MAX_MIDI = 84 // C6
private const val TOTAL_KEYS = MAX_MIDI - MIN_MIDI + 1

private val BlackKeyMod12 = setOf(1, 3, 6, 8, 10)
private val NoteNames = arrayOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")

private sealed interface ActiveDragState {
    data class Panning(val lastPos: Offset) : ActiveDragState
    data class ScrubbingRuler(val dummy: Boolean = true) : ActiveDragState
    data class MovingNote(
        val original: VocalNote,
        val grabTickOffset: Long,
        var draft: VocalNote,
        var lastPreviewMidi: Int,
    ) : ActiveDragState

    data class ResizingNote(
        val original: VocalNote,
        var draft: VocalNote,
    ) : ActiveDragState

    data class DrawingNote(
        val anchorTick: Long,
        var draft: VocalNote,
    ) : ActiveDragState

    data class EditingPitch(
        val note: VocalNote,
        val pointIndex: Int,
        var points: List<PitchPoint>,
    ) : ActiveDragState
}

/**
 * Pure score-only Piano Roll Canvas + pointerInput gesture editor.
 * Never holds or reads raw audio RAM buffers; communicates exclusively via score data and callbacks.
 */
@Composable
fun PianoRollCanvas(
    notes: List<VocalNote>,
    ppq: Int,
    timeSignature: TimeSignature,
    playheadTick: Long,
    selectedNoteId: String?,
    activeTool: PianoRollTool,
    activeCurveMode: PitchCurveMode,
    snapTicks: Long,
    dpPerBeat: Float,
    modifier: Modifier = Modifier,
    onSelectNote: (String?) -> Unit,
    onAddNote: (VocalNote) -> Unit,
    onUpdateNote: (VocalNote) -> Unit,
    onDeleteNote: (String) -> Unit,
    onUpdatePitchPoints: (noteId: String, List<PitchPoint>) -> Unit,
    onPreviewNote: (VocalNote) -> Unit,
    onPreviewMidiKey: (Int) -> Unit,
    onSeekTick: (Long) -> Unit,
) {
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()

    val keyWidthPx = with(density) { 54.dp.toPx() }
    val rulerHeightPx = with(density) { 30.dp.toPx() }
    val rowHeightPx = with(density) { 28.dp.toPx() }
    val resizeHandlePx = with(density) { 20.dp.toPx() }
    val pitchHitRadiusPx = with(density) { 22.dp.toPx() }
    val pxPerTick = with(density) { (dpPerBeat.dp.toPx()) / ppq.coerceAtLeast(96).toFloat() }

    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var scrollX by remember { mutableFloatStateOf(0f) }
    var scrollY by remember { mutableFloatStateOf(0f) }
    var initialScrollApplied by remember { mutableStateOf(false) }

    var activeDrag by remember { mutableStateOf<ActiveDragState?>(null) }

    LaunchedEffect(canvasSize) {
        if (!initialScrollApplied && canvasSize.height > 0) {
            // Center vertically around C4 (MIDI 60)
            val c4IndexFromTop = MAX_MIDI - 60
            val gridHeight = (canvasSize.height - rulerHeightPx).coerceAtLeast(1f)
            val maxScrollY = (TOTAL_KEYS * rowHeightPx - gridHeight).coerceAtLeast(0f)
            scrollY = (c4IndexFromTop * rowHeightPx - gridHeight * 0.45f).coerceIn(0f, maxScrollY)
            initialScrollApplied = true
        }
    }

    // Keep latest inputs accessible inside stable pointerInput(Unit)
    val latestNotes by rememberUpdatedState(notes)
    val latestSelectedId by rememberUpdatedState(selectedNoteId)
    val latestTool by rememberUpdatedState(activeTool)
    val latestCurveMode by rememberUpdatedState(activeCurveMode)
    val latestSnapTicks by rememberUpdatedState(snapTicks.coerceAtLeast(1L))
    val latestPxPerTick by rememberUpdatedState(pxPerTick)
    val latestPpq by rememberUpdatedState(ppq.coerceAtLeast(96))

    fun snapFloor(tick: Long): Long {
        val snap = latestSnapTicks
        return ((tick.coerceAtLeast(0L)) / snap) * snap
    }

    fun snapNearest(tick: Long): Long {
        val snap = latestSnapTicks
        return ((tick.coerceAtLeast(0L).toDouble() / snap).roundToLong()) * snap
    }

    fun yToMidi(y: Float): Int {
        val gridY = (y - rulerHeightPx + scrollY).coerceAtLeast(0f)
        val row = floor(gridY / rowHeightPx).toInt()
        return (MAX_MIDI - row).coerceIn(MIN_MIDI, MAX_MIDI)
    }

    fun midiToTopY(midi: Int): Float =
        rulerHeightPx + ((MAX_MIDI - midi) * rowHeightPx) - scrollY

    fun xToTick(x: Float): Long =
        ((x - keyWidthPx + scrollX) / latestPxPerTick).roundToLong().coerceAtLeast(0L)

    fun tickToX(tick: Long): Float =
        keyWidthPx + (tick * latestPxPerTick) - scrollX

    fun findNoteAt(x: Float, y: Float): VocalNote? {
        val current = latestNotes
        for (i in current.indices.reversed()) {
            val n = current[i]
            val left = tickToX(n.startTick)
            val width = (n.durationTicks * latestPxPerTick).coerceAtLeast(14f)
            val top = midiToTopY(n.midiNote)
            if (x in left..(left + width) && y in top..(top + rowHeightPx)) {
                return n
            }
        }
        return null
    }

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { canvasSize = it }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val downPos = down.position
                    val gridHeight = (size.height - rulerHeightPx).coerceAtLeast(1f)
                    val maxScrollY = (TOTAL_KEYS * rowHeightPx - gridHeight).coerceAtLeast(0f)

                    // 1. Top timeline ruler -> scrub playhead
                    if (downPos.y < rulerHeightPx && downPos.x >= keyWidthPx) {
                        onSeekTick(snapNearest(xToTick(downPos.x)))
                        activeDrag = ActiveDragState.ScrubbingRuler()
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            change.consume()
                            onSeekTick(snapNearest(xToTick(change.position.x)))
                        }
                        activeDrag = null
                        return@awaitEachGesture
                    }

                    // 2. Left piano keyboard -> preview MIDI key
                    if (downPos.x < keyWidthPx && downPos.y >= rulerHeightPx) {
                        val midi = yToMidi(downPos.y)
                        onPreviewMidiKey(midi)
                        var lastMidi = midi
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) break
                            change.consume()
                            val nextMidi = yToMidi(change.position.y)
                            if (nextMidi != lastMidi) {
                                lastMidi = nextMidi
                                onPreviewMidiKey(nextMidi)
                            }
                        }
                        return@awaitEachGesture
                    }

                    // 3. Grid interaction
                    if (downPos.x >= keyWidthPx && downPos.y >= rulerHeightPx) {
                        val tool = latestTool
                        when (tool) {
                            PianoRollTool.ERASE -> {
                                val hit = findNoteAt(downPos.x, downPos.y)
                                if (hit != null) {
                                    if (latestSelectedId == hit.id) onSelectNote(null)
                                    onDeleteNote(hit.id)
                                }
                                return@awaitEachGesture
                            }

                            PianoRollTool.DRAW -> {
                                val startTick = snapFloor(xToTick(downPos.x))
                                val midi = yToMidi(downPos.y)
                                val defaultDur = latestSnapTicks.coerceAtLeast(latestPpq / 2L)
                                val initialDraft = VocalNote(
                                    id = UUID.randomUUID().toString(),
                                    startTick = startTick,
                                    durationTicks = defaultDur,
                                    midiNote = midi,
                                    lyric = "a",
                                    phonemes = listOf("a"),
                                )
                                onPreviewMidiKey(midi)
                                val drag = ActiveDragState.DrawingNote(startTick, initialDraft)
                                activeDrag = drag

                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!change.pressed) break
                                    change.consume()
                                    val curTick = snapNearest(xToTick(change.position.x))
                                    val newEnd = curTick.coerceAtLeast(drag.anchorTick + latestSnapTicks)
                                    val newDur = (newEnd - drag.anchorTick).coerceAtLeast(latestSnapTicks)
                                    if (newDur != drag.draft.durationTicks) {
                                        drag.draft = drag.draft.copy(durationTicks = newDur)
                                        activeDrag = drag.copy(draft = drag.draft)
                                    }
                                }
                                onAddNote(drag.draft)
                                onSelectNote(drag.draft.id)
                                activeDrag = null
                                return@awaitEachGesture
                            }

                            PianoRollTool.PITCH -> {
                                val tickAtDown = xToTick(downPos.x)
                                val target = latestNotes.firstOrNull { it.id == latestSelectedId }
                                    ?.takeIf { tickAtDown in (it.startTick - latestPpq)..(it.startTick + it.durationTicks + latestPpq) }
                                    ?: latestNotes.firstOrNull { tickAtDown in it.startTick..(it.startTick + it.durationTicks) }

                                if (target == null) {
                                    // Pan if no note near finger
                                    var lastPos = downPos
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!change.pressed) break
                                        change.consume()
                                        val delta = change.position - lastPos
                                        lastPos = change.position
                                        scrollX = (scrollX - delta.x).coerceAtLeast(0f)
                                        scrollY = (scrollY - delta.y).coerceIn(0f, maxScrollY)
                                    }
                                    return@awaitEachGesture
                                }

                                onSelectNote(target.id)
                                val noteStartX = tickToX(target.startTick)
                                val noteCenterY = midiToTopY(target.midiNote) + rowHeightPx / 2f

                                // Check hit on existing point
                                val existingIdx = target.pitchPoints.indexOfFirst { pt ->
                                    val px = noteStartX + pt.tick * latestPxPerTick
                                    val py = noteCenterY - (pt.offsetCents / 100f) * rowHeightPx
                                    hypot(downPos.x - px, downPos.y - py) <= pitchHitRadiusPx
                                }

                                val initialPoints = target.pitchPoints.toMutableList()
                                val editIdx: Int
                                if (existingIdx >= 0) {
                                    editIdx = existingIdx
                                } else {
                                    val relTick = ((downPos.x - noteStartX) / latestPxPerTick)
                                        .roundToLong()
                                        .coerceIn(0L, target.durationTicks)
                                    val cents = (((noteCenterY - downPos.y) / rowHeightPx) * 100f)
                                        .coerceIn(-1200f, 1200f)
                                    initialPoints.add(PitchPoint(relTick, cents, latestCurveMode))
                                    val sorted = initialPoints.sortedBy { it.tick }
                                    editIdx = sorted.indexOfFirst { it.tick == relTick && it.offsetCents == cents }
                                        .coerceAtLeast(0)
                                    initialPoints.clear()
                                    initialPoints.addAll(sorted)
                                }

                                val editedPointRef = initialPoints[editIdx]
                                val drag = ActiveDragState.EditingPitch(target, editIdx, initialPoints)
                                activeDrag = drag

                                var currentPointIdx = editIdx
                                var currentTrackTarget = editedPointRef
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!change.pressed) break
                                    change.consume()
                                    val relTick = ((change.position.x - noteStartX) / latestPxPerTick)
                                        .roundToLong()
                                        .coerceIn(0L, target.durationTicks)
                                    val cents = (((noteCenterY - change.position.y) / rowHeightPx) * 100f)
                                        .coerceIn(-1200f, 1200f)
                                    currentTrackTarget = currentTrackTarget.copy(
                                        tick = relTick,
                                        offsetCents = cents,
                                    )
                                    val updatedList = drag.points.toMutableList().apply {
                                        this[currentPointIdx] = currentTrackTarget
                                    }.sortedBy { it.tick }
                                    currentPointIdx = updatedList.indexOfFirst { it === currentTrackTarget }
                                        .takeIf { it >= 0 }
                                        ?: updatedList.indexOf(currentTrackTarget).coerceAtLeast(0)
                                    drag.points = updatedList
                                    activeDrag = drag.copy(pointIndex = currentPointIdx, points = updatedList)
                                }
                                onUpdatePitchPoints(target.id, drag.points)
                                activeDrag = null
                                return@awaitEachGesture
                            }

                            PianoRollTool.EDIT -> {
                                val hit = findNoteAt(downPos.x, downPos.y)
                                if (hit == null) {
                                    onSelectNote(null)
                                    var lastPos = downPos
                                    activeDrag = ActiveDragState.Panning(downPos)
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!change.pressed) break
                                        change.consume()
                                        val delta = change.position - lastPos
                                        lastPos = change.position
                                        scrollX = (scrollX - delta.x).coerceAtLeast(0f)
                                        scrollY = (scrollY - delta.y).coerceIn(0f, maxScrollY)
                                    }
                                    activeDrag = null
                                    return@awaitEachGesture
                                }

                                onSelectNote(hit.id)
                                onPreviewNote(hit)
                                val noteLeft = tickToX(hit.startTick)
                                val noteWidth = (hit.durationTicks * latestPxPerTick).coerceAtLeast(14f)
                                val handleThreshold = minOf(resizeHandlePx, noteWidth * 0.35f)
                                val isResize = downPos.x >= (noteLeft + noteWidth - handleThreshold)

                                if (isResize) {
                                    val drag = ActiveDragState.ResizingNote(hit, hit)
                                    activeDrag = drag
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!change.pressed) break
                                        change.consume()
                                        val endTick = snapNearest(xToTick(change.position.x))
                                        val nextDur = (endTick - hit.startTick).coerceAtLeast(latestSnapTicks)
                                        if (nextDur != drag.draft.durationTicks) {
                                            drag.draft = drag.draft.copy(durationTicks = nextDur)
                                            activeDrag = drag.copy(draft = drag.draft)
                                        }
                                    }
                                    if (drag.draft != hit) {
                                        onUpdateNote(drag.draft)
                                    }
                                    activeDrag = null
                                } else {
                                    val grabOffset = (xToTick(downPos.x) - hit.startTick).coerceAtLeast(0L)
                                    val drag = ActiveDragState.MovingNote(hit, grabOffset, hit, hit.midiNote)
                                    activeDrag = drag
                                    while (true) {
                                        val event = awaitPointerEvent()
                                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                        if (!change.pressed) break
                                        change.consume()
                                        val rawStart = xToTick(change.position.x) - grabOffset
                                        val nextStart = snapNearest(rawStart)
                                        val nextMidi = yToMidi(change.position.y)
                                        if (nextMidi != drag.lastPreviewMidi) {
                                            drag.lastPreviewMidi = nextMidi
                                            onPreviewMidiKey(nextMidi)
                                        }
                                        if (nextStart != drag.draft.startTick || nextMidi != drag.draft.midiNote) {
                                            drag.draft = drag.draft.copy(startTick = nextStart, midiNote = nextMidi)
                                            activeDrag = drag.copy(draft = drag.draft)
                                        }
                                    }
                                    if (drag.draft != hit) {
                                        onUpdateNote(drag.draft)
                                    }
                                    activeDrag = null
                                }
                                return@awaitEachGesture
                            }
                        }
                    }
                }
            },
    ) {
        val totalWidth = size.width
        val totalHeight = size.height
        val safePpq = ppq.coerceAtLeast(96)
        val beatsPerBar = timeSignature.numerator.coerceAtLeast(1)

        // Background
        drawRect(color = Color(0xFF141016), size = size)

        // Build rendered notes list incorporating transient drag preview
        val currentDrag = activeDrag
        val renderedNotes = buildList {
            for (n in notes) {
                val overrideNote = when (currentDrag) {
                    is ActiveDragState.MovingNote ->
                        if (n.id == currentDrag.original.id) currentDrag.draft else n
                    is ActiveDragState.ResizingNote ->
                        if (n.id == currentDrag.original.id) currentDrag.draft else n
                    is ActiveDragState.EditingPitch ->
                        if (n.id == currentDrag.note.id) n.copy(pitchPoints = currentDrag.points) else n
                    else -> n
                }
                add(overrideNote)
            }
            if (currentDrag is ActiveDragState.DrawingNote) {
                add(currentDrag.draft)
            }
        }

        // 1. Grid area (clipped)
        clipRect(left = keyWidthPx, top = rulerHeightPx, right = totalWidth, bottom = totalHeight) {
            // Horizontal MIDI rows
            for (midi in MIN_MIDI..MAX_MIDI) {
                val topY = midiToTopY(midi)
                if (topY + rowHeightPx < rulerHeightPx || topY > totalHeight) continue
                val mod12 = midi % 12
                val isBlack = mod12 in BlackKeyMod12
                val rowColor = when {
                    mod12 == 0 -> Color(0xFF231D27)
                    isBlack -> Color(0xFF151118)
                    else -> Color(0xFF1C1720)
                }
                drawRect(
                    color = rowColor,
                    topLeft = Offset(keyWidthPx, topY),
                    size = Size(totalWidth - keyWidthPx, rowHeightPx),
                )
                drawLine(
                    color = Color(0xFF2E2633),
                    start = Offset(keyWidthPx, topY + rowHeightPx),
                    end = Offset(totalWidth, topY + rowHeightPx),
                    strokeWidth = 1f,
                )
            }

            // Vertical beat / snap lines
            val visibleStartTick = xToTick(keyWidthPx).coerceAtLeast(0L)
            val visibleEndTick = xToTick(totalWidth) + safePpq
            val step = snapTicks.coerceAtLeast(1L)
            var tick = (visibleStartTick / step) * step
            while (tick <= visibleEndTick) {
                val x = tickToX(tick)
                if (x >= keyWidthPx && x <= totalWidth) {
                    val isBar = (tick % (safePpq.toLong() * beatsPerBar)) == 0L
                    val isBeat = (tick % safePpq.toLong()) == 0L
                    drawLine(
                        color = when {
                            isBar -> Color(0xFF5D4D62)
                            isBeat -> Color(0xFF3C3141)
                            else -> Color(0xFF261F2A)
                        },
                        start = Offset(x, rulerHeightPx),
                        end = Offset(x, totalHeight),
                        strokeWidth = if (isBar) 2f else 1f,
                    )
                }
                tick += step
            }

            // Notes + pitch curves
            for (note in renderedNotes) {
                val left = tickToX(note.startTick)
                val width = (note.durationTicks * pxPerTick).coerceAtLeast(14f)
                val top = midiToTopY(note.midiNote) + 1.5f
                val height = (rowHeightPx - 3f).coerceAtLeast(8f)
                if (left + width < keyWidthPx || left > totalWidth || top + height < rulerHeightPx || top > totalHeight) {
                    continue
                }

                val isSelected = note.id == selectedNoteId ||
                    (currentDrag is ActiveDragState.DrawingNote && note.id == currentDrag.draft.id)
                val noteFill = if (isSelected) Color(0xFFE53935) else Color(0xFF9C2736)
                val noteBorder = if (isSelected) Color(0xFFFFD54F) else Color(0xFFFF8A80)

                drawRoundRect(
                    color = noteFill,
                    topLeft = Offset(left, top),
                    size = Size(width, height),
                    cornerRadius = CornerRadius(6f, 6f),
                )
                drawRoundRect(
                    color = noteBorder,
                    topLeft = Offset(left, top),
                    size = Size(width, height),
                    cornerRadius = CornerRadius(6f, 6f),
                    style = Stroke(width = if (isSelected) 2.5f else 1.2f),
                )

                // Resize handle accent on right edge
                if (width > 20f) {
                    val handleWidth = minOf(10f, width * 0.25f)
                    drawRect(
                        color = noteBorder.copy(alpha = 0.45f),
                        topLeft = Offset(left + width - handleWidth, top + 2f),
                        size = Size(handleWidth - 1.5f, height - 4f),
                    )
                }

                // Lyric label inside note
                if (width > 22f) {
                    val label = if (width > 95f && note.phonemes.isNotEmpty()) {
                        "${note.lyric} [${note.phonemes.joinToString("")}]"
                    } else {
                        note.lyric
                    }
                    val layout = textMeasurer.measure(
                        text = label,
                        style = TextStyle(
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                    )
                    clipRect(left + 4f, top, left + width - 6f, top + height) {
                        drawText(
                            textLayoutResult = layout,
                            topLeft = Offset(left + 5f, top + ((height - layout.size.height) / 2f).coerceAtLeast(0f)),
                        )
                    }
                }

                // Pitch curve overlay
                val centerY = top + height / 2f
                if (note.pitchPoints.isNotEmpty()) {
                    val sortedPts = note.pitchPoints.sortedBy { it.tick }
                    val path = Path()
                    val first = sortedPts.first()
                    val startX = left
                    if (first.tick > 0L) {
                        path.moveTo(startX, centerY)
                        appendCurveSegment(
                            path = path,
                            x0 = startX,
                            y0 = centerY,
                            x1 = left + first.tick * pxPerTick,
                            y1 = centerY - (first.offsetCents / 100f) * rowHeightPx,
                            mode = first.mode,
                        )
                    } else {
                        path.moveTo(
                            left + first.tick * pxPerTick,
                            centerY - (first.offsetCents / 100f) * rowHeightPx,
                        )
                    }

                    for (i in 1 until sortedPts.size) {
                        val prev = sortedPts[i - 1]
                        val curr = sortedPts[i]
                        appendCurveSegment(
                            path = path,
                            x0 = left + prev.tick * pxPerTick,
                            y0 = centerY - (prev.offsetCents / 100f) * rowHeightPx,
                            x1 = left + curr.tick * pxPerTick,
                            y1 = centerY - (curr.offsetCents / 100f) * rowHeightPx,
                            mode = curr.mode,
                        )
                    }

                    val last = sortedPts.last()
                    if (last.tick < note.durationTicks) {
                        val lastY = centerY - (last.offsetCents / 100f) * rowHeightPx
                        path.lineTo(left + width, lastY)
                    }

                    drawPath(
                        path = path,
                        color = Color(0xFFFFEB3B),
                        style = Stroke(width = if (isSelected) 3f else 2f),
                    )

                    sortedPts.forEach { pt ->
                        val px = left + pt.tick * pxPerTick
                        val py = centerY - (pt.offsetCents / 100f) * rowHeightPx
                        drawCircle(
                            color = if (isSelected) Color(0xFFFFEB3B) else Color(0xFFFFF59D),
                            radius = if (isSelected) 6f else 4f,
                            center = Offset(px, py),
                        )
                    }
                }
            }

            // Playhead vertical line
            val playheadX = tickToX(playheadTick)
            if (playheadX in keyWidthPx..totalWidth) {
                drawLine(
                    color = Color(0xFF4FC3F7),
                    start = Offset(playheadX, rulerHeightPx),
                    end = Offset(playheadX, totalHeight),
                    strokeWidth = 2.5f,
                )
            }
        }

        // 2. Left piano keyboard ruler
        clipRect(left = 0f, top = rulerHeightPx, right = keyWidthPx, bottom = totalHeight) {
            for (midi in MIN_MIDI..MAX_MIDI) {
                val topY = midiToTopY(midi)
                if (topY + rowHeightPx < rulerHeightPx || topY > totalHeight) continue
                val mod12 = midi % 12
                val isBlack = mod12 in BlackKeyMod12
                drawRect(
                    color = if (isBlack) Color(0xFF201B24) else Color(0xFFEBE4EB),
                    topLeft = Offset(0f, topY),
                    size = Size(keyWidthPx, rowHeightPx - 1f),
                )
                drawLine(
                    color = Color(0xFF473B46),
                    start = Offset(0f, topY + rowHeightPx),
                    end = Offset(keyWidthPx, topY + rowHeightPx),
                    strokeWidth = 1f,
                )
                if (mod12 == 0) {
                    val octave = (midi / 12) - 1
                    val label = "${NoteNames[mod12]}$octave"
                    val layout = textMeasurer.measure(
                        text = label,
                        style = TextStyle(
                            color = Color(0xFF1A141C),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                    drawText(
                        textLayoutResult = layout,
                        topLeft = Offset(6f, topY + ((rowHeightPx - layout.size.height) / 2f).coerceAtLeast(0f)),
                    )
                }
            }
        }

        // 3. Top bar/beat timeline ruler
        clipRect(left = keyWidthPx, top = 0f, right = totalWidth, bottom = rulerHeightPx) {
            drawRect(
                color = Color(0xFF221C25),
                topLeft = Offset(keyWidthPx, 0f),
                size = Size(totalWidth - keyWidthPx, rulerHeightPx),
            )
            val barTicks = safePpq.toLong() * beatsPerBar
            val firstBar = (xToTick(keyWidthPx) / barTicks).coerceAtLeast(0L)
            val lastBar = (xToTick(totalWidth) / barTicks) + 1L
            for (bar in firstBar..lastBar) {
                val bx = tickToX(bar * barTicks)
                drawLine(
                    color = Color(0xFF7B6B80),
                    start = Offset(bx, 0f),
                    end = Offset(bx, rulerHeightPx),
                    strokeWidth = 1.5f,
                )
                val layout = textMeasurer.measure(
                    text = "${bar + 1}",
                    style = TextStyle(
                        color = Color(0xFFF3ECEF),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                )
                drawText(
                    textLayoutResult = layout,
                    topLeft = Offset(bx + 4f, 6f),
                )
            }
            val playheadX = tickToX(playheadTick)
            if (playheadX in keyWidthPx..totalWidth) {
                val marker = Path().apply {
                    moveTo(playheadX - 8f, 0f)
                    lineTo(playheadX + 8f, 0f)
                    lineTo(playheadX, rulerHeightPx - 2f)
                    close()
                }
                drawPath(path = marker, color = Color(0xFF4FC3F7))
            }
        }

        // 4. Top-left corner cap
        drawRect(
            color = Color(0xFF1B161C),
            topLeft = Offset.Zero,
            size = Size(keyWidthPx, rulerHeightPx),
        )
        drawLine(
            color = Color(0xFF473B46),
            start = Offset(keyWidthPx, 0f),
            end = Offset(keyWidthPx, totalHeight),
            strokeWidth = 1.5f,
        )
        drawLine(
            color = Color(0xFF473B46),
            start = Offset(0f, rulerHeightPx),
            end = Offset(totalWidth, rulerHeightPx),
            strokeWidth = 1.5f,
        )
    }
}

private fun appendCurveSegment(
    path: Path,
    x0: Float,
    y0: Float,
    x1: Float,
    y1: Float,
    mode: PitchCurveMode,
) {
    when (mode) {
        PitchCurveMode.LINEAR -> {
            path.lineTo(x1, y1)
        }
        PitchCurveMode.STEP -> {
            path.lineTo(x1, y0)
            path.lineTo(x1, y1)
        }
        PitchCurveMode.S_CURVE -> {
            val steps = 8
            val dx = x1 - x0
            if (abs(dx) < 2f) {
                path.lineTo(x1, y1)
                return
            }
            for (i in 1..steps) {
                val t = i.toFloat() / steps
                val s = (1.0 - cos(t * PI)).toFloat() * 0.5f
                path.lineTo(x0 + dx * t, y0 + (y1 - y0) * s)
            }
        }
    }
}
