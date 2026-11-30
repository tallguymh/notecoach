package com.notecoach.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.notecoach.app.AppState
import com.notecoach.app.audio.MicPitchStream
import com.notecoach.app.audio.PianoSynth
import com.notecoach.shared.audio.TuningCalibrator
import com.notecoach.shared.audio.TuningProfile
import com.notecoach.shared.model.Pitch
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * "Tune to your piano": the student strikes one highlighted key at a time and
 * we record how that key actually sounds on their instrument. The saved
 * baseline corrects live pitch detection in practice, so following stays
 * accurate on out-of-tune pianos.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TuningScreen(state: AppState, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var calibrator by remember { mutableStateOf<TuningCalibrator?>(null) }
    var progress by remember { mutableStateOf<TuningCalibrator.Progress?>(null) }
    var micJob by remember { mutableStateOf<Job?>(null) }
    var mic by remember { mutableStateOf<MicPitchStream?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var pendingMode by remember { mutableStateOf<String?>(null) }
    val existing = remember { state.tuning.loadOrNull() }

    fun stopMic() {
        micJob?.cancel()
        micJob = null
        mic?.stop()
        mic = null
    }

    // The real start: assumes the mic permission is already granted.
    fun start(mode: String) {
        error = null
        val targets = if (mode == "full") TuningProfile.fullTargets() else TuningProfile.quickTargets()
        val cal = TuningCalibrator(targets)
        val stream = MicPitchStream()
        if (!stream.start(scope)) {
            error = "Microphone unavailable — check the mic permission."
            return
        }
        calibrator = cal
        mic = stream
        progress = cal.progress()
        micJob = scope.launch {
            stream.frames.collect { f ->
                cal.onFrame(f)
                progress = cal.progress()
                if (cal.done) {
                    stream.stop()
                    mic = null
                    micJob = null
                }
            }
        }
    }

    // This screen used to dead-end with "check the mic permission" without
    // ever asking for it (Practice asks; tuning did not).
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val mode = pendingMode
        pendingMode = null
        if (granted && mode != null) start(mode)
    }

    fun startOrRequestPermission(mode: String) {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            start(mode)
        } else {
            pendingMode = mode
            permLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    fun save() {
        val p = calibrator?.profile() ?: return
        state.tuning.save(p)
        stopMic()
        onBack()
    }

    DisposableEffect(Unit) { onDispose { stopMic() } }

    val cal = calibrator
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Tune to your piano") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                "Play each highlighted key once. NoteCoach measures how your piano " +
                    "actually sounds, so it keeps hearing the right note even when the " +
                    "instrument is out of tune.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            existing?.let { p ->
                val when_ = SimpleDateFormat("MMM d, HH:mm", Locale.US).format(Date(p.createdAtMs))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                    ),
                ) {
                    Text(
                        "Active baseline: ${p.anchors.size} keys · saved $when_ (saving a new one replaces it)",
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }

            if (cal == null) {
                Button(onClick = { startOrRequestPermission("quick") }, modifier = Modifier.fillMaxWidth()) {
                    Text("Quick baseline — ${TuningProfile.quickTargets().size} keys")
                }
                OutlinedButton(onClick = { startOrRequestPermission("full") }, modifier = Modifier.fillMaxWidth()) {
                    Text("Full baseline — ${TuningProfile.fullTargets().size} white keys")
                }
            } else {
                val target = cal.currentTarget
                val live = progress?.liveCents
                if (target == null) {
                    Text("All keys captured.", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        "Save so practice uses this baseline. Retake any time from Settings.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text("Strike this key", style = MaterialTheme.typography.labelLarge)
                    Text(
                        Pitch.noteName(target),
                        style = MaterialTheme.typography.displayMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(onClick = { scope.launch { PianoSynth.voice(target.toFloat(), durationMs = 700) } }) {
                            Text("Hear the key")
                        }
                        Text(
                            live?.let { "%+.0f¢".format(it) } ?: "waiting…",
                            style = MaterialTheme.typography.titleMedium,
                            color = if (live == null) MaterialTheme.colorScheme.onSurfaceVariant
                            else MaterialTheme.colorScheme.tertiary,
                        )
                    }
                    if (live != null) {
                        Text(
                            if (kotlin.math.abs(live) < 20.0) "sounds in tune" else "measuring deviation",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                val p = progress
                if (p != null) {
                    LinearProgressIndicator(
                        progress = { if (p.total == 0) 0f else p.capturedCount.toFloat() / p.total },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "${p.capturedCount} / ${p.total} keys",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = { calibrator?.skipTarget() }, modifier = Modifier.weight(1f)) {
                        Text("Skip")
                    }
                    OutlinedButton(
                        onClick = { calibrator?.recaptureLast() },
                        modifier = Modifier.weight(1f),
                        enabled = (progress?.capturedCount ?: 0) > 0,
                    ) {
                        Text("Redo last")
                    }
                }
                Button(
                    onClick = ::save,
                    enabled = (progress?.capturedCount ?: 0) > 0,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Save baseline")
                }
            }
        }
    }
}
