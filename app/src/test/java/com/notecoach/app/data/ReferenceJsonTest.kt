package com.notecoach.app.data

import com.notecoach.shared.model.NoteEvent
import com.notecoach.shared.model.ReferenceScore
import com.notecoach.shared.model.TempoSegment
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ReferenceJsonTest {

    @Test
    fun timeSignatureSurvivesSaveAndLoad() {
        val score = ReferenceScore(
            title = "Waltz",
            bpm = 132,
            notes = listOf(NoteEvent(midi = 67, startMs = 0.0, durationMs = 454.5)),
            beatsPerBar = 3,
            beatUnit = 4,
        )

        val restored = referenceScoreFromJson(score.toJsonObject())

        assertEquals(3, restored.beatsPerBar)
        assertEquals(4, restored.beatUnit)
        assertEquals("Waltz", restored.title)
        assertEquals(1, restored.notes.size)
    }

    @Test
    fun legacyJsonWithoutTimeSignatureDefaultsToFourFour() {
        // Songs saved before the field existed: no beats_per_bar key at all.
        val legacy = JSONObject(
            """{"title":"Old","bpm":100,"notes":[{"midi":60,"start":0.0,"dur":500.0,"vel":80}]}""",
        )

        val restored = referenceScoreFromJson(legacy)

        assertEquals(4, restored.beatsPerBar)
        assertEquals(4, restored.beatUnit)
        assertEquals(1, restored.notes.size)
        assertEquals(60, restored.notes.first().midi)
    }

    @Test
    fun compoundMeterSurvivesSaveAndLoad() {
        val score = ReferenceScore("Jig", 120, emptyList(), beatsPerBar = 6, beatUnit = 8)
        val restored = referenceScoreFromJson(score.toJsonObject())
        assertEquals(6, restored.beatsPerBar)
        assertEquals(8, restored.beatUnit)
    }

    @Test
    fun jsonRoundTripPreservesTempoMap() {
        val map = listOf(TempoSegment(0, 60_000_000 / 65), TempoSegment(7680, 60_000_000 / 29))
        val original = ReferenceScore(
            "Cloud", 65, listOf(NoteEvent(60, 0.0, 500.0)),
            ppq = 960, tempoMap = map,
        )
        val back = referenceScoreFromJson(original.toJsonObject())
        assertEquals(960, back.ppq)
        assertEquals(map, back.tempoMap)
    }
}
