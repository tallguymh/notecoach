package com.notecoach.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.notecoach.app.AppState
import com.notecoach.app.attempt
import com.notecoach.shared.audio.OutFile
import com.notecoach.shared.audio.createRecorder
import com.notecoach.shared.model.Pitch
import com.notecoach.shared.net.GradeResult
import com.notecoach.shared.net.ServerReference
import com.notecoach.shared.score.ScVerdict
import com.notecoach.shared.ui.PaletteAmberCompose
import com.notecoach.shared.ui.PaletteGrayCompose
import com.notecoach.shared.ui.PaletteGreenCompose
import com.notecoach.shared.ui.PaletteOrangeCompose
import com.notecoach.shared.ui.PaletteRedCompose
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val Green = PaletteGreenCompose
private val Red = PaletteRedCompose
private val Orange = PaletteOrangeCompose
private val Amber = PaletteAmberCompose
private val Gray = PaletteGrayCompose

@Composable
private fun labelColor(label: String): Color = when (label) {
    "correct" -> Green
    "octave" -> Orange
    "extra", "unexpected" -> Amber
    "wrong" -> Red
    "missing" -> Gray
    else -> Gray
}

private enum class Phase { PICK, RECORDING, GRADING, RESULT }

/** A gradable reference: a cloud-library song (preferred) or a server fixture. */
private data class PickItem(val id: String, val title: String, val detail: String)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TakeScreen(state: AppState, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val api = remember(state.apiUrl, state.apiKey) { state.apiClient() }

    var refs by remember { mutableStateOf<List<PickItem>?>(null) }
    var refError by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    var phase by remember { mutableStateOf(Phase.PICK) }
    var result by remember { mutableStateOf<GradeResult?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var seconds by remember { mutableStateOf(0.0) }

    val recorder = remember { createRecorder(22050) }

    DisposableEffect(Unit) { onDispose { recorder.cancel() } }

    LaunchedEffect(api.baseUrl, api.apiKey) {
        refs = null
        refError = null
        attempt {
            val songs = api.songs()
            val list = if (songs.isNotEmpty()) {
                songs.map { PickItem(it.id, it.title, "${it.pageCount} page(s) · ${it.notes} notes") }
            } else {
                api.references().map { PickItem(it.id, it.id, "${it.chords} chords") }
            }
            list
        }
            .onSuccess {
                refs = it
                if (selected == null || it.none { r -> r.id == selected }) {
                    selected = it.firstOrNull()?.id
                }
            }
            .onFailure { refError = it.message ?: "Could not reach the API." }
    }

    fun stopAndGrade(file: OutFile) {
        val refId = selected ?: return
        if (file.length() <= 44) {
            error = "No audio was captured. Check the microphone and try again."
            result = null
            phase = Phase.RESULT
            return
        }
        phase = Phase.GRADING
        error = null
        scope.launch {
            attempt { api.grade(refId, file) }
                .onSuccess { result = it; phase = Phase.RESULT }
                .onFailure {
                    result = null
                    error = it.message ?: "Grading failed."
                    phase = Phase.RESULT
                }
        }
    }

    fun beginRecording() {
        result = null
        error = null
        phase = Phase.RECORDING
        val file = OutFile(File(context.cacheDir, "takes/take_${System.currentTimeMillis()}.wav").absolutePath)
        recorder.start(scope, file, onDone = ::stopAndGrade, onFail = { t ->
            error = t.message ?: "Recording failed."
            phase = Phase.RESULT
        })
        scope.launch {
            val t0 = System.currentTimeMillis()
            while (recorder.isActive) {
                seconds = (System.currentTimeMillis() - t0) / 1000.0
                delay(250)
            }
        }
    }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) beginRecording()
    }

    fun requestStart() {
        val ok = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (ok) beginRecording() else permLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Record a take") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            when (phase) {
                Phase.PICK -> {
                    ReferencePicker(refs, refError, selected, { selected = it })
                    if (refs != null && refs!!.isNotEmpty()) {
                        Button(
                            onClick = { requestStart() },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = selected != null,
                        ) {
                            Icon(Icons.Default.Mic, null)
                            Text("  Record take")
                        }
                    }
                }

                Phase.RECORDING -> {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Red.copy(alpha = 0.10f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Default.Mic, null, modifier = Modifier.size(44.dp), tint = Red)
                            Text(
                                "Recording… %.1fs".format(seconds),
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.Bold,
                            )
                            Text("Play the piece through, then stop.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.height(12.dp))
                            OutlinedButton(onClick = { recorder.stop() }, modifier = Modifier.fillMaxWidth()) {
                                Icon(Icons.Default.Stop, null)
                                Text("  Stop and grade")
                            }
                        }
                    }
                }

                Phase.GRADING -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator()
                            Spacer(Modifier.height(12.dp))
                            Text("Transcribing and grading…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }

                Phase.RESULT -> {
                    if (error != null) {
                        Card(colors = CardDefaults.cardColors(containerColor = Red.copy(alpha = 0.10f)), modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.ErrorOutline, null, tint = Red)
                                Text("  ${error.orEmpty()}", style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        OutlinedButton(onClick = { phase = Phase.PICK }, modifier = Modifier.fillMaxWidth()) { Text("Back") }
                    } else {
                        result?.let { r ->
                            ResultCard(r) { phase = Phase.PICK }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReferencePicker(
    refs: List<PickItem>?,
    error: String?,
    selected: String?,
    onSelect: (String) -> Unit,
) {
    if (error != null) {
        Card(colors = CardDefaults.cardColors(containerColor = Red.copy(alpha = 0.10f)), modifier = Modifier.fillMaxWidth()) {
            Text(error, modifier = Modifier.padding(14.dp), style = MaterialTheme.typography.bodyMedium)
        }
        return
    }
    if (refs == null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(18.dp))
            Text("  Loading library…", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    if (refs.isEmpty()) {
        Text("No songs on the server yet. Import some sheet music first.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp),
    ) {
        items(refs, key = { it.id }) { r ->
            val isSel = r.id == selected
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (isSel) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                    else MaterialTheme.colorScheme.surface,
                ),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(r.title, style = MaterialTheme.typography.titleSmall)
                        Text(r.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (isSel) Icon(Icons.Default.CheckCircle, null, tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

@Composable
private fun ResultCard(r: GradeResult, onRetry: () -> Unit) {
    val s = r.summary
    val pct = (s.chordAccuracy * 100).toInt()
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Take graded · ${r.reference}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                "$pct% chords (${s.chordsCorrect}/${s.chordsTotal}) · notes ${(s.notesAccuracy * 100).toInt()}%",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 10.dp)) {
                Button(onClick = onRetry) { Text("Record again") }
            }
        }
    }
    Spacer(Modifier.height(8.dp))
    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxSize()) {
        itemsIndexed(r.verdicts) { index, v ->
            VerdictRow(index + 1, v)
        }
    }
}

@Composable
private fun VerdictRow(index: Int, v: ScVerdict) {
    val color = labelColor(v.label)
    Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = color.copy(alpha = 0.10f))) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(28.dp).background(color, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text("$index", color = Color.White, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
            }
            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                Text(v.label, style = MaterialTheme.typography.labelMedium, color = color, fontWeight = FontWeight.Bold)
                Text(
                    buildString {
                        append("t=${"%.1f".format(v.timeSec)}s · ")
                        if (v.expected.isNotEmpty()) append("want ${noteNames(v.expected)}")
                        if (v.played.isNotEmpty()) append(" · heard ${noteNames(v.played)}")
                        if (v.detail.isNotEmpty()) append(" · ${v.detail}")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private fun noteNames(midis: Set<Int>): String = midis.sorted().joinToString(" ") { Pitch.noteName(it) }