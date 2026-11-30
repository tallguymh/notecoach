package com.notecoach.shared.speech

/**
 * Word-level recitation matcher — pure Kotlin port of
 * `prototype/speech_matcher.py`. The script is known, so we align the spoken
 * word stream to it with an LCS-based diff and label every reference word
 * correct / substituted / missing, plus extra spoken words. Pauses are free.
 */
data class WordVerdict(
    val refIndex: Int,
    val refWord: String,
    val spokenWord: String,
    val label: String,
    val line: Int = 0,
) {
    val isOk: Boolean get() = label == "correct"
}

data class ReciteSummary(
    val totalRefWords: Int,
    val correct: Int,
    val substituted: Int,
    val missing: Int,
    val extra: Int,
    val accuracy: Double,
    val linesTotal: Int,
    val linesComplete: Int,
)

data class ReciteResult(
    val verdicts: List<WordVerdict>,
    val summary: ReciteSummary,
)

private val WORD_RE = Regex("[a-z0-9']+")

fun normalizeWords(text: String): List<String> =
    WORD_RE.findAll(text.lowercase().replace('\u2019', '\'')).map { it.value }.toList()

private data class Op(val tag: String, val i1: Int, val i2: Int, val j1: Int, val j2: Int)

/**
 * LCS-based diff. Mirrors Python's `difflib.SequenceMatcher.get_opcodes`
 * closely enough for word alignment (autojunk disabled).
 */
private fun opcodes(ref: List<String>, hyp: List<String>): List<Op> {
    val n = ref.size
    val m = hyp.size
    // dp[i][j] = LCS length of ref[i:] and hyp[j:]
    val dp = Array(n + 1) { IntArray(m + 1) }
    for (i in n - 1 downTo 0) {
        for (j in m - 1 downTo 0) {
            dp[i][j] = if (ref[i] == hyp[j]) dp[i + 1][j + 1] + 1
            else maxOf(dp[i + 1][j], dp[i][j + 1])
        }
    }

    val raw = mutableListOf<Op>()
    var i = 0
    var j = 0
    while (i < n && j < m) {
        when {
            ref[i] == hyp[j] -> { raw += Op("equal", i, i + 1, j, j + 1); i++; j++ }
            dp[i + 1][j] >= dp[i][j + 1] -> { raw += Op("delete", i, i + 1, j, j); i++ }
            else -> { raw += Op("insert", i, i, j, j + 1); j++ }
        }
    }
    while (i < n) { raw += Op("delete", i, i + 1, j, j); i++ }
    while (j < m) { raw += Op("insert", i, i, j, j + 1); j++ }

    // Coalesce runs of the same operation.
    val merged = mutableListOf<Op>()
    var k = 0
    while (k < raw.size) {
        var cur = raw[k]
        var kk = k + 1
        while (kk < raw.size && raw[kk].tag == cur.tag && raw[kk].i1 == cur.i2 && raw[kk].j1 == cur.j2) {
            cur = cur.copy(i2 = raw[kk].i2, j2 = raw[kk].j2)
            kk++
        }
        merged += cur
        k = kk
    }

    // Merge adjacent delete+insert into "replace" (difflib behaviour).
    val out = mutableListOf<Op>()
    var p = 0
    while (p < merged.size) {
        val a = merged[p]
        val b = merged.getOrNull(p + 1)
        if (a.tag == "delete" && b != null && b.tag == "insert" && a.i2 == b.i1 && a.j1 == b.j1) {
            out += Op("replace", a.i1, a.i2, b.j1, b.j2)
            p += 2
        } else if (a.tag == "insert" && b != null && b.tag == "delete" && a.i1 == b.i1 && a.j2 == b.j1) {
            out += Op("replace", b.i1, b.i2, a.j1, a.j2)
            p += 2
        } else {
            out += a
            p++
        }
    }
    return out
}

fun alignWords(reference: List<String>, spoken: List<String>): List<WordVerdict> {
    val out = mutableListOf<WordVerdict>()
    for (op in opcodes(reference, spoken)) {
        when (op.tag) {
            "equal" -> for (k in 0 until op.i2 - op.i1) {
                out += WordVerdict(op.i1 + k, reference[op.i1 + k], spoken[op.j1 + k], "correct")
            }
            "replace" -> {
                val rn = op.i2 - op.i1
                val hn = op.j2 - op.j1
                val paired = minOf(rn, hn)
                for (k in 0 until paired) {
                    out += WordVerdict(op.i1 + k, reference[op.i1 + k], spoken[op.j1 + k], "substituted")
                }
                for (k in paired until rn) out += WordVerdict(op.i1 + k, reference[op.i1 + k], "", "missing")
                for (k in paired until hn) out += WordVerdict(-1, "", spoken[op.j1 + k], "extra")
            }
            "delete" -> for (k in 0 until op.i2 - op.i1) {
                out += WordVerdict(op.i1 + k, reference[op.i1 + k], "", "missing")
            }
            "insert" -> for (k in 0 until op.j2 - op.j1) {
                out += WordVerdict(-1, "", spoken[op.j1 + k], "extra")
            }
        }
    }
    return out.sortedBy { if (it.refIndex >= 0) it.refIndex else Int.MAX_VALUE }
}

fun assignLines(verdicts: List<WordVerdict>, lines: List<List<String>>): List<WordVerdict> {
    var offset = 0
    val result = verdicts.toMutableList()
    for ((li, words) in lines.withIndex()) {
        val end = offset + words.size
        for (idx in result.indices) {
            val v = result[idx]
            if (v.refIndex in offset until end) result[idx] = v.copy(line = li)
        }
        offset = end
    }
    return result
}

fun summarizeRecite(
    verdicts: List<WordVerdict>,
    totalRefWords: Int,
    lines: List<List<String>>,
): ReciteSummary {
    val counts = mutableMapOf<String, Int>()
    for (v in verdicts) counts[v.label] = (counts[v.label] ?: 0) + 1
    var linesComplete = 0
    for ((li, _) in lines.withIndex()) {
        val lineRef = verdicts.filter { it.refIndex >= 0 && it.line == li }
        if (lineRef.isNotEmpty() && lineRef.all { it.label == "correct" }) linesComplete++
    }
    return ReciteSummary(
        totalRefWords = totalRefWords,
        correct = counts["correct"] ?: 0,
        substituted = counts["substituted"] ?: 0,
        missing = counts["missing"] ?: 0,
        extra = counts["extra"] ?: 0,
        accuracy = if (totalRefWords == 0) 0.0 else (counts["correct"] ?: 0).toDouble() / totalRefWords,
        linesTotal = lines.size,
        linesComplete = linesComplete,
    )
}

fun matchRecitation(
    text: String,
    transcript: String,
    lines: List<String>,
): ReciteResult {
    val refTokens = normalizeWords(text)
    val hypTokens = normalizeWords(transcript)
    val lineTokens = lines.map { normalizeWords(it) }
    val verdicts = assignLines(alignWords(refTokens, hypTokens), lineTokens)
    return ReciteResult(verdicts, summarizeRecite(verdicts, refTokens.size, lineTokens))
}