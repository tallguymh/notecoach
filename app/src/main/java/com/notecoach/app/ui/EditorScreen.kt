package com.notecoach.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.notecoach.app.AppState
import com.notecoach.app.attempt
import com.notecoach.shared.model.COMMON_METERS
import com.notecoach.shared.model.NoteEvent
import com.notecoach.shared.model.Pitch
import com.notecoach.shared.model.ReferenceScore
import com.notecoach.shared.model.meterLabelOf
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(
    state: AppState,
    id: String,
    onBack: () -> Unit,
    onPractice: () -> Unit,
) {
    val loaded = remember(id) { runCatching { state.repository.load(id) }.getOrNull() }
    if (loaded == null) {
        Column(
            Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Could not load this song. It may have been deleted.")
            Button(onClick = onBack) { Text("Back") }
        }
        return
    }

    var refresh by remember { mutableStateOf(false) }
    var baseline by remember(id) { mutableStateOf(loaded) }
    var score by remember(id) { mutableStateOf(loaded) }
    var title by remember { mutableStateOf(loaded.title) }
    var bpmText by remember { mutableStateOf(loaded.bpm.toString()) }
    var editingIndex by remember { mutableStateOf<Int?>(null) }
    var saved by remember { mutableStateOf(false) }
    var showExit by remember { mutableStateOf(false) }
    var customMeter by remember { mutableStateOf(false) }
    var cloudSync by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val isCloud = state.isCloud(id)

    val bpm = bpmText.toIntOrNull()?.coerceIn(20, 400) ?: loaded.bpm
    val beatMs = 60000.0 / bpm
    val dirty = score != baseline || title != baseline.title || bpm != baseline.bpm

    fun commit(next: ReferenceScore) {
        score = next.sorted()
        refresh = !refresh
        saved = false
        cloudSync = null
    }

    fun saveToServer(final: ReferenceScore) {
        if (!isCloud) return
        scope.launch {
            val midi = com.notecoach.shared.midi.MidiWriter.writeMidi(final)
            attempt { state.apiClient().updateSongMidi(id, final.bpm, midi) }
                .onSuccess { cloudSync = "Saved to library ✓" }
                .onFailure { cloudSync = "Cloud save failed: ${it.message}" }
        }
    }

    fun persist() {
        var final = score.copy(title = title.ifBlank { "Untitled" }, bpm = bpm)
        // If the user changed the tempo by hand, they mean a single steady rate:
        // drop any imported tempo map so the edit actually takes effect (the map
        // would otherwise keep driving playback and the new bpm would do nothing).
        // Leaving bpm untouched preserves an imported ritardando intact.
        if (bpm != loaded.bpm) final = final.copy(tempoMap = emptyList())
        state.repository.save(final, id)
        baseline = final
        score = final.sorted()
        title = final.title
        bpmText = final.bpm.toString()
        saved = true
        if (isCloud) saveToServer(final)
    }

    fun leave() {
        if (dirty) showExit = true else onBack()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Edit reference") },
                navigationIcon = {
                    IconButton(onClick = { leave() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                },
                actions = {
                    IconButton(
                        enabled = score.notes.isNotEmpty(),
                        onClick = { persist(); onPractice() },
                    ) { Icon(Icons.Default.PlayArrow, "Practice") }
                    IconButton(onClick = { persist() }) { Icon(Icons.Default.Save, "Save") }
                },
            )
        },
        floatingActionButton = {
            Button(onClick = {
                val last = score.notes.maxOfOrNull { it.startMs + it.durationMs } ?: 0.0
                val added = NoteEvent(midi = 72, startMs = (last + beatMs), durationMs = beatMs)
                val newNotes = score.notes + added
                commit(score.copy(notes = newNotes))
                editingIndex = newNotes.size - 1
            }) {
                Icon(Icons.Default.Add, null)
                Text("Add note")
            }
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Song title") },
                    modifier = Modifier.weight(2f),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = bpmText,
                    onValueChange = { bpmText = it },
                    label = { Text("Tempo (BPM)") },
                    supportingText = {
                        // Typing 500 silently saving as 400 confuses everyone.
                        val typed = bpmText.toIntOrNull()
                        if (typed != null && typed != typed.coerceIn(20, 400)) {
                            Text("Saved as ${typed.coerceIn(20, 400)} (20–400)")
                        }
                    },
                    modifier = Modifier.weight(1f).padding(start = 8.dp),
                    singleLine = true,
                )
            }
            MeterRow(
                beatsPerBar = score.beatsPerBar,
                beatUnit = score.beatUnit,
                onPick = { b, u -> commit(score.copy(beatsPerBar = b, beatUnit = u)) },
                onCustom = { customMeter = true },
            )
            if (saved) Text("Saved ✓", color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.bodySmall)
            cloudSync?.let {
                Text(it, color = if (it.startsWith("Saved")) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            Text(
                "This is the note sequence the practice mode will expect. Tap a pencil to change a note, " +
                    "or use + to add notes. Notes at the same position are treated as chords; practice uses the melody line.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(score.notes.indices.toList(), key = { it }) { idx ->
                    val note = score.notes.getOrNull(idx) ?: return@items
                    val beatPos = note.startMs / beatMs
                    val beatsPerBar = score.beatsPerBar.coerceIn(1, 32)
                    val measure = (beatPos / beatsPerBar).toInt() + 1
                    val beatIn = (beatPos % beatsPerBar).toInt() + 1
                    NoteRow(
                        note = note,
                        label = "${measure}.${beatIn}",
                        beatMs = beatMs,
                        onEdit = { editingIndex = idx },
                        onDelete = { commit(score.copy(notes = score.notes.filterIndexed { i, _ -> i != idx })) },
                        onDuplicate = {
                            commit(
                                score.copy(notes = score.notes + note.copy(
                                    startMs = note.startMs + kotlin.math.max(note.durationMs, beatMs),
                                    durationMs = note.durationMs,
                                )),
                            )
                        },
                    )
                }
            }
        }
    }

    editingIndex?.let { idx ->
        val note = score.notes.getOrNull(idx)
        if (note != null) {
            var midi by remember(note.midi) { mutableStateOf(note.midi) }
            var beats by remember { mutableStateOf((note.durationMs / maxOf(beatMs, 1.0)).roundToInt().coerceAtLeast(1)) }
            val dur = beats * beatMs
            AlertDialog(
                onDismissRequest = { editingIndex = null },
                title = { Text("Edit note") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Pitch: ${Pitch.noteName(midi)} (${Pitch.solfege(midi)})", style = MaterialTheme.typography.titleMedium)
                        PianoStrip(selected = midi) { midi = it }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Duration (beats): ")
                            Text("$beats", modifier = Modifier.padding(end = 8.dp))
                            StepperButton("−") { beats = (beats - 1).coerceAtLeast(1) }
                            StepperButton("+") { beats += 1 }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        editingIndex = null
                        commit(score.copy(notes = score.notes.mapIndexed { i, n -> if (i == idx) n.copy(midi = midi, durationMs = dur) else n }))
                    }) { Text("Save") }
                },
                dismissButton = {
                    TextButton(onClick = { editingIndex = null }) { Text("Cancel") }
                },
            )
        } else {
            editingIndex = null
        }
    }

    if (customMeter) {
        var beats by remember { mutableStateOf(score.beatsPerBar.coerceIn(1, 32)) }
        var unitIndex by remember { mutableStateOf(BEAT_UNITS.indexOf(score.beatUnit).coerceAtLeast(0)) }
        AlertDialog(
            onDismissRequest = { customMeter = false },
            title = { Text("Custom time signature") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Beats per bar", modifier = Modifier.weight(1f))
                        Text("$beats", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(end = 8.dp))
                        StepperButton("−") { beats = (beats - 1).coerceAtLeast(1) }
                        Spacer(Modifier.width(4.dp))
                        StepperButton("+") { beats = (beats + 1).coerceAtMost(32) }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Beat unit", modifier = Modifier.weight(1f))
                        Text(
                            "${BEAT_UNITS[unitIndex]}",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(end = 8.dp),
                        )
                        StepperButton("−") { unitIndex = (unitIndex - 1).coerceAtLeast(0) }
                        Spacer(Modifier.width(4.dp))
                        StepperButton("+") { unitIndex = (unitIndex + 1).coerceAtMost(BEAT_UNITS.size - 1) }
                    }
                    Text(
                        "Meter: ${beats}/${BEAT_UNITS[unitIndex]} — the practice staff draws a barline every $beats beats.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    customMeter = false
                    commit(score.copy(beatsPerBar = beats, beatUnit = BEAT_UNITS[unitIndex]))
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { customMeter = false }) { Text("Cancel") }
            },
        )
    }

    if (showExit) {
        AlertDialog(
            onDismissRequest = { showExit = false },
            title = { Text("Unsaved changes") },
            text = { Text("You have edits that haven't been saved yet.") },
            confirmButton = {
                TextButton(onClick = { showExit = false; persist(); onBack() }) { Text("Save & exit") }
            },
            dismissButton = {
                TextButton(onClick = { showExit = false; onBack() }) { Text("Discard") }
            },
        )
    }
}

