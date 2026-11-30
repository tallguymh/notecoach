package com.notecoach.app.data

import com.notecoach.shared.audio.TuningProfile
import java.io.File

/** Persists the active instrument baseline as JSON under filesDir/tuning. */
class TuningRepository(private val filesDir: File) {
    private val dir = File(filesDir, "tuning")
    private val file = File(dir, "active.json")

    fun save(profile: TuningProfile) {
        dir.mkdirs()
        // temp file + rename so a crash mid-write can't corrupt the baseline
        val tmp = File(dir, "active.json.tmp")
        tmp.writeText(profile.toJson())
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
        }
    }

    fun loadOrNull(): TuningProfile? =
        if (!file.exists()) null
        else runCatching { TuningProfile.fromJson(file.readText()) }.getOrNull()

    fun clear() {
        file.delete()
    }
}
