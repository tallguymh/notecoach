package com.notecoach.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cable
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.notecoach.app.AppState
import com.notecoach.shared.net.normalizeBaseUrl
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(state: AppState, onBack: () -> Unit, onTune: () -> Unit = {}) {
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf(state.apiUrl) }
    var key by remember { mutableStateOf(state.apiKey) }
    var keyVisible by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }

    fun save() {
        state.apiUrl = url
        state.apiKey = key
    }

    fun test() {
        save()
        testing = true
        testResult = null
        scope.launch {
            val client = com.notecoach.app.net.ApiClient(url, key)
            testResult = when {
                !client.isConfigured -> "Enter a server URL first — e.g. http://192.168.1.113:8788"
                client.health() -> "Connected ✓  ($url)"
                else -> "Cannot reach the API at ${normalizeBaseUrl(url)}"
            }
            testing = false
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("Transcription API", style = MaterialTheme.typography.titleMedium)
            Text(
                "The NoteCoach practice service runs Basic Pitch transcription and grades your take. Point this at your self-hosted server.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // One-tap local server: with the backend running on this Mac
            // (see deploy/README.md) and `adb reverse tcp:8788 tcp:8788`, the phone
            // reaches it at localhost — no cloud, no cost.
            OutlinedButton(
                onClick = { url = "http://localhost:8788" },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Default.Cable, null)
                Text("  Use local server (this Mac, via USB)")
            }
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text("Server URL") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = key,
                onValueChange = { key = it },
                label = { Text("API key") },
                singleLine = true,
                visualTransformation = if (keyVisible) androidx.compose.ui.text.input.VisualTransformation.None
                else PasswordVisualTransformation(),
                trailingIcon = {
                    androidx.compose.material3.TextButton(onClick = { keyVisible = !keyVisible }) {
                        Text(if (keyVisible) "Hide" else "Show")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )

            Button(onClick = ::test, enabled = !testing, modifier = Modifier.fillMaxWidth()) {
                if (testing) {
                    CircularProgressIndicator(Modifier.padding(end = 8.dp))
                    Text("Testing…")
                } else {
                    Text("Save & test connection")
                }
            }

            testResult?.let { r ->
                val ok = r.startsWith("Connected")
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = if (ok) Green.copy(alpha = 0.16f) else Red.copy(alpha = 0.16f),
                    ),
                ) {
                    Text(r, modifier = Modifier.padding(14.dp))
                }
            }

            Text("Your instrument", style = MaterialTheme.typography.titleMedium)
            val baseline = remember { state.tuning.loadOrNull() }
            Text(
                if (baseline == null) {
                    "No baseline yet. Recording how your piano actually sounds makes " +
                        "note detection accurate even when it's out of tune."
                } else {
                    "Baseline active: ${baseline.anchors.size} keys · " +
                        SimpleDateFormat("MMM d, HH:mm", Locale.US).format(Date(baseline.createdAtMs))
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = onTune, modifier = Modifier.fillMaxWidth()) {
                Text(if (baseline == null) "Tune to your piano" else "Retake baseline")
            }
        }
    }
}

private val Green = androidx.compose.ui.graphics.Color(0xFF4ADE80)
private val Red = androidx.compose.ui.graphics.Color(0xFFFF6B6B)