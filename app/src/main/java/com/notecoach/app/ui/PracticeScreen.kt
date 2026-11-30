package com.notecoach.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import com.notecoach.app.AppState
import com.notecoach.app.audio.SinePlayer
import com.notecoach.app.audio.SongPlayer
import com.notecoach.app.engine.PracticeEngine
import com.notecoach.shared.model.Pitch
import com.notecoach.shared.model.PlayedNote
import com.notecoach.shared.model.NoteEvent
import com.notecoach.shared.model.SessionReport
import com.notecoach.shared.model.FeedbackEvent
import com.notecoach.shared.model.Verdict
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PracticeScreen(state: AppState, id: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var metronomeOn by remember { mutableStateOf(false) }

    val reference = remember(id) { runCatching { state.repository.load(id) }.getOrNull() }
    val engine = remember(id) {
        if (reference == null) null else PracticeEngine(reference, tuning = state.tuning.loadOrNull())
    }
    var diagOn by remember { mutableStateOf(state.diagRecording) }
    var calibrating by remember { mutableStateOf(false) }
    var tipShown by remember { mutableStateOf(!state.practiceTipSeen) }
    var strict by remember { mutableStateOf(state.strictChecking) }

    val lastEvent = remember { mutableStateOf<FeedbackEvent?>(null) }
    val history = remember { mutableStateOf<List<FeedbackEvent>>(emptyList()) }
    val report = remember { mutableStateOf<SessionReport?>(null) }
    val cursor = remember { mutableIntStateOf(0) }
    val heard = remember { mutableStateOf<PlayedNote?>(null) }
    val runningState = remember { mutableStateOf(false) }
    val timeMs = remember { mutableStateOf(0L) }
    val previewing by SongPlayer.playingState
    var previewJob by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(engine) { engine?.lastEvent?.collect { lastEvent.value = it } }
    LaunchedEffect(engine) { engine?.history?.collect { history.value = it } }
    LaunchedEffect(engine) { engine?.report?.collect { report.value = it } }
    LaunchedEffect(engine) { engine?.cursor?.collect { cursor.intValue = it } }
    LaunchedEffect(engine) { engine?.latestHeard?.collect { heard.value = it } }
    LaunchedEffect(engine) { engine?.runningFlow?.collect { runningState.value = it } }
    LaunchedEffect(engine) { engine?.timeMs?.collect { timeMs.value = it } }
    // The chosen practice mode persists: re-entering the screen (or a fresh
    // session tomorrow) keeps silent following if that's what was picked.
    LaunchedEffect(engine) { engine?.strictChecking = strict }

    LaunchedEffect(report.value) {
        report.value?.let { r ->
            if (r.judged > 0) {
                val now = System.currentTimeMillis()
                val today = java.util.Calendar.getInstance().apply {
                    timeInMillis = now
                    set(java.util.Calendar.HOUR_OF_DAY, 0)
                    set(java.util.Calendar.MINUTE, 0)
                    set(java.util.Calendar.SECOND, 0)
                    set(java.util.Calendar.MILLISECOND, 0)
                }.timeInMillis
                val last = state.lastPracticeDate
                if (last == 0L) {
                    state.streak = 1
                } else {
                    val lastCal = java.util.Calendar.getInstance().apply {
                        timeInMillis = last
                        set(java.util.Calendar.HOUR_OF_DAY, 0)
                        set(java.util.Calendar.MINUTE, 0)
                        set(java.util.Calendar.SECOND, 0)
                        set(java.util.Calendar.MILLISECOND, 0)
                    }.timeInMillis
                    val diffDays = ((today - lastCal) / (1000*60*60*24)).toInt()
                    state.streak = when (diffDays) {
                        0 -> state.streak
                        1 -> state.streak + 1
                        else -> 1
                    }
                }
                state.lastPracticeDate = today
            }
        }
    }

    // Keyed on the event's time, not its verdict: two wrong notes in a row
    // (exactly what a struggling student produces) must each get their haptic;
    // keying on the verdict swallowed every repeat after the first.
    // A DRIFT gets the works: a long double-pulse haptic and a full-screen red
    // flash — the one moment in a session that must not be missed.
    val driftFlash = remember { Animatable(0f) }
    LaunchedEffect(lastEvent.value?.timeMs) {
        val ev = lastEvent.value ?: return@LaunchedEffect
        val v = ev.verdict
        val isDrift = ev.message.contains("Drifted") || ev.message.contains("Back on track")
        if (isDrift) {
            driftFlash.snapTo(0f)
            driftFlash.animateTo(0.45f, tween(90))
            driftFlash.animateTo(0f, tween(900))
        }
        val vibrator = ContextCompat.getSystemService(context, Vibrator::class.java)
        if (vibrator?.hasVibrator() == true) {
            if (isDrift) {
                vibrator.vibrate(
                    VibrationEffect.createWaveform(
                        longArrayOf(0, 280, 90, 280),
                        intArrayOf(0, 255, 0, 255),
                        -1,
                    ),
                )
            } else {
                val duration = when (v) {
                    Verdict.CORRECT -> 80L
                    Verdict.WRONG_NOTE, Verdict.WRONG_OCTAVE -> 200L
                    else -> 60L
                }
                vibrator.vibrate(VibrationEffect.createOneShot(duration, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        }
    }


    // A partial wake lock keeps the mic + detector running when the screen
    // turns off mid-session (with a hard cap so a forgotten session can never
    // pin the CPU forever).
    val power = remember { context.getSystemService(android.content.Context.POWER_SERVICE) as PowerManager }
    val view = androidx.compose.ui.platform.LocalView.current
    DisposableEffect(runningState.value) {
        // While a session runs, the screen must not dim: the student is at
        // the piano, the phone is propped up, and a 60-second display timeout
        // turning the staff off mid-piece (or mid-demonstration) is exactly
        // the moment this app must not have.
        view.keepScreenOn = runningState.value
        val wl = if (runningState.value) {
            power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "notecoach:practice").also {
                it.acquire(30 * 60 * 1000L)
            }
        } else null
        onDispose {
            view.keepScreenOn = false
            runCatching { wl?.release() }
        }
    }

    LaunchedEffect(metronomeOn, runningState.value, reference?.bpm) {
        val bpm = reference?.bpm ?: 120
        if (metronomeOn && runningState.value) {
            val interval = 60000L / bpm.coerceAtLeast(30)
            while (metronomeOn && runningState.value) {
                // The mic hears the tick too — and a tick IS an E5, exactly
                // like a melody note. Mute strikes around each tick so the
                // metronome can never grade itself.
                engine?.ignoreStrikesFor(200L)
                try {
                    SinePlayer.play(76f, 80)
                } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
                delay(interval)
            }
        }
    }


    DisposableEffect(engine) {
        onDispose {
            engine?.stopSession()
            previewJob?.cancel()
            previewJob = null
        }
    }

    /** Begin the session (assumes the mic permission is granted). */
    fun startNow() {
        if (engine == null) return
        previewJob?.cancel()
        previewJob = null
        // The detector calibrates to the room for the first moments of every
        // session; say so instead of looking unresponsive.
        calibrating = true
        scope.launch {
            kotlinx.coroutines.delay(1400L)
            calibrating = false
        }
        // Diagnostics mode: save the raw mic audio and every strike/verdict
        // to files/diagnostics/, to pull via adb and replay offline.
        val diagDir = if (diagOn) java.io.File(context.filesDir, "diagnostics").also { it.mkdirs() } else null
        engine.startSession(scope, diagDir)
    }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startNow()
    }

    fun start() {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (granted) startNow() else permLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    if (reference == null) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("Practice") },
                    navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                )
            },
        ) { pad ->
            Text("Could not load this song.", modifier = Modifier.padding(pad).padding(24.dp))
        }
        return
    }

    val expected = engine?.expectedNow
    val total = engine?.totalNotes ?: reference.notes.size
    val statusColor = lastEvent.value?.let { verdictColor(it.verdict) }
    val running = runningState.value

    // Which reference note each verdict belongs to, so the staff can colour it.
    val verdictFor = remember(history.value, reference) {
        val map = HashMap<NoteEvent, Verdict>(history.value.size)
        for (ev in history.value) ev.expected?.let { map[it] = ev.verdict }
        map
    }

    Box(Modifier.fillMaxSize()) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(reference.title) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    // Diagnostics: record the raw mic audio + every strike and
                    // verdict of this session for offline replay and tuning.
                    IconButton(onClick = { diagOn = !diagOn; state.diagRecording = diagOn }) {
                        Icon(
                            Icons.Default.BugReport,
                            contentDescription = if (diagOn) "Stop recording diagnostics" else "Record diagnostics",
                            tint = if (diagOn) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    // The metronome tick loop existed but had no way to be
                    // turned on; practice at your own tempo is the default,
                    // the tick is an optional aid.
                    IconButton(onClick = { metronomeOn = !metronomeOn }) {
                        Icon(
                            Icons.Default.GraphicEq,
                            contentDescription = if (metronomeOn) "Turn metronome off" else "Turn metronome on",
                            tint = if (metronomeOn) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
            )
        },
    ) { pad ->
        Column(
            modifier = Modifier.fillMaxSize().padding(pad).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Follow-along staff: the score scrolls under the playhead so the
            // screen tracks the performance instead of issuing cue cards.
            StaffFollowView(
                notes = reference.notes,
                bpm = reference.bpm,
                timeMs = timeMs.value,
                expectedNote = expected,
                verdictFor = verdictFor,
                background = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.fillMaxWidth(),
                beatsPerBar = reference.beatsPerBar,
                beatUnit = reference.beatUnit,
            )

            // The next-note card: the one thing a learner glances at while
            // playing, so it gets the biggest readable type on the screen.
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = statusColor?.copy(alpha = 0.12f)
                        ?: MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            expected?.let { it.pitchName } ?: "Song finished",
                            style = MaterialTheme.typography.headlineMedium,
                            fontWeight = FontWeight.Bold,
                            color = statusColor ?: MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            expected?.let { "${Pitch.solfege(it.midi)}  ·  bar ${engine?.follower?.barOf(it) ?: 1}  ·  next note" }
                                ?: "You made it through the piece — well played.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (expected != null) {
                        AssistChip(
                            onClick = { scope.launch { engine?.hearExpected() } },
                            label = { Text("Hear it") },
                        )
                    }
                }
            }

            // Status line
            Box(
                Modifier.fillMaxWidth().background(
                    statusColor?.copy(alpha = 0.10f) ?: Color.Transparent,
                    RoundedCornerShape(12.dp),
                ).padding(12.dp),
            ) {
                Text(
                    lastEvent.value?.message
                        ?: (if (running && calibrating) "Listening — giving the mic a second to calibrate to the room…"
                        else if (running) "Waiting for you — play the highlighted note when you're ready."
                        else "Press Start when ready — the staff waits and follows your playing."),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            // Latest heard + progress
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Heard: ${heard.value?.let { Pitch.noteName(it.midi) } ?: "—"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text("${cursor.intValue} / $total", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            LinearProgressIndicator(
                progress = { if (total == 0) 0f else cursor.intValue.toFloat() / total },
                modifier = Modifier.fillMaxWidth(),
            )

            // First-run coaching: the two things a new user can't know.
            if (tipShown) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.10f),
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Welcome — two quick tips", fontWeight = FontWeight.SemiBold)
                        Text(
                            "\u2022 Play in your own tempo: NoteCoach waits for you, always. No metronome police.\n" +
                                "\u2022 Turn \u201CCheck every note\u201D off to just follow along — it only speaks up " +
                                "when you drift into a different part of the song.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        androidx.compose.material3.TextButton(onClick = {
                            state.practiceTipSeen = true
                            tipShown = false
                        }) { Text("Got it") }
                    }
                }
            }

            // Practice mode: check every note, or follow silently and only
            // call out a complete drift into a similar-sounding section.
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Check every note", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        if (strict) "Grades every note as you play"
                        else "Follows silently — only alerts on a section drift",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = strict,
                    onCheckedChange = {
                        strict = it
                        engine?.strictChecking = it
                        state.strictChecking = it
                    },
                )
            }
            if (diagOn && running) {
                Text(
                    "● REC  diagnostics — raw audio + decisions are being saved",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            // Controls — two rows so every label has room (labels wrapped
            // vertically when four buttons were crammed into one row).
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = { if (running) engine?.stopSession() else start() },
                    modifier = Modifier.weight(1.4f),
                ) {
                    Icon(if (running) Icons.Default.Pause else Icons.Default.PlayArrow, null)
                    Text(if (running) "Stop" else "Start", maxLines = 1)
                }
                OutlinedButton(onClick = { engine?.skipCurrent() }, modifier = Modifier.weight(1f), enabled = running) {
                    Icon(Icons.Default.SkipNext, null)
                    Text("Skip", maxLines = 1)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = { scope.launch { engine?.hearExpected() } }, modifier = Modifier.weight(1f), enabled = expected != null) {
                    Icon(Icons.AutoMirrored.Filled.VolumeUp, null)
                    Text("Hear note", maxLines = 1)
                }
                OutlinedButton(
                    onClick = {
                        if (previewing) {
                            previewJob?.cancel()
                            previewJob = null
                        } else {
                            previewJob = scope.launch { SongPlayer.play(reference) }
                        }
                    },
                    modifier = Modifier.weight(1f),
                    enabled = previewing || !running,
                ) {
                    Icon(if (previewing) Icons.Default.Stop else Icons.Default.MusicNote, null)
                    Text(if (previewing) "Stop preview" else "Preview song", maxLines = 1)
                }
            }

            // Section loop: memorising a piece means drilling short passages —
            // set the loop ends from wherever the playhead is and the session
            // wraps back automatically.
            var loopStart by remember { mutableStateOf<Int?>(null) }
            var loopActive by remember { mutableStateOf<Pair<Int, Int>?>(null) }
            LaunchedEffect(report.value) {
                // A finished session resets the follower; drop the stale UI state too.
                if (report.value != null) {
                    loopStart = null
                    loopActive = null
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = {
                        engine?.clearLoop()
                        loopActive = null
                        loopStart = cursor.intValue
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(loopStart?.let { "Loop from note ${it + 1}" } ?: "Loop from here", maxLines = 1)
                }
                OutlinedButton(
                    onClick = {
                        val a = loopStart
                        if (a != null) {
                            engine?.setLoop(a, cursor.intValue)
                            loopActive = a to cursor.intValue
                            loopStart = null
                        }
                    },
                    enabled = loopStart != null,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Loop to here", maxLines = 1)
                }
            }
            loopActive?.let { (a, b) ->
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Looping notes ${a + 1}–${b + 1}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(onClick = {
                        engine?.clearLoop()
                        loopActive = null
                    }) { Text("Clear loop") }
                }
            }

            // History
            if (history.value.isNotEmpty()) {
                val tail = history.value.takeLast(20)
                val start = history.value.size - tail.size
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    itemsIndexed(tail, key = { i, _ -> start + i }) { _, ev ->
                        Box(
                            Modifier
                                .background(verdictColor(ev.verdict).copy(alpha = 0.18f), RoundedCornerShape(8.dp))
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text(
                                ev.expected?.pitchName ?: ev.played?.let { Pitch.noteName(it.midi) } ?: ev.verdict.name,
                                color = verdictColor(ev.verdict),
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    }
                }
            }

            // Finished / report
            report.value?.let { r ->
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.GraphicEq, null, tint = MaterialTheme.colorScheme.primary)
                            Text(" Session complete", style = MaterialTheme.typography.titleMedium)
                        }
                        Text("Accuracy: ${r.accuracyPct}%", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                        Text(
                            "Correct ${r.correct} · Wrong ${r.wrongNote} · Octave ${r.wrongOctave} · Extra ${r.extra} · Missed ${r.missed}",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (r.bestRun > 2) {
                            Text(
                                "Longest clean run: ${r.bestRun} notes in a row \u2014 your best of the session",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 8.dp)) {
                            Button(onClick = { start() }) { Text("Practice again") }
                            OutlinedButton(onClick = onBack) { Text("Done") }
                        }
                    }
                }
            }
        }
    }

    // The drift flash: a red wash over the whole screen on top of everything,
    // fading out on its own. Drawn last and without input handling, so it
    // never intercepts a touch.
    if (driftFlash.value > 0.005f) {
        Box(
            Modifier.fillMaxSize().background(
                Color(0xFFE53935).copy(alpha = driftFlash.value),
            ),
        )
    }
    }
}