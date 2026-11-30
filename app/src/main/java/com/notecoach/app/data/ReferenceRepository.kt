package com.notecoach.app.data

import android.content.Context
import com.notecoach.shared.model.NoteEvent
import com.notecoach.shared.model.ReferenceScore
import com.notecoach.shared.model.TempoSegment
import com.notecoach.shared.model.meterLabelOf
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

fun ReferenceScore.toJsonObject(): JSONObject {
    val arr = JSONArray()
    notes.forEach { arr.put(it.toNoteJson()) }
    val tempos = JSONArray()
    tempoMap.forEach { tempos.put(JSONObject().put("t", it.startTick).put("us", it.microsPerQuarter)) }
    return JSONObject()
        .put("title", title)
        .put("bpm", bpm)
        .put("beats_per_bar", beatsPerBar)
        .put("beat_unit", beatUnit)
        .put("ppq", ppq)
        .put("tempo_map", tempos)
        .put("notes", arr)
}

fun NoteEvent.toNoteJson(): JSONObject =
    JSONObject().put("midi", midi).put("start", startMs).put("dur", durationMs).put("vel", velocity)

fun referenceScoreFromJson(o: JSONObject): ReferenceScore {
    val notes = run {
        val arr = o.getJSONArray("notes")
        (0 until arr.length()).map { i ->
            val n = arr.getJSONObject(i)
            NoteEvent(n.getInt("midi"), n.getDouble("start"), n.getDouble("dur"), n.optInt("vel", 80))
        }
    }
    val tempos = run {
        val arr = o.optJSONArray("tempo_map") ?: return@run emptyList()
        (0 until arr.length()).map { i ->
            val t = arr.getJSONObject(i)
            TempoSegment(t.getLong("t"), t.getInt("us"))
        }
    }
    return ReferenceScore(
        title = o.getString("title"),
        bpm = o.getInt("bpm"),
        notes = notes,
        // Songs saved before time signatures existed default to 4/4.
        beatsPerBar = o.optInt("beats_per_bar", 4).coerceIn(1, 32),
        beatUnit = o.optInt("beat_unit", 4).coerceIn(1, 32),
        ppq = o.optInt("ppq", 480).coerceAtLeast(1),
        tempoMap = tempos,
    )
}

data class ReferenceInfo(
    val id: String,
    val title: String,
    val noteCount: Int,
    val updatedMs: Long,
    val cloud: Boolean = false,
    // Songs saved before time signatures existed default to 4/4.
    val beatsPerBar: Int = 4,
    val beatUnit: Int = 4,
) {
    val meterLabel: String get() = meterLabelOf(beatsPerBar, beatUnit)
}

/** Persists reference scores as JSON files under filesDir/references.
 *  Cloud-library songs are cached here under their server id (marked with a
 *  `.cloud` marker so edits can be pushed back up). */
class ReferenceRepository(private val dir: File) {
    constructor(context: android.content.Context) : this(File(context.filesDir, "references"))

    fun save(score: ReferenceScore, id: String? = null): String {
        dir.mkdirs()
        val uid = id ?: UUID.randomUUID().toString()
        require(isValidId(uid)) { "Invalid reference id: $uid" }
        val file = referenceFile(uid)
        // Write to a temp file then rename so a crash mid-write can't leave a
        // truncated/corrupt song that later fails to load.
        val tmp = File(dir, "$uid.json.tmp")
        tmp.writeText(score.sorted().toJsonObject().toString())
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText())
            tmp.delete()
        }
        return uid
    }

    /** Save a song fetched from the cloud library, keeping its server id. */
    fun saveCloud(score: ReferenceScore, id: String): String {
        val uid = save(score, id)
        File(dir, "$uid.cloud").writeText("1")
        return uid
    }

    // Ids ultimately come from the (user-configurable) server; every method
    // that interpolates an id into a file path must reject anything that
    // could escape this directory (e.g. "../..") rather than trust it.
    fun has(id: String): Boolean = isValidId(id) && referenceFile(id).exists()

    fun isCloud(id: String): Boolean = isValidId(id) && File(dir, "$id.cloud").exists()

    fun clearCloud(id: String) {
        if (!isValidId(id)) return
        File(dir, "$id.cloud").delete()
    }

    fun load(id: String): ReferenceScore {
        require(isValidId(id)) { "Invalid reference id: $id" }
        val text = referenceFile(id).readText()
        return referenceScoreFromJson(JSONObject(text))
    }

    /** Like [load] but returns null instead of throwing for a missing/corrupt song. */
    fun loadOrNull(id: String): ReferenceScore? = runCatching { load(id) }.getOrNull()

    private fun isValidId(id: String): Boolean =
        id.isNotEmpty() && id.length <= 128 && id.all { it.isLetterOrDigit() || it == '-' || it == '_' }

    fun list(): List<ReferenceInfo> {
        if (!dir.exists()) return emptyList()
        return dir.listFiles()
            ?.filter { it.extension == "json" }
            ?.mapNotNull { f ->
                runCatching {
                    val o = JSONObject(f.readText())
                    ReferenceInfo(
                        id = f.nameWithoutExtension,
                        title = o.optString("title", f.nameWithoutExtension),
                        noteCount = o.optJSONArray("notes")?.length() ?: 0,
                        updatedMs = f.lastModified(),
                        cloud = File(dir, "${f.nameWithoutExtension}.cloud").exists(),
                        beatsPerBar = o.optInt("beats_per_bar", 4).coerceIn(1, 32),
                        beatUnit = o.optInt("beat_unit", 4).coerceIn(1, 32),
                    )
                }.getOrNull()
            }
            ?.sortedByDescending { it.updatedMs }
            ?: emptyList()
    }

    fun delete(id: String) {
        if (!isValidId(id)) return
        referenceFile(id).delete()
        clearCloud(id)
        setFavorite(id, false)
    }

    /** Rename a song locally (keeps its id and cloud marker). */
    fun rename(id: String, newTitle: String) {
        val score = load(id)
        save(score.copy(title = newTitle), id)
    }

    fun setFavorite(id: String, on: Boolean) {
        if (!isValidId(id)) return
        val f = File(dir, "$id.fav")
        if (on) f.writeText("1") else f.delete()
    }

    fun isFavorite(id: String): Boolean = isValidId(id) && File(dir, "$id.fav").exists()

    private fun referenceFile(id: String): File = File(dir, "$id.json")
}