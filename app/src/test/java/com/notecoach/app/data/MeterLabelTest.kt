package com.notecoach.app.data

import com.notecoach.shared.model.COMMON_METERS
import com.notecoach.shared.model.NoteEvent
import com.notecoach.shared.model.ReferenceScore
import com.notecoach.shared.model.meterLabelOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MeterLabelTest {

    @Test
    fun formatsMeterAsBeatsOverUnit() {
        assertEquals("3/4", meterLabelOf(3, 4))
        assertEquals("6/8", meterLabelOf(6, 8))
        assertEquals("4/4", meterLabelOf(4, 4))
    }

    @Test
    fun clampsNonsenseValuesSoDisplayNeverBreaks() {
        assertEquals("1/1", meterLabelOf(0, 0))
        assertEquals("32/32", meterLabelOf(99, 99))
        assertEquals("1/1", meterLabelOf(-5, -5))
    }

    @Test
    fun scoreAndLibraryRowAgreeOnTheLabel() {
        val score = ReferenceScore("Waltz", 120, listOf(NoteEvent(60, 0.0, 500.0)), beatsPerBar = 3, beatUnit = 4)
        assertEquals("3/4", score.meterLabel)

        val info = ReferenceInfo(id = "x", title = "Waltz", noteCount = 1, updatedMs = 0L, beatsPerBar = 3, beatUnit = 4)
        assertEquals("3/4", info.meterLabel)
        assertEquals("4/4", ReferenceInfo(id = "y", title = "Plain", noteCount = 0, updatedMs = 0L).meterLabel)
    }

    @Test
    fun commonMeterChoicesAreSane() {
        assertTrue(COMMON_METERS.contains(3 to 4))
        assertTrue(COMMON_METERS.contains(5 to 4))
        assertEquals(COMMON_METERS.size, COMMON_METERS.distinct().size)
        COMMON_METERS.forEach { (b, u) ->
            assertTrue("beats out of range: $b", b in 1..32)
            assertTrue("beat unit not a note value: $u", u in listOf(1, 2, 4, 8, 16))
        }
    }
}
