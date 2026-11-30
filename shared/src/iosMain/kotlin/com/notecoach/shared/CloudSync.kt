package com.notecoach.shared

import com.notecoach.shared.model.ReferenceScore
import com.notecoach.shared.net.ApiClient
import platform.Foundation.NSUserDefaults

/**
 * Server settings — read from the same NSUserDefaults keys the Swift Settings
 * screen writes ("api_url" / "api_key"). No URL or secret is compiled into the
 * app anymore; both default to empty until the user configures a server.
 */
object Defaults {
    val apiUrl: String
        get() = NSUserDefaults.standardUserDefaults.stringForKey("api_url")?.trimEnd('/') ?: ""
    val apiKey: String
        get() = NSUserDefaults.standardUserDefaults.stringForKey("api_key")?.trim() ?: ""
}

/** Sync the cloud library into a local JSON store; returns what changed. */
suspend fun syncCloudLibrary(store: (ReferenceScore, String) -> Unit): Pair<Int, String?> {
    val api = ApiClient(Defaults.apiUrl, Defaults.apiKey)
    val remote = api.songs()
    var added = 0
    var error: String? = null
    for (s in remote) {
        val song = api.cloudSong(s.id)
        store(
            ReferenceScore(
                title = song.title,
                bpm = song.bpm,
                notes = song.notes,
                beatsPerBar = song.beatsPerBar,
                beatUnit = song.beatUnit,
            ),
            s.id,
        )
        added++
    }
    return added to error
}
