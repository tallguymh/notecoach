package com.notecoach.shared.audio

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Baseline of how one instrument (e.g. a specific piano) actually sounds:
 * for each captured key, how far it deviates from equal temperament (cents)
 * and how clearly the detector locks onto it.
 *
 * Live listening corrects detected pitches with this profile, so a key that
 * sits +40 cents sharp still bins to the right note instead of flipping to
 * the neighbour — which is what makes following work on out-of-tune pianos.
 *
 * Only sparse anchors are captured (quick ~6 keys or full ~22 white keys);
 * values in between are interpolated, held flat beyond the ends. The JSON
 * format matches what the app has always stored on disk ({"name","created",
 * "anchors":[{"k","c","q"}]}) so existing profiles keep loading.
 */
data class TuningProfile(
    val name: String,
    val createdAtMs: Long,
    val anchors: Map<Int, Anchor>,
) {
    data class Anchor(val centsDev: Double, val clarity: Double)

    init {
        require(anchors.isNotEmpty()) { "Tuning profile needs at least one anchor" }
    }

    /** Measured detune in cents at [midi] (interpolated between anchors). */
    fun centsAt(midi: Double): Double {
        val sorted = anchors.keys.sorted()
        val first = sorted.first()
        val last = sorted.last()
        if (midi <= first) return anchors.getValue(first).centsDev
        if (midi >= last) return anchors.getValue(last).centsDev
        for (i in 0 until sorted.size - 1) {
            val a = sorted[i]
            val b = sorted[i + 1]
            if (midi in a.toDouble()..b.toDouble()) {
                val t = (midi - a) / (b - a)
                return anchors.getValue(a).centsDev * (1 - t) + anchors.getValue(b).centsDev * t
            }
        }
        return anchors.getValue(last).centsDev
    }

    /** Map a raw equal-tempered reading onto this instrument's actual keys. */
    fun correct(rawMidi: Double): Double = rawMidi - centsAt(rawMidi) / 100.0

    /**
     * Clarity threshold for live detection: below what this instrument was
     * measured with (minus margin) we would be rejecting valid notes.
     * Kept within sane bounds for noisy rooms / other instruments.
     */
    val clarityFloor: Float
        get() = (anchors.values.minOf { it.clarity } - 0.12).coerceIn(0.45, 0.8).toFloat()

    fun toJson(): String = JsonObject(
        mapOf(
            "name" to Json.toJsonPrimitiveSafe(name),
            "created" to kotlinx.serialization.json.JsonPrimitive(createdAtMs),
            "anchors" to kotlinx.serialization.json.buildJsonArray {
                anchors.entries.sortedBy { it.key }.forEach { (k, a) ->
                    add(
                        JsonObject(
                            mapOf(
                                "k" to kotlinx.serialization.json.JsonPrimitive(k),
                                "c" to kotlinx.serialization.json.JsonPrimitive(a.centsDev),
                                "q" to kotlinx.serialization.json.JsonPrimitive(a.clarity),
                            ),
                        ),
                    )
                }
            },
        ),
    ).toString()

    companion object {
        /** Quick baseline: one octave-spanning handful of keys, ~1 minute. */
        fun quickTargets(): List<Int> = listOf(48, 52, 55, 60, 64, 67)

        /** Full baseline: every white key C3..C6, a few minutes. */
        fun fullTargets(): List<Int> = (48..84).filter { (it % 12) in intArrayOf(0, 2, 4, 5, 7, 9, 11).asIterable() }

        fun fromJson(text: String): TuningProfile {
            val o = Json.parseToJsonElement(text).jsonObject
            val arr = o["anchors"]?.jsonArray ?: error("no anchors")
            val anchors = LinkedHashMap<Int, Anchor>()
            for (el in arr) {
                val a = el.jsonObject
                anchors[a["k"]!!.jsonPrimitive.content.toInt()] =
                    Anchor(a["c"]!!.jsonPrimitive.content.toDouble(), a["q"]!!.jsonPrimitive.content.toDouble())
            }
            return TuningProfile(
                name = o["name"]?.jsonPrimitive?.content ?: "Piano baseline",
                createdAtMs = o["created"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
                anchors = anchors,
            )
        }
    }
}

/** Small helper so the serializer never trips on exotic characters in names. */
private fun Json.toJsonPrimitiveSafe(s: String) = kotlinx.serialization.json.JsonPrimitive(s)
