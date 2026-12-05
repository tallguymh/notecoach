package com.notecoach.app

import android.content.Context
import com.notecoach.app.data.ReferenceRepository
import com.notecoach.app.data.TuningRepository
import com.notecoach.shared.model.ReferenceScore

/** Shared state for the app: on-device reference cache plus server settings. */
class AppState(context: Context) {
    val repository = ReferenceRepository(context.applicationContext)
    val tuning = TuningRepository(context.applicationContext.filesDir)
    private val prefs = context.applicationContext.getSharedPreferences("notecoach", Context.MODE_PRIVATE)

    // Defaults are empty in the public build (no compiled-in server URL or key,
    // so the shipped app cannot grant access to anyone's self-hosted server).
    // Personal builds can pre-fill them at compile time with:
    //   ./gradlew :app:assembleDebug -PnotecoachApiUrl=... -PnotecoachApiKey=...
    var apiUrl: String
        get() = prefs.getString("api_url", BuildConfig.DEFAULT_API_URL) ?: BuildConfig.DEFAULT_API_URL
        set(value) = prefs.edit().putString("api_url", value.trim().trimEnd('/')).apply()

    var apiKey: String
        get() = prefs.getString("api_key", BuildConfig.DEFAULT_API_KEY) ?: BuildConfig.DEFAULT_API_KEY
        set(value) = prefs.edit().putString("api_key", value.trim()).apply()

    /** Remembered song title, pre-filled on the import screen. */
    var defaultTitle: String
        get() = prefs.getString("default_title", "") ?: ""
        set(value) = prefs.edit().putString("default_title", value.trim()).apply()

    /** Remembered tempo for the next import (OMR reads notes, not tempo). */
    var defaultBpm: Int
        get() = (prefs.getInt("default_bpm", 120)).coerceIn(20, 400)
        set(value) = prefs.edit().putInt("default_bpm", value.coerceIn(20, 400)).apply()

    // ----- in-flight conversion, persisted so a reinstall or app restart can't lose it -----

    /** Job id of the conversion currently running server-side, or null-ish when none. */
    fun pendingJobId(): String? =
        prefs.getString("pending_job_id", "")?.takeIf { it.isNotEmpty() }

    val pendingTitle: String
        get() = prefs.getString("pending_title", "") ?: ""

    val pendingTotal: Int
        get() = prefs.getInt("pending_total", 0)

    val hasPendingJob: Boolean
        get() = pendingJobId() != null

    fun setPendingJob(title: String, total: Int, jobId: String?) {
        prefs.edit()
            .putString("pending_job_id", jobId ?: "")
            .putString("pending_title", title)
            .putInt("pending_total", total)
            .putLong("pending_at", System.currentTimeMillis())
            .apply()
    }

    fun clearPendingJob() {
        prefs.edit()
            .remove("pending_job_id")
            .remove("pending_title")
            .remove("pending_total")
            .remove("pending_at")
            .apply()
    }

    // One cached client per (url, key): the client holds the demo server's
    // single-session id, so recreating it per call would re-acquire a new
    // session every time and lock itself out (server answers 409 in_use).
    private var cachedClient: com.notecoach.app.net.ApiClient? = null
    private var cachedUrl: String = "\u0000"
    private var cachedKey: String = "\u0000"

    /** Stable id for this install, persisted across process restarts. Sent on
     *  session acquire so a restarted app re-attaches to its own demo slot. */
    val deviceId: String by lazy {
        prefs.getString("device_id", null) ?: java.util.UUID.randomUUID().toString()
            .also { prefs.edit().putString("device_id", it).apply() }
    }

    fun apiClient(): com.notecoach.app.net.ApiClient {
        val url = apiUrl
        val key = apiKey
        val c = cachedClient
        if (c != null && cachedUrl == url && cachedKey == key) return c
        val fresh = com.notecoach.app.net.ApiClient(url, key, deviceId)
        cachedClient = fresh
        cachedUrl = url
        cachedKey = key
        return fresh
    }

    /** True if [id] was fetched from (and remains editable on) the cloud library. */
    fun isCloud(id: String): Boolean = repository.isCloud(id)

    /** Cache a cloud song locally under its server id so practice/editor work offline. */
    fun cacheCloud(score: ReferenceScore, id: String): String = repository.saveCloud(score, id)


    var streak: Int
        get() = prefs.getInt("streak", 0)
        set(value) = prefs.edit().putInt("streak", value).apply()

    /** Diagnostics recording stays armed across screens and sessions: a lost
     *  real-piano capture taught us the toggle must persist. */
    var diagRecording: Boolean
        get() = prefs.getBoolean("diag_recording", false)
        set(value) = prefs.edit().putBoolean("diag_recording", value).apply()

    var onboardingSeen: Boolean
        get() = prefs.getBoolean("onboarding_seen", false)
        set(value) = prefs.edit().putBoolean("onboarding_seen", value).apply()

    var practiceTipSeen: Boolean
        get() = prefs.getBoolean("practice_tip_seen", false)
        set(value) = prefs.edit().putBoolean("practice_tip_seen", value).apply()

    /** Practice mode across sessions: per-note checking (true) or silent
     *  following with drift alerts (false). Resets to checking by default. */
    var strictChecking: Boolean
        get() = prefs.getBoolean("strict_checking", true)
        set(value) = prefs.edit().putBoolean("strict_checking", value).apply()

    var lastPracticeDate: Long
        get() = prefs.getLong("last_practice_date", 0)
        set(value) = prefs.edit().putLong("last_practice_date", value).apply()
}