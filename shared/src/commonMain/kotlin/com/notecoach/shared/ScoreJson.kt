package com.notecoach.shared

import com.notecoach.shared.model.NoteEvent
import com.notecoach.shared.model.ReferenceScore
import com.notecoach.shared.model.TempoSegment
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Parses the app's on-disk ReferenceScore JSON format — the same shape both
 * platforms store, so either can read the other's library files.
 */
fun parseReferenceScoreJson(text: String): ReferenceScore? = try {
    val o = Json.parseToJsonElement(text).jsonObject
    val notes = o["notes"]?.jsonArray?.map { n ->
        val e = n.jsonObject
        NoteEvent(
            midi = e["midi"]!!.jsonPrimitive.content.toInt(),
            startMs = e["start"]!!.jsonPrimitive.content.toDouble(),
            durationMs = e["dur"]!!.jsonPrimitive.content.toDouble(),
            velocity = e["vel"]?.jsonPrimitive?.content?.toIntOrNull() ?: 80,
        )
    } ?: emptyList()
    ReferenceScore(
        title = o["title"]?.jsonPrimitive?.content ?: "Untitled",
        bpm = o["bpm"]?.jsonPrimitive?.content?.toIntOrNull() ?: 100,
        notes = notes,
        beatsPerBar = o["beats_per_bar"]?.jsonPrimitive?.content?.toIntOrNull() ?: 4,
        beatUnit = o["beat_unit"]?.jsonPrimitive?.content?.toIntOrNull() ?: 4,
        ppq = o["ppq"]?.jsonPrimitive?.content?.toIntOrNull() ?: 480,
        tempoMap = o["tempo_map"]?.jsonArray?.map { t ->
            val e = t.jsonObject
            TempoSegment(
                startTick = e["start_tick"]!!.jsonPrimitive.content.toLong(),
                microsPerQuarter = e["micros_per_quarter"]!!.jsonPrimitive.content.toInt(),
            )
        } ?: emptyList(),
    )
} catch (_: Exception) {
    null
}

/** Serialises a [ReferenceScore] to the on-disk JSON format. */
fun referenceScoreToJson(score: ReferenceScore): String {
    val notes = kotlinx.serialization.json.buildJsonArray {
        for (n in score.notes) {
            add(
                kotlinx.serialization.json.buildJsonObject {
                    put("midi", kotlinx.serialization.json.JsonPrimitive(n.midi))
                    put("start", kotlinx.serialization.json.JsonPrimitive(n.startMs))
                    put("dur", kotlinx.serialization.json.JsonPrimitive(n.durationMs))
                    put("vel", kotlinx.serialization.json.JsonPrimitive(n.velocity))
                },
            )
        }
    }
    return kotlinx.serialization.json.buildJsonObject {
        put("title", kotlinx.serialization.json.JsonPrimitive(score.title))
        put("bpm", kotlinx.serialization.json.JsonPrimitive(score.bpm))
        put("notes", notes)
        put("beats_per_bar", kotlinx.serialization.json.JsonPrimitive(score.beatsPerBar))
        put("beat_unit", kotlinx.serialization.json.JsonPrimitive(score.beatUnit))
        put("ppq", kotlinx.serialization.json.JsonPrimitive(score.ppq))
        if (score.tempoMap.isNotEmpty()) {
            put(
                "tempo_map",
                kotlinx.serialization.json.buildJsonArray {
                    for (t in score.tempoMap) {
                        add(
                            kotlinx.serialization.json.buildJsonObject {
                                put("start_tick", kotlinx.serialization.json.JsonPrimitive(t.startTick))
                                put("micros_per_quarter", kotlinx.serialization.json.JsonPrimitive(t.microsPerQuarter))
                            },
                        )
                    }
                },
            )
        }
    }.toString()
}
