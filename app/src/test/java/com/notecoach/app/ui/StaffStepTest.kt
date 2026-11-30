package com.notecoach.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The staff view positions every notehead from [staffStep], so the mapping has
 * to agree with the engraving rules: one step per letter name, sharps sitting
 * on their natural neighbour's step, middle C at 0.
 */
class StaffStepTest {

    @Test
    fun middleCIsStepZero() {
        assertEquals(0, staffStep(60))
    }

    @Test
    fun letterNamesAdvanceOneStepEach() {
        // C4 D4 E4 F4 G4 A4 B4 C5
        val steps = listOf(60, 62, 64, 65, 67, 69, 71, 72).map(::staffStep)
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6, 7), steps)
    }

    @Test
    fun sharpsShareTheStepOfTheirNaturalNeighbour() {
        assertEquals(staffStep(60), staffStep(61)) // C / C#
        assertEquals(staffStep(65), staffStep(66)) // F / F#
        assertEquals(staffStep(67), staffStep(68)) // G / G#
    }

    @Test
    fun trebleStaffLinesLandOnEvenSteps() {
        // Bottom line E4 (64), then G4 B4 D5 F5.
        assertEquals(listOf(2, 4, 6, 8, 10), listOf(64, 67, 71, 74, 77).map(::staffStep))
    }

    @Test
    fun bassBottomLineIsG2() {
        assertEquals(-10, staffStep(43))
    }

    @Test
    fun anOctaveIsSevenSteps() {
        assertEquals(staffStep(60) + 7, staffStep(72))
        assertEquals(staffStep(43) + 7, staffStep(55))
    }
}
