package com.notecoach.shared.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechCoreTest {

    private fun labels(r: ReciteResult) = r.verdicts.map { it.label }

    @Test
    fun allCorrect() {
        val r = matchRecitation("the quick brown fox jumps", "the quick brown fox jumps", listOf("the quick brown fox jumps"))
        assertEquals(1.0, r.summary.accuracy, 1e-9)
        assertTrue(r.verdicts.all { it.isOk })
    }

    @Test
    fun punctuationAndCaseIgnored() {
        val r = matchRecitation("Hello, world!", "hello world", listOf("Hello, world!"))
        assertEquals(1.0, r.summary.accuracy, 1e-9)
        assertEquals(listOf("hello", "world"), r.verdicts.map { it.refWord })
    }

    @Test
    fun substitution() {
        val r = matchRecitation("the quick brown fox jumps", "the quick brown cat jumps", listOf("the quick brown fox jumps"))
        val fox = r.verdicts.first { it.refWord == "fox" }
        assertEquals("substituted", fox.label)
        assertEquals("cat", fox.spokenWord)
        assertEquals(1, r.summary.substituted)
        assertEquals(4, r.summary.correct)
    }

    @Test
    fun missingWord() {
        val r = matchRecitation("the quick brown fox jumps", "the quick fox jumps", listOf("the quick brown fox jumps"))
        assertEquals("missing", r.verdicts.first { it.refWord == "brown" }.label)
        assertEquals(1, r.summary.missing)
    }

    @Test
    fun extraWord() {
        val r = matchRecitation("the quick brown fox jumps", "the quick brown fox clearly jumps", listOf("the quick brown fox jumps"))
        assertEquals(1, r.summary.extra)
        assertEquals("clearly", r.verdicts.first { it.label == "extra" }.spokenWord)
    }

    @Test
    fun lineCompletion() {
        val text = "one two three four five six"
        val r = matchRecitation(text, "one two three four five six", listOf("one two three", "four five six"))
        assertEquals(2, r.summary.linesTotal)
        assertEquals(2, r.summary.linesComplete)
        assertEquals(0, r.verdicts.first { it.refWord == "one" }.line)
        assertEquals(1, r.verdicts.first { it.refWord == "four" }.line)
    }

    @Test
    fun partialLineNotComplete() {
        val r = matchRecitation("one two three four", "one two three for", listOf("one two three", "four"))
        assertEquals(1, r.summary.linesComplete)
    }

    /**
     * Parity with `prototype/speech_matcher.py` on a real faster-whisper
     * transcript of the gettysburg_open fixture (spoken "Four score" heard as
     * "For four" -> one extra + one missing word, 45/46 correct, 2/3 lines).
     */
    @Test
    fun parityWithServerTranscript() {
        val lines = listOf(
            "Four score and seven years ago our fathers brought forth on this continent a new nation.",
            "Conceived in liberty and dedicated to the proposition that all men are created equal.",
            "Now we are engaged in a great civil war testing whether that nation can long endure.",
        )
        val transcript = "For four and seven years ago our fathers brought forth on this continent " +
            "a new nation, conceived in liberty and dedicated to the proposition that all men are " +
            "created equal, now we are engaged in a great civil war testing whether that nation can long endure."
        val r = matchRecitation(lines.joinToString(" "), transcript, lines)
        val s = r.summary
        assertEquals(46, s.totalRefWords)
        assertEquals(45, s.correct)
        assertEquals(0, s.substituted)
        assertEquals(1, s.missing)
        assertEquals(1, s.extra)
        assertEquals(0.978, s.accuracy, 0.001)
        assertEquals(3, s.linesTotal)
        assertEquals(2, s.linesComplete)
        assertEquals("score", r.verdicts.first { it.label == "missing" }.refWord)
        assertEquals("for", r.verdicts.first { it.label == "extra" }.spokenWord)
    }
}