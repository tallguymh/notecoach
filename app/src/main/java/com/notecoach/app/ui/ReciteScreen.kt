package com.notecoach.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.notecoach.app.AppState
import com.notecoach.app.attempt
import com.notecoach.shared.audio.OutFile
import com.notecoach.shared.audio.createRecorder
import com.notecoach.shared.net.ReciteApiResult
import com.notecoach.shared.net.ServerSpeech
import com.notecoach.shared.speech.WordVerdict
import com.notecoach.shared.ui.PaletteAmberCompose
import com.notecoach.shared.ui.PaletteGrayCompose
import com.notecoach.shared.ui.PaletteGreenCompose
import com.notecoach.shared.ui.PaletteRedCompose
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class RecitePhase { PICK, RECORDING, GRADING, RESULT }

private val Green = PaletteGreenCompose
private val Red = PaletteRedCompose
private val Amber = PaletteAmberCompose
private val Gray = PaletteGrayCompose

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReciteScreen(state: AppState, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val api = remember(state.apiUrl, state.apiKey) { state.apiClient() }

    var speeches by remember { mutableStateOf<List<ServerSpeech>?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    var phase by remember { mutableStateOf(RecitePhase.PICK) }
    var result by remember { mutableStateOf<ReciteApiResult?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var seconds by remember { mutableStateOf(0.0) }

    val recorder = remember { createRecorder(22050) }
    DisposableEffect(Unit) { onDispose { recorder.cancel() } }

    LaunchedEffect(api.baseUrl, api.apiKey) {
        attempt { api.speeches() }
            .onSuccess { speeches = it; if (selected == null) selected = it.firstOrNull()?.id }
            .onFailure { loadError = it.message ?: "Could not reach the API." }
        }

    fun stopAndGrade(file: OutFile) {
        val id = selected ?: return
        if (file.length() <= 44) {
            error = "No audio was captured. Check the microphone and try again."
            result = null
            phase = RecitePhase.RESULT
            return
        }
        phase = RecitePhase.GRADING
        error = null
        scope.launch {
            attempt { api.recite(id, file) }
                .onSuccess { result = it; phase = RecitePhase.RESULT }
                .onFailure { result = null; error = it.message ?: "Recitation failed."; phase = RecitePhase.RESULT }
        }
    }


    fun begin() {
        result = null
        error = null
        phase = RecitePhase.RECORDING
        val file = OutFile(File(context.cacheDir, "recites/recite_${System.currentTimeMillis()}.wav").absolutePath)
        recorder.start(scope, file, onDone = ::stopAndGrade, onFail = { t ->
            error = t.message ?: "Recording failed."
            phase = RecitePhase.RESULT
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
        if (granted) begin()
    }

    fun requestStart() {
        val ok = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (ok) begin() else permLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Recite") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            when (phase) {
                RecitePhase.PICK -> {
                    SpeechPicker(speeches, loadError, selected) { selected = it }
                    if (speeches != null && speeches!!.isNotEmpty()) {
                        Button(onClick = { requestStart() }, modifier = Modifier.fillMaxWidth(), enabled = selected != null) {
                            Icon(Icons.Default.Mic, null)
                            Text("  Start reciting")
                        }
                    }
                }

                RecitePhase.RECORDING -> {
                    Card(colors = CardDefaults.cardColors(containerColor = Red.copy(alpha = 0.10f)), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Default.Mic, null, modifier = Modifier.size(44.dp), tint = Red)
                            Text("Reciting… %.1fs".format(seconds), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                            Text("Speak your lines, then stop. Pauses are fine.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.height(12.dp))
                            OutlinedButton(onClick = { recorder.stop() }, modifier = Modifier.fillMaxWidth()) {
                                Icon(Icons.Default.Stop, null)
                                Text("  Stop and check")
                            }
                        }
                    }
                }

                RecitePhase.GRADING -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator()
                            Spacer(Modifier.height(12.dp))
                            Text("Listening and aligning…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }

                RecitePhase.RESULT -> {
                    if (error != null) {
                        Card(colors = CardDefaults.cardColors(containerColor = Red.copy(alpha = 0.10f)), modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.ErrorOutline, null, tint = Red)
                                Text("  ${error.orEmpty()}", style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        OutlinedButton(onClick = { phase = RecitePhase.PICK }, modifier = Modifier.fillMaxWidth()) { Text("Back") }
                    } else {
                        result?.let { r -> ReciteResultView(r) { phase = RecitePhase.PICK } }
                    }
                }
            }
        }
    }
}

@Composable
private fun SpeechPicker(
    speeches: List<ServerSpeech>?,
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
    if (speeches == null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(18.dp))
            Text("  Loading speeches…", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        return
    }
    if (speeches.isEmpty()) {
        Text("No speeches on the server yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp)) {
        items(speeches, key = { it.id }) { s ->
            val isSel = s.id == selected
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = if (isSel) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surface,
                ),
            ) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(s.title, style = MaterialTheme.typography.titleSmall)
                        Text("${s.lines} lines · ${s.words} words", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (isSel) Icon(Icons.Default.CheckCircle, null, tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReciteResultView(r: ReciteApiResult, onRetry: () -> Unit) {
    val s = r.summary
    val pct = (s.accuracy * 100).toInt()
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(r.title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("$pct% words · ${s.correct}/${s.totalRefWords}", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text(
                    "lines ${s.linesComplete}/${s.linesTotal} · subst ${s.substituted} · missing ${s.missing} · extra ${s.extra}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 10.dp)) {
                    Button(onClick = onRetry) { Text("Recite again") }
                }
            }
        }

        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            for (li in 0 until s.linesTotal) {
                val words = r.verdicts.filter { it.line == li && it.label != "extra" }
                if (words.isEmpty()) continue
                Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Line ${li + 1}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (w in words) WordChip(w)
                        }
                    }
                }
            }
            val extras = r.verdicts.filter { it.label == "extra" }
            if (extras.isNotEmpty()) {
                Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Amber.copy(alpha = 0.10f))) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Extra words heard", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (w in extras) WordChip(w)
                        }
                    }
                }
            }
            r.transcript.takeIf { it.isNotBlank() }?.let {
                Text("Heard: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun WordChip(w: WordVerdict) {
    val color = when (w.label) {
        "correct" -> Green
        "substituted" -> Red
        "missing" -> Gray
        else -> Amber
    }
    val text = when (w.label) {
        "substituted" -> "${w.refWord}→${w.spokenWord}"
        "missing" -> w.refWord
        "extra" -> w.spokenWord
        else -> w.refWord
    }
    Box(
        Modifier
            .background(color.copy(alpha = 0.16f), RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Text(
            text,
            color = color,
            style = MaterialTheme.typography.bodyMedium,
            textDecoration = if (w.label == "missing") TextDecoration.LineThrough else null,
        )
    }
}