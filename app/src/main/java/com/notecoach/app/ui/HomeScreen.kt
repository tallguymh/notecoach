package com.notecoach.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Create
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.IosShare
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.AssistChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.notecoach.app.AppState
import com.notecoach.app.ConversionStatus
import com.notecoach.app.attempt
import com.notecoach.app.data.ReferenceInfo
import com.notecoach.shared.model.ReferenceScore
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    state: AppState,
    onNew: () -> Unit,
    onSearchOnline: () -> Unit,
    onEdit: (String) -> Unit,
    onPractice: (String) -> Unit,
    onTake: () -> Unit,
    onSettings: () -> Unit,
    onRecite: () -> Unit,
) {
    var refresh by remember { mutableIntStateOf(0) }
    var syncError by remember { mutableStateOf<String?>(null) }
    var syncing by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    val api = remember(state.apiUrl, state.apiKey) { state.apiClient() }
    val scope = rememberCoroutineScope()
    val allSongs = remember(refresh) { state.repository.list() }
    val songs = remember(allSongs, query, refresh) {
        val q = query.trim()
        allSongs.filter { q.isEmpty() || it.title.contains(q, ignoreCase = true) }
            .sortedByDescending { state.repository.isFavorite(it.id) }
    }
    val context = LocalContext.current

    var pendingDelete by remember { mutableStateOf<ReferenceInfo?>(null) }
    var renameTarget by remember { mutableStateOf<ReferenceInfo?>(null) }
    var renameText by remember { mutableStateOf("") }

    LaunchedEffect(api.baseUrl, api.apiKey, refresh) {
        // Fresh installs have no server URL: don't try to sync (and don't show
        // an error) until the user sets one in Settings.
        if (!api.isConfigured) {
            syncing = false
            return@LaunchedEffect
        }
        syncing = true
        syncError = null
        attempt {
            val cloud = api.songs()
            // Cache any library song we don't have locally yet.
            for (s in cloud) {
                if (!state.repository.has(s.id)) {
                    val song = api.cloudSong(s.id)
                    state.cacheCloud(
                        ReferenceScore(
                            title = song.title,
                            bpm = song.bpm,
                            notes = song.notes,
                            beatsPerBar = song.beatsPerBar,
                            beatUnit = song.beatUnit,
                        ),
                        s.id,
                    )
                }
            }
            // Drop cached cloud songs that were deleted server-side. Guard
            // against a wiped/empty server wiping the whole local library:
            // only prune when the server actually reported songs.
            if (cloud.isNotEmpty() || state.repository.list().none { it.cloud }) {
                val keep = cloud.mapTo(HashSet()) { it.id }
                for (info in state.repository.list()) {
                    if (info.cloud && info.id !in keep) state.repository.delete(info.id)
                }
            }
            // Songs added on another device (or by a finished conversion) only
            // appear after the list is re-read: bump the same key the list
            // remembers, so the library never shows stale.
            refresh++
        }
            .onFailure {
                val code = (it as? com.notecoach.shared.net.ApiException)?.code
                val msg = it.message ?: ""
                syncError = when {
                    code == 401 || code == 403 ->
                        "The server rejected the API key — check Settings."
                    msg.contains("connection", ignoreCase = true) ||
                        msg.contains("timeout", ignoreCase = true) ||
                        msg.contains("unreachable", ignoreCase = true) ->
                        "Couldn't reach the cloud library — your local songs are safe."
                    else -> msg.ifBlank { "Could not sync the library." }
                }
            }
        syncing = false
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("NoteCoach") },
                actions = {
                    IconButton(onClick = { refresh++ }) {
                        Icon(Icons.Default.Refresh, "Sync library")
                    }
                    IconButton(onClick = onTake) {
                        Icon(Icons.Default.Mic, "Record a take", tint = MaterialTheme.colorScheme.secondary)
                    }
                    IconButton(onClick = onRecite) {
                        Icon(Icons.Default.RecordVoiceOver, "Recite")
                    }
                    IconButton(onClick = onSettings) {
                        Icon(Icons.Default.Settings, "Settings")
                    }
                },
            )
        },
        floatingActionButton = {
            Column(horizontalAlignment = Alignment.End) {
                OutlinedButton(onClick = onSearchOnline, modifier = Modifier.padding(bottom = 10.dp)) {
                    Icon(Icons.Default.Search, contentDescription = null)
                    Text("Search online")
                }
                Button(onClick = onNew) {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Text("Import")
                }
            }
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            // First-launch guide: a new user has no idea what this app does or
            // that there are three ways in. One dismissible card fixes that.
            if (!state.onboardingSeen) {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.10f),
                    ),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Welcome to NoteCoach", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            "Your pocket piano teacher: it listens while you play from memory, " +
                                "follows along in the score, and tells you the moment you drift " +
                                "into the wrong part of the song.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text("How to start:", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            "1. Add music: photograph your sheet music, import a PDF or MIDI file, " +
                                "or search public-domain scores online.\n" +
                                "2. Review the converted score in the editor.\n" +
                                "3. (Recommended once) Settings \u2192 \u201CTune to your piano\u201D so the app " +
                                "hears your instrument accurately.\n" +
                                "4. Practice — the app waits for you and follows along.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = onNew) { Text("Add my first song") }
                            androidx.compose.material3.TextButton(onClick = { state.onboardingSeen = true }) {
                                Text("Dismiss")
                            }
                        }
                    }
                }
            }
            if (state.streak > 0) {
                Text(
                    "\u2022 ${state.streak}-day practice streak \u2014 keep it going",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }
            syncError?.let {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Default.CloudOff, null, tint = MaterialTheme.colorScheme.error)
                    Text("  $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
            ActiveConversionCard(api = api, state = state, onSaved = { refresh++ })
            if (allSongs.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(16.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(Icons.Default.MusicNote, null, modifier = Modifier.size(56.dp), tint = MaterialTheme.colorScheme.primary)
                    Text("No songs yet", style = MaterialTheme.typography.headlineSmall)
                    Spacer(Modifier.height(8.dp))
                    Text("Upload sheet music to build your library.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(onClick = onNew, modifier = Modifier.padding(top = 16.dp)) { Text("Import sheet music") }
                    OutlinedButton(onClick = onSearchOnline, modifier = Modifier.padding(top = 8.dp)) {
                        Text("Search public-domain scores online")
                    }
                }
            } else {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text("Search library\u2026") },
                    leadingIcon = { Icon(Icons.Default.Search, null) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                )
                if (songs.isEmpty()) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(16.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text("No songs match \"${query.trim()}\"", style = MaterialTheme.typography.titleMedium)
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 96.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(songs, key = { it.id }) { info ->
                            SongRow(
                                info = info,
                                cloud = state.isCloud(info.id),
                                favorite = state.repository.isFavorite(info.id),
                                onFav = {
                                    state.repository.setFavorite(info.id, !state.repository.isFavorite(info.id))
                                    refresh++
                                },
                                onPractice = { onPractice(info.id) },
                            onEdit = { onEdit(info.id) },
                            onRename = {
                                renameText = info.title
                                renameTarget = info
                            },
                            onExport = {
                                scope.launch {
                                    attempt {
                                        val bytes = api.downloadSongMidi(info.id)
                                        val safe = info.title.replace(Regex("[^A-Za-z0-9_ -]+"), "_").replace(" ", "_")
                                        val file = File(context.cacheDir, "exports/${safe}.mid").apply {
                                            parentFile?.mkdirs()
                                            writeBytes(bytes)
                                        }
                                        val uri = androidx.core.content.FileProvider.getUriForFile(
                                            context,
                                            "com.notecoach.app.fileprovider",
                                            file,
                                        )
                                        val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                            type = "audio/midi"
                                            putExtra(android.content.Intent.EXTRA_STREAM, uri)
                                            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        context.startActivity(android.content.Intent.createChooser(send, "Export ${info.title}"))
                                    }.onFailure { syncError = it.message ?: "Export failed" }
                                }
                            },
                            onDelete = { pendingDelete = info },
                        )
                    }
                }
                }
            }
        }
    }

    pendingDelete?.let { info ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("Delete \"${info.title}\"?") },
            text = {
                Text(
                    if (state.isCloud(info.id)) {
                        "This removes it from your library and the cloud library."
                    } else {
                        "This removes the song from your library."
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val id = info.id
                    pendingDelete = null
                    scope.launch {
                        if (state.isCloud(id)) runCatching { api.deleteSong(id) }
                        state.repository.delete(id)
                        refresh++
                    }
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("Cancel") }
            },
        )
    }

    renameTarget?.let { info ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Rename song") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    label = { Text("Title") },
                )
            },
            confirmButton = {
                TextButton(enabled = renameText.isNotBlank(), onClick = {
                    val id = info.id
                    val newTitle = renameText.trim()
                    renameTarget = null
                    scope.launch {
                        if (state.isCloud(id)) runCatching { api.renameSong(id, newTitle) }
                        state.repository.rename(id, newTitle)
                        refresh++
                    }
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun SongRow(
    info: ReferenceInfo,
    cloud: Boolean,
    favorite: Boolean,
    onFav: () -> Unit,
    onPractice: () -> Unit,
    onEdit: () -> Unit,
    onRename: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.MusicNote, null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        info.title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (cloud) {
                        Icon(
                            Icons.Default.CloudDone,
                            "From cloud library",
                            modifier = Modifier.padding(start = 6.dp).size(16.dp),
                            tint = MaterialTheme.colorScheme.secondary,
                        )
                    }
                }
                Text(
                    "${info.meterLabel} · ${info.noteCount} notes",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onFav) {
                Icon(
                    if (favorite) Icons.Default.Star else Icons.Default.StarBorder,
                    if (favorite) "Unfavorite" else "Favorite",
                    tint = if (favorite) Color(0xFFF5A623) else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onPractice) {
                Icon(Icons.Default.GraphicEq, "Practice", tint = MaterialTheme.colorScheme.secondary)
            }
            var menuOpen by remember { mutableStateOf(false) }
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(Icons.Default.MoreVert, "More actions")
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text("Edit notes") },
                        leadingIcon = { Icon(Icons.Default.Edit, null) },
                        onClick = { menuOpen = false; onEdit() },
                    )
                    DropdownMenuItem(
                        text = { Text("Rename") },
                        leadingIcon = { Icon(Icons.Default.Create, null) },
                        onClick = { menuOpen = false; onRename() },
                    )
                    DropdownMenuItem(
                        text = { Text("Export MIDI") },
                        leadingIcon = { Icon(Icons.Default.IosShare, null) },
                        onClick = { menuOpen = false; onExport() },
                    )
                    DropdownMenuItem(
                        text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                        leadingIcon = { Icon(Icons.Default.Delete, null, tint = MaterialTheme.colorScheme.error) },
                        onClick = { menuOpen = false; onDelete() },
                    )
                }
            }
        }
    }
}

/**
 * Card showing a conversion the server is still working on. It survives app
 * restarts and even reinstalls: the job id + title are persisted, and progress
 * is polled from the server directly, so the card comes back anytime the user
 * returns. When it finishes, the song is cached into the library right here.
 * Also adopts any conversion the server still has running that wasn't started
 * by this phone (e.g. knocked out by a reinstall midway).
 */
@Composable
private fun ActiveConversionCard(
    api: com.notecoach.app.net.ApiClient,
    state: AppState,
    onSaved: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val live by ConversionStatus.current.collectAsState()
    var jobId by remember { mutableStateOf<String?>(null) }
    var title by remember { mutableStateOf("") }
    var pages by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    var suppressing by remember { mutableStateOf(false) }

    fun adopt(id: String, t: String, total: Int) {
        jobId = id
        title = t
        note = null
        suppressing = false
    }

    fun cancel() {
        val id = jobId
        if (id != null) {
            suppressing = true
            scope.launch {
                runCatching { api.cancelSongJob(id) }
                state.clearPendingJob()
                ConversionStatus.clear()
                jobId = null
                pages = null
                note = "Cancelled."
            }
        }
    }

    LaunchedEffect(api.baseUrl, api.apiKey) {
        while (isActive) {
            val persisted = state.pendingJobId()
            if (persisted != null && persisted != jobId) {
                adopt(persisted, state.pendingTitle, state.pendingTotal)
            }
            val id = jobId
            if (id != null) {
                attempt { api.songJob(id) }
                    .onSuccess { r ->
                        pages = r.pagesDone?.let { d -> r.pagesTotal?.let { t -> d to t } }
                        val sid = r.songId
                        when {
                            r.status == "done" && sid != null -> {
                                attempt { api.cloudSong(sid) }
                                    .onSuccess { song ->
                                        state.cacheCloud(
                                            ReferenceScore(
                                                title = song.title,
                                                bpm = song.bpm,
                                                notes = song.notes,
                                                beatsPerBar = song.beatsPerBar,
                                                beatUnit = song.beatUnit,
                                            ),
                                            sid,
                                        )
                                        note = "Converted — \"${song.title}\" added to your library."
                                        onSaved()
                                    }
                                    .onFailure { note = "Converted, but could not be cached: ${it.message}" }
                                state.clearPendingJob()
                                ConversionStatus.clear()
                                jobId = null
                                pages = null
                            }
                            r.status == "cancelled" || r.status == "wrong_job_state" -> {
                                if (!suppressing) {
                                    state.clearPendingJob()
                                    ConversionStatus.clear()
                                    jobId = null
                                    pages = null
                                    note = null
                                }
                            }
                            r.status == "error" -> {
                                state.clearPendingJob()
                                ConversionStatus.clear()
                                jobId = null
                                pages = null
                                note = "Conversion failed: ${r.error ?: "unknown error"}"
                            }
                        }
                    }
                    .onFailure { e ->
                        // Give up only when the server genuinely doesn't know the
                        // job (pruned/never existed). A dropped connection must not
                        // abandon a conversion that is still running.
                        val code = (e as? com.notecoach.shared.net.ApiException)?.code
                        if (code == 404 || code == 410) {
                            state.clearPendingJob()
                            jobId = null
                            pages = null
                        }
                    }
            } else {
                // Nothing persisted for this phone, but the server may still be
                // running a job (e.g. it was started by a previous install).
                val orphan = attempt { api.activeJobs() }.getOrElse { emptyList() }.firstOrNull()
                if (orphan != null) {
                    state.setPendingJob(orphan.title, orphan.pagesTotal ?: 0, orphan.id)
                    adopt(orphan.id, orphan.title, orphan.pagesTotal ?: 0)
                    continue
                }
            }
            // Fast while something is actually converting; a slow heartbeat when
            // idle, just enough to adopt a job started elsewhere (the old loop
            // polled the server every 2.5 s forever — ~86,000 requests a day).
            delay(if (jobId != null || live != null) 2500L else 15_000L)
        }
    }

    // A terminal note ("Cancelled.", "Conversion failed.") otherwise stays on
    // screen until the user leaves Home; let it fade itself out.
    LaunchedEffect(note, jobId) {
        if (note != null && jobId == null) {
            kotlinx.coroutines.delay(5000)
            note = null
        }
    }

    if (jobId == null && live == null && note == null) return
    Card(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.CloudDone, null, tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f).padding(start = 8.dp)) {
                    Text("Converting", style = MaterialTheme.typography.titleSmall)
                    if (title.isNotBlank()) {
                        Text(title, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                }
                val cancelId = jobId ?: ConversionStatus.jobId
                if (cancelId != null) {
                    TextButton(onClick = { cancel() }) { Text("Cancel", color = MaterialTheme.colorScheme.error) }
                }
            }
            val showLive = live
            val barPages = if (showLive != null) showLive.page to showLive.total else pages
            if (barPages != null && barPages.second > 0) {
                LinearProgressIndicator(progress = { (barPages.first.toFloat() / barPages.second).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                Text("Page ${barPages.first} of ${barPages.second}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            note?.let {
                Text(it, style = MaterialTheme.typography.bodySmall,
                    color = if (it.startsWith("Conversion failed")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary)
            }
        }
    }
}