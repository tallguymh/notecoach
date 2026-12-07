package com.notecoach.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.notecoach.app.AppState
import com.notecoach.shared.midi.MidiParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * "Search online": automated score fetching.
 *
 * MuseScore/PlayScore-style sources sit behind bot walls and licensing deals
 * and cannot be embedded; this uses Wikimedia Commons' official, stable search
 * API instead — every result is a public-domain MIDI file, i.e. exactly the
 * reference material memorisation practice wants (the classical canon).
 * Tap a result, it downloads, parses through the app's MIDI reader, and lands
 * in the editor for review.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OnlineSearchScreen(state: AppState, onDone: (String) -> Unit, onBack: () -> Unit) {
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<String>?>(null) }
    var searching by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun search() {
        val q = query.trim()
        if (q.isEmpty()) return
        searching = true
        error = null
        scope.launch(Dispatchers.IO) {
            val found = runCatching { Commons.searchMidis(q) }.getOrElse { emptyList() }
            withContext(Dispatchers.Main) {
                searching = false
                results = found
                if (found.isEmpty()) error = "No MIDI files matched \"$q\". Try the composer or a shorter title."
            }
        }
    }

    fun import(fileTitle: String) {
        importing = fileTitle
        error = null
        scope.launch(Dispatchers.IO) {
            runCatching {
                val bytes = Commons.downloadMidi(fileTitle)
                    ?: error("download returned no data")
                val score = MidiParser.parse(bytes, Commons.cleanName(fileTitle))
                val id = state.repository.save(score)
                withContext(Dispatchers.Main) { onDone(id) }
            }.onFailure {
                withContext(Dispatchers.Main) {
                    importing = null
                    error = "Import failed: ${it.message ?: it.javaClass.simpleName}"
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Search online") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "Public-domain MIDI scores from Wikimedia Commons. Search for the piece, " +
                    "tap a result, review it in the editor, practice.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Title or composer") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = { search() }, enabled = !searching && query.isNotBlank()) {
                    Icon(Icons.Default.Search, null)
                    Text("Search")
                }
            }

            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }

            if (searching) LinearProgressIndicator(Modifier.fillMaxWidth())

            importing?.let { title ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.padding(end = 12.dp))
                    Text("Importing ${Commons.cleanName(title)}…", fontWeight = FontWeight.SemiBold)
                }
            }

            val list = results
            if (list != null && importing == null) {
                if (list.isEmpty()) {
                    Text(
                        "Nothing found. Commons covers public-domain repertoire (Bach, Beethoven, " +
                            "Chopin…); for copyrighted pieces, import a MIDI file from the Import screen instead.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                // Plain Column, not LazyColumn: the outer Column already scrolls, and a
                // lazy list inside a scrollable parent crashes Compose (infinite height).
                Column(Modifier.fillMaxWidth()) {
                    list.forEach { title ->
                        Column(
                            Modifier.fillMaxWidth().clickable { import(title) }.padding(vertical = 10.dp),
                        ) {
                            Text(Commons.cleanName(title), fontWeight = FontWeight.Medium)
                            Text(
                                "MIDI · Wikimedia Commons (public domain)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Minimal client for Wikimedia Commons' official API (read-only, JSON). */
private object Commons {
    private const val API = "https://commons.wikimedia.org/w/api.php"
    private const val UA = "NoteCoach/1.0 (personal piano-practice app; offline hobby use)"
    private const val MAX_BYTES = 10 * 1024 * 1024

    fun searchMidis(query: String): List<String> {
        // filemime:audio/midi — "filetype:audio" matches .ogg/.wav recordings, not .mid files.
        val url = "$API?action=query&list=search&srsearch=" +
            URLEncoder.encode("$query filemime:audio/midi", "UTF-8") +
            "&srnamespace=6&srlimit=50&format=json"
        val body = httpText(url)
        val hits = JSONObject(body).optJSONObject("query")?.optJSONArray("search") ?: return emptyList()
        val out = ArrayList<String>()
        for (i in 0 until hits.length()) {
            val title = hits.optJSONObject(i)?.optString("title") ?: continue
            val low = title.lowercase()
            if (low.endsWith(".mid") || low.endsWith(".midi")) out.add(title)
        }
        return out
    }

    fun downloadMidi(fileTitle: String): ByteArray? {
        val url = "$API?action=query&titles=" +
            URLEncoder.encode(fileTitle, "UTF-8") +
            "&prop=imageinfo&iiprop=url&format=json"
        val body = httpText(url)
        val pages = JSONObject(body).optJSONObject("query")?.optJSONObject("pages") ?: return null
        val it = pages.keys()
        while (it.hasNext()) {
            val page = pages.getJSONObject(it.next())
            val info = page.optJSONArray("imageinfo") ?: continue
            val direct = info.optJSONObject(0)?.optString("url") ?: continue
            return httpBytes(direct.substringBefore("?"))
        }
        return null
    }

    fun cleanName(fileTitle: String): String =
        fileTitle.removePrefix("File:").substringBeforeLast('.')
            .replace('_', ' ').trim()

    private fun connect(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 20_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", UA)
        return c
    }

    private fun httpText(url: String): String =
        connect(url).inputStream.use { it.readBytes().toString(Charsets.UTF_8) }

    private fun httpBytes(url: String): ByteArray =
        connect(url).inputStream.use { it.readBytes().also { b -> check(b.size <= MAX_BYTES) { "file too large" } } }
}
