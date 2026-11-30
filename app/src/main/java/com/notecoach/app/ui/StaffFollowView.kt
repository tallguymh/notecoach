package com.notecoach.app.ui

import android.graphics.Paint
import android.graphics.Typeface
import android.text.TextPaint
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.notecoach.shared.model.NoteEvent
import com.notecoach.shared.model.Pitch
import com.notecoach.shared.model.Verdict
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

private val VerdictGreen = Color(0xFF4ADE80)
private val VerdictRed = Color(0xFFFF6B6B)
private val VerdictOrange = Color(0xFFFFA94D)
private val VerdictAmber = Color(0xFFFFD43B)
private val VerdictGray = Color(0xFF8A93A8)

internal fun verdictColor(v: Verdict): Color = when (v) {
    Verdict.CORRECT -> VerdictGreen
    Verdict.WRONG_NOTE -> VerdictRed
    Verdict.WRONG_OCTAVE -> VerdictOrange
    Verdict.EXTRA -> VerdictAmber
    Verdict.MISSED -> VerdictGray
}

/**
 * Semitone offsets from C inside one octave, in staff-step terms: every letter
 * name is one staff step, sharps sit on the step of their natural neighbour.
 */
private val STEP_OF_PC = intArrayOf(0, 0, 1, 1, 2, 3, 3, 4, 4, 5, 5, 6)

/** Diatonic staff step where middle C (MIDI 60) is 0. One step = one line or space. */
internal fun staffStep(midi: Int): Int {
    val pc = ((midi % 12) + 12) % 12
    return (midi / 12 - 5) * 7 + STEP_OF_PC[pc]
}

// Grand-staff geometry, in staff steps relative to middle C = 0.
private const val SPLIT_MIDI = 60
private const val TREBLE_BOTTOM_STEP = 2 // E4
private const val BASS_BOTTOM_STEP = -10 // G2
private const val STAFF_SPAN_STEPS = 8 // bottom .. top line of one staff
private const val STAFF_GAP_STEPS = 7 // space between the two staves

private fun isTrebleMidi(midi: Int): Boolean = midi >= SPLIT_MIDI

/**
 * A scrolling, MuseScore-style **grand staff** that follows the session playhead.
 *
 * Both hands are always drawn: notes at or above middle C go on the treble
 * staff, everything below on the bass staff, each seated in standard position
 * (E4 bottom line up top, G2 bottom line below). Grading may follow only the
 * melody line, but the display never loses the left hand.
 *
 * The score moves under a fixed anchor instead of the note index jumping on
 * screen: the bar being played stays in view, notes already judged keep the
 * colour of their verdict, and the note the follower expects next is highlighted
 * on its own staff — so the screen tracks the performance rather than asking
 * the player to read a cue card.
 *
 * Real clefs are drawn in the gutter (canvas geometry, no glyph font), and
 * each notehead also carries its letter — forgiving for a beginner and
 * unambiguous about which staff is in use.
 */
@Composable
fun StaffFollowView(
    notes: List<NoteEvent>,
    bpm: Int,
    timeMs: Long,
    expectedNote: NoteEvent?,
    verdictFor: Map<NoteEvent, Verdict>,
    modifier: Modifier = Modifier,
    height: Dp = 260.dp,
    background: Color = MaterialTheme.colorScheme.surface,
    beatsPerBar: Int = 4,
    beatUnit: Int = 4,
) {
    if (notes.isEmpty()) {
        Box(modifier.fillMaxWidth().height(height), contentAlignment = Alignment.Center) {
            Text(
                "No notes yet — open the editor to add them.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    val density = LocalDensity.current
    val gutterPx = with(density) { 46.dp.toPx() }
    val clefCx = with(density) { 14.dp.toPx() }
    val beatPx = with(density) { 64.dp.toPx() }
    val stepPx = with(density) { 6.5.dp.toPx() }
    val cornerPx = with(density) { 14.dp.toPx() }
    val lineW = with(density) { 1.dp.toPx() }

    val beatMs = 60_000.0 / bpm.coerceAtLeast(20)
    val pxPerMs = (beatPx / beatMs).toFloat()
    // The bar carries `beatsPerBar` beats of the beat unit. When the unit is
    // not a quarter, a bar is longer/shorter in quarter-note beats.
    val beatsPerBarSafe = beatsPerBar.coerceIn(1, 32)
    val barBeats = beatsPerBarSafe * 4.0 / beatUnit.coerceIn(1, 32)
    val barMs = barBeats * beatMs

    val endMs = remember(notes, beatMs) {
        notes.maxOf { it.startMs + it.durationMs } + 4 * beatMs
    }
    val scoreWidth = (endMs * pxPerMs).toFloat()

    val onSurface = MaterialTheme.colorScheme.onSurface
    val accent = MaterialTheme.colorScheme.primary
    val lineColor = onSurface.copy(alpha = 0.7f)
    val neutralNote = onSurface.copy(alpha = 0.88f)
    val muted = onSurface.copy(alpha = 0.5f)

    // Score glyphs are drawn thousands of times a session; measuring Compose
    // text every frame would cost far more than a reused native paint.
    val scorePaint = remember {
        TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
    }

    BoxWithConstraints(modifier.fillMaxWidth().height(height)) {
        val viewW = constraints.maxWidth.toFloat()
        val viewH = constraints.maxHeight.toFloat()
        val viewportW = (viewW - gutterPx).coerceAtLeast(1f)
        // Keep the playhead a little way in from the left edge: enough context
        // behind to see what just happened, most of the screen ahead to read on.
        val anchorOffset = gutterPx + viewportW * 0.28f
        val desired = timeMs * pxPerMs - (anchorOffset - gutterPx)
        val maxScroll = max(0f, scoreWidth - viewportW)
        val scroll by animateFloatAsState(
            targetValue = desired.coerceIn(0f, maxScroll),
            animationSpec = tween(240, easing = LinearEasing),
            label = "staffFollow",
        )

        Canvas(Modifier.fillMaxSize()) {
            // Centre the two-staff rig vertically: treble (8 steps) + gap (7) + bass (8).
            val rigSteps = (STAFF_SPAN_STEPS + STAFF_GAP_STEPS + STAFF_SPAN_STEPS).toFloat()
            val rigTop = ((viewH - rigSteps * stepPx) / 2f).coerceAtLeast(2f * stepPx)

            val trebleTopY = rigTop
            val trebleBottomY = rigTop + STAFF_SPAN_STEPS * stepPx
            val bassTopY = trebleBottomY + STAFF_GAP_STEPS * stepPx
            val bassBottomY = bassTopY + STAFF_SPAN_STEPS * stepPx
            val trebleMiddleY = trebleBottomY - (STAFF_SPAN_STEPS / 2f) * stepPx
            val bassMiddleY = bassBottomY - (STAFF_SPAN_STEPS / 2f) * stepPx

            fun yOf(step: Int, treble: Boolean): Float =
                if (treble) trebleMiddleY - (step - 6) * stepPx else bassMiddleY - (step + 6) * stepPx

            fun xOf(tMs: Double): Float = gutterPx + (tMs * pxPerMs).toFloat() - scroll
            fun baselineFor(cy: Float): Float = cy - (scorePaint.ascent() + scorePaint.descent()) / 2f

            val noteW = 1.8f * stepPx
            val noteH = 1.95f * stepPx

            drawRoundRect(
                color = background,
                topLeft = Offset.Zero,
                size = Size(viewW, viewH),
                cornerRadius = CornerRadius(cornerPx),
            )

            // Staff lines run edge to end; the score scrolls behind the gutter.
            for (i in 0..4) {
                val yT = trebleBottomY - (8 - i * 2) * stepPx
                val yB = bassBottomY - (8 - i * 2) * stepPx
                drawLine(lineColor, Offset(0f, yT), Offset(viewW, yT), strokeWidth = lineW)
                drawLine(lineColor, Offset(0f, yB), Offset(viewW, yB), strokeWidth = lineW)
            }

            // Clefs, drawn with canvas geometry (no glyph font to depend on):
            // a stylised G-clef wrapping the G line, and the bass clef's dot,
            // comma and two dots on the F line.
            val sp = stepPx
            val clefInk = onSurface.copy(alpha = 0.85f)
            val yG = trebleMiddleY + 2f * stepPx // the G4 line
            val gClefLower = Path().apply {
                moveTo(clefCx + 1.6f * sp, yG + 4.2f * sp)                       // tail tip below the staff
                cubicTo(clefCx + 0.2f * sp, yG + 4.6f * sp, clefCx - 1.2f * sp, yG + 3.4f * sp, clefCx - 1.2f * sp, yG + 2.2f * sp)
                cubicTo(clefCx - 1.2f * sp, yG + 0.6f * sp, clefCx + 1.4f * sp, yG + 0.2f * sp, clefCx + 1.4f * sp, yG - 1.6f * sp)
                cubicTo(clefCx + 1.4f * sp, yG - 3.4f * sp, clefCx - 1.6f * sp, yG - 2.2f * sp, clefCx - 1.6f * sp, yG - 0.2f * sp)
                cubicTo(clefCx - 1.6f * sp, yG + 1.4f * sp, clefCx + 0.4f * sp, yG + 1.7f * sp, clefCx + 1.1f * sp, yG + 0.9f * sp)
            }
            val gClefUpper = Path().apply {
                moveTo(clefCx - 1.6f * sp, yG - 0.2f * sp)
                cubicTo(clefCx - 2.0f * sp, yG - 2.6f * sp, clefCx + 0.6f * sp, yG - 4.0f * sp, clefCx + 0.8f * sp, yG - 6.4f * sp)
                cubicTo(clefCx + 1.0f * sp, yG - 8.2f * sp, clefCx - 0.6f * sp, yG - 8.4f * sp, clefCx - 0.8f * sp, yG - 6.6f * sp)
            }
            drawPath(
                gClefLower, clefInk,
                style = Stroke(width = 0.95f * stepPx, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
            drawPath(
                gClefUpper, clefInk,
                style = Stroke(width = 0.95f * stepPx, cap = StrokeCap.Round, join = StrokeJoin.Round),
            )
            drawCircle(clefInk, radius = 0.75f * stepPx, center = Offset(clefCx + 1.1f * sp, yG + 0.9f * sp))

            val yF = bassTopY + 2f * stepPx // the F3 line
            drawOval(clefInk, topLeft = Offset(clefCx - 1.4f * sp, yF + 0.2f * sp), size = Size(3.6f * sp, 4.4f * sp))
            drawOval(background, topLeft = Offset(clefCx - 2.0f * sp, yF - 1.6f * sp), size = Size(3.8f * sp, 4.4f * sp))
            drawCircle(clefInk, radius = 1.05f * stepPx, center = Offset(clefCx, yF))
            drawCircle(clefInk, radius = 0.42f * stepPx, center = Offset(clefCx + 2.6f * sp, yF - 1.0f * sp))
            drawCircle(clefInk, radius = 0.42f * stepPx, center = Offset(clefCx + 2.6f * sp, yF + 1.0f * sp))

            clipRect(left = gutterPx, top = 0f, right = viewW, bottom = viewH) {
                // Beat grid, barlines and measure numbers, spanning both staves
                // as on a normal piano score.
                val tMin = max(0.0, (scroll / pxPerMs).toDouble())
                val tMax = (scroll + viewportW) / pxPerMs
                scorePaint.textSize = 1.35f * stepPx
                val firstBeat = floor(tMin / beatMs).toInt().coerceAtLeast(0)
                val lastBeat = ceil(tMax / beatMs).toInt()
                for (b in firstBeat..lastBeat) {
                    val x = xOf(b * beatMs)
                    if (x < gutterPx - 2f || x > viewW + 2f) continue
                    drawLine(
                        color = lineColor.copy(alpha = 0.3f),
                        start = Offset(x, trebleTopY),
                        end = Offset(x, bassBottomY),
                        strokeWidth = lineW * 0.6f,
                    )
                }
                // Barlines and measure numbers, spaced by the actual meter
                // (barMs), so a 3/4 or 5/4 song no longer gets 4-beat bars.
                val firstBar = floor(tMin / barMs).toInt().coerceAtLeast(0)
                val lastBar = ceil(tMax / barMs).toInt()
                for (m in firstBar..lastBar) {
                    val x = xOf(m * barMs)
                    if (x < gutterPx - 2f || x > viewW + 2f) continue
                    drawLine(
                        color = lineColor,
                        start = Offset(x, trebleTopY),
                        end = Offset(x, bassBottomY),
                        strokeWidth = lineW * 1.4f,
                    )
                    scorePaint.color = muted.toArgb()
                    drawContext.canvas.nativeCanvas.drawText(
                        "${m + 1}", x + 0.7f * stepPx, trebleTopY - 0.4f * stepPx, scorePaint,
                    )
                }

                // Highlight the note the follower is waiting for, on its own staff.
                if (expectedNote != null) {
                    val treble = isTrebleMidi(expectedNote.midi)
                    val topY = if (treble) trebleTopY else bassTopY
                    val bottomY = if (treble) trebleBottomY else bassBottomY
                    val x = xOf(expectedNote.startMs)
                    val w = max((expectedNote.durationMs * pxPerMs).toFloat(), noteW * 2.2f)
                    drawRoundRect(
                        color = accent.copy(alpha = 0.16f),
                        topLeft = Offset(x - noteW * 0.9f, topY - noteH),
                        size = Size(w + noteW * 1.8f, (bottomY - topY) + noteH * 2f),
                        cornerRadius = CornerRadius(noteH * 0.5f),
                    )
                }

                // The notes themselves.
                for (note in notes) {
                    val x = xOf(note.startMs)
                    if (x < gutterPx - noteW * 4f || x > viewW + noteW * 4f) continue
                    val treble = isTrebleMidi(note.midi)
                    val step = staffStep(note.midi)
                    val y = yOf(step, treble)
                    val bottomLine = if (treble) TREBLE_BOTTOM_STEP else BASS_BOTTOM_STEP
                    val topLine = bottomLine + STAFF_SPAN_STEPS
                    val middleStep = bottomLine + STAFF_SPAN_STEPS / 2
                    val verdict = verdictFor[note]
                    val isCurrent = note == expectedNote
                    val color = when {
                        verdict != null -> verdictColor(verdict)
                        isCurrent -> accent
                        else -> neutralNote
                    }

                    // Ledger lines: every line position between the note and the
                    // staff, including the one it may be sitting on.
                    if (step < bottomLine) {
                        var l = bottomLine - 2
                        while (l >= step) {
                            drawLine(lineColor, Offset(x - noteW * 0.95f, yOf(l, treble)), Offset(x + noteW * 0.95f, yOf(l, treble)), strokeWidth = lineW * 1.2f)
                            l -= 2
                        }
                    } else if (step > topLine) {
                        var l = topLine + 2
                        while (l <= step) {
                            drawLine(lineColor, Offset(x - noteW * 0.95f, yOf(l, treble)), Offset(x + noteW * 0.95f, yOf(l, treble)), strokeWidth = lineW * 1.2f)
                            l += 2
                        }
                    }

                    val stemUp = step <= middleStep
                    val sx = if (stemUp) x + noteW / 2f - lineW * 0.5f else x - noteW / 2f + lineW * 0.5f
                    drawLine(
                        color = color,
                        start = Offset(sx, y),
                        end = Offset(sx, if (stemUp) y - 6f * stepPx else y + 6f * stepPx),
                        strokeWidth = lineW * 1.3f,
                        cap = StrokeCap.Butt,
                    )

                    // Longer values are drawn open, as in normal engraving.
                    val hollow = note.durationMs >= beatMs * 1.8
                    val headTopLeft = Offset(x - noteW / 2f, y - noteH / 2f)
                    val headSize = Size(noteW, noteH)
                    rotate(degrees = -18f, pivot = Offset(x, y)) {
                        if (hollow) {
                            drawOval(background, headTopLeft, headSize)
                            drawOval(color, headTopLeft, headSize, style = Stroke(lineW * 1.4f))
                        } else {
                            drawOval(color, headTopLeft, headSize)
                        }
                    }

                    val label = Pitch.noteName(note.midi).dropLastWhile { it.isDigit() }
                    scorePaint.textSize = if (label.length > 1) 1.15f * stepPx else 1.35f * stepPx
                    val ink = when {
                        hollow -> if (background.luminance() > 0.55f) Color(0xFF1B1F27) else Color.White
                        color.luminance() > 0.55f -> Color(0xFF1B1F27)
                        else -> Color.White
                    }
                    scorePaint.color = ink.toArgb()
                    drawContext.canvas.nativeCanvas.drawText(label, x, baselineFor(y), scorePaint)
                }

                // Playhead, crossing both staves.
                val phX = xOf(timeMs.toDouble())
                if (phX >= gutterPx - 2f && phX <= viewW + 2f) {
                    val phTop = trebleTopY - noteH * 1.4f
                    drawLine(
                        color = accent,
                        start = Offset(phX, phTop),
                        end = Offset(phX, bassBottomY + noteH * 1.4f),
                        strokeWidth = lineW * 1.6f,
                        cap = StrokeCap.Round,
                    )
                    drawCircle(accent, radius = lineW * 2.4f, center = Offset(phX, phTop))
                }
            }

            // Fixed gutter: time signature over each staff, plus the divider that
            // separates the gutter from the scrolling score.
            val dividerTop = trebleTopY - noteH * 1.4f
            val dividerBottom = bassBottomY + noteH * 1.4f
            drawLine(
                color = lineColor.copy(alpha = 0.45f),
                start = Offset(gutterPx, dividerTop),
                end = Offset(gutterPx, dividerBottom),
                strokeWidth = lineW,
            )
            scorePaint.textSize = 4.4f * stepPx
            scorePaint.color = onSurface.toArgb()
            val gutterCx = gutterPx * 0.76f
            for (centerY in listOf(trebleMiddleY, bassMiddleY)) {
                drawContext.canvas.nativeCanvas.drawText(
                    "$beatsPerBarSafe", gutterCx, baselineFor(centerY - 2f * stepPx), scorePaint,
                )
                drawContext.canvas.nativeCanvas.drawText(
                    "${beatUnit.coerceIn(1, 32)}", gutterCx, baselineFor(centerY + 2f * stepPx), scorePaint,
                )
            }
        }
    }
}