@Composable
private fun MeterRow(
    beatsPerBar: Int,
    beatUnit: Int,
    onPick: (Int, Int) -> Unit,
    onCustom: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            "Time signature",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Box(Modifier.padding(start = 8.dp)) {
            OutlinedButton(onClick = { open = true }) {
                Text(meterLabelOf(beatsPerBar, beatUnit), style = MaterialTheme.typography.titleMedium)
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                COMMON_METERS.forEach { (b, u) ->
                    val current = b == beatsPerBar && u == beatUnit
                    DropdownMenuItem(
                        text = { Text(meterLabelOf(b, u)) },
                        trailingIcon = { if (current) Icon(Icons.Default.Check, "Current meter") },
                        onClick = { open = false; onPick(b, u) },
                    )
                }
                HorizontalDivider()
                DropdownMenuItem(
                    text = { Text("Custom…") },
                    onClick = { open = false; onCustom() },
                )
            }
        }
    }
}

@Composable
private fun StepperButton(label: String, onClick: () -> Unit) {
    Button(onClick = onClick, modifier = Modifier.size(44.dp), contentPadding = PaddingValues(0.dp)) {
        Text(label, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun NoteRow(
    note: NoteEvent,
    label: String,
    beatMs: Double,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onDuplicate: () -> Unit,
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(end = 8.dp))
            Box(
                Modifier
                    .size(44.dp)
                    .background(Color(0xFF1D2A4A), MaterialTheme.shapes.medium)
                    .clickable(onClick = onEdit),
                contentAlignment = Alignment.Center,
            ) {
                Text(note.pitchName, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            }
            Text(
                "≈${(note.durationMs / maxOf(beatMs, 1.0)).roundToInt()} beat(s)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f).padding(start = 8.dp),
            )
            IconButton(onClick = onEdit) { Icon(Icons.Default.Edit, "Edit pitch") }
            IconButton(onClick = onDuplicate) { Icon(Icons.Default.ContentCopy, "Duplicate") }
            IconButton(onClick = onDelete) { Icon(Icons.Default.Delete, "Delete", tint = MaterialTheme.colorScheme.error) }
        }
    }
}

/** A horizontal strip of piano keys (C2..C6) for picking a pitch. */
@Composable
private fun PianoStrip(selected: Int, onPick: (Int) -> Unit) {
    val semitones = listOf("C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B")
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp)) {
        for (octave in 2..6) {
            for (pc in 0..11) {
                val midi = (octave + 1) * 12 + pc
                val white = pc % 12 in listOf(0, 2, 4, 5, 7, 9, 11)
                val name = semitones[pc] + octave
                val isSel = midi == selected
                Box(
                    Modifier
                        .padding(1.dp)
                        .size(width = if (white) 26.dp else 18.dp, height = 56.dp)
                        .background(
                            when {
                                isSel -> MaterialTheme.colorScheme.secondary
                                white -> Color(0xFFF5F7FA)
                                else -> Color(0xFF22293D)
                            },
                            shape = MaterialTheme.shapes.small,
                        )
                        .clickable { onPick(midi) },
                    contentAlignment = Alignment.BottomCenter,
                ) {
                    Text(
                        if (isSel) name else if (white && pc == 0) octaveLabel(octave) else "",
                        color = if (white) Color(0xFF0B1020) else Color.Transparent,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(bottom = 2.dp),
                    )
                }
            }
        }
    }
}

private fun octaveLabel(octave: Int): String = "$octave"

/** Bottom numbers offered for the beat unit (1 = whole note ... 16 = sixteenth). */
private val BEAT_UNITS = listOf(1, 2, 4, 8, 16)