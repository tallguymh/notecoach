package com.notecoach.shared.net

import com.notecoach.shared.audio.OutFile
import com.notecoach.shared.model.NoteEvent
import com.notecoach.shared.score.ScSummary
import com.notecoach.shared.score.ScVerdict
import com.notecoach.shared.speech.ReciteSummary
import com.notecoach.shared.speech.WordVerdict
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** A reference piece exposed by the server (`/v1/references`). */
data class ServerReference(val id: String, val chords: Int)

/** A song in the user's cloud library (`/v1/songs`). */
data class LibrarySong(
    val id: String,
    val title: String,
    val notes: Int,
    val bpm: Int,
    val createdAtMs: Long,
    val pageCount: Int,
)

/** Result of polling a background OMR ingest job (`/v1/jobs/{id}`). */
data class SongJobResult(
    val status: String,
    val songId: String?,
    val error: String?,
    val pagesDone: Int?,
    val pagesTotal: Int?,
)

/** A conversion the server is still working on (`/v1/jobs`). */
data class ActiveJob(
    val id: String,
    val title: String,
    val status: String,
    val pagesDone: Int?,
    val pagesTotal: Int?,
)

/**
 * Readability of one uploaded page photo, from the server's capture-quality
 * gate. [ok] is false when the photo is too blurry, too far away, too dark or
 * too skewed for optical music recognition to produce a trustworthy score;
 * [message] is written for the user holding the phone.
 */
data class PageQuality(
    val page: String,
    val ok: Boolean,
    val message: String,
    val stavesFound: Int?,
    val score: Double?,
)

/** A library song as note events the client can practice against directly. */
data class CloudSong(
    val id: String,
    val title: String,
    val bpm: Int,
    val durationMs: Double,
    val notes: List<NoteEvent>,
    val beatsPerBar: Int = 4,
    val beatUnit: Int = 4,
)

/** Parsed `/v1/grade` response. */
data class GradeResult(
    val reference: String,
    val runtimeSec: Double,
    val summary: ScSummary,
    val verdicts: List<ScVerdict>,
)

/** A generated speech/script exposed by the server (`/v1/speeches`). */
data class ServerSpeech(val id: String, val title: String, val lines: Int, val words: Int)

/** Parsed `/v1/recite` response. */
data class ReciteApiResult(
    val speech: String,
    val title: String,
    val transcript: String,
    val runtimeSec: Double,
    val summary: ReciteSummary,
    val verdicts: List<WordVerdict>,
)

class ApiException(message: String, val code: Int) : Exception(message)

/**
 * Thin HTTP client for the NoteCoach cloud backend (api-service).
 *
 * HTTP transport is expect/actual (androidMain: HttpURLConnection,
 * iosMain: NSURLSession); JSON parsing is kotlinx.serialization.
 */
class ApiClient(
    val baseUrl: String,
    val apiKey: String,
    /** Stable per-install id (persisted by the app), sent on session acquire so a
     *  restarted app re-attaches to the demo slot it owns instead of 409-ing itself. */
    val deviceId: String = "app",
) {

    private val root = normalizeBaseUrl(baseUrl)

    /**
     * Session id for servers running the demo session lock
     * (`NOTECOACH_SINGLE_SESSION=1`, up to `NOTECOACH_MAX_SESSIONS` slots).
     * Null on open servers; acquired lazily from `POST /v1/session` when the
     * server answers 423.
     */
    private var sessionId: String? = null

    /**
     * Runs [block] with the current session id; on HTTP 423 (demo single-session
     * lock held by another device) tries to acquire the session once and retries.
     * Throws a friendly [ApiException] when another device holds the lock.
     */
    private suspend fun <T> withSession(block: suspend (String?) -> T): T {
        try {
            return block(sessionId)
        } catch (e: ApiException) {
            if (e.code != 423) throw e
            val sid = acquireSession() ?: throw ApiException(
                "NoteCoach is in use on another device — try again in a moment", 423)
            sessionId = sid
            return block(sid)
        }
    }

    private suspend fun acquireSession(): String? = try {
        val dev = deviceId.replace("\\", "\\\\").replace("\"", "\\\"")
        val o = parseObject(httpPostJson(url("/v1/session"), apiKey, """{"device":"$dev"}"""))
        o.strOrNull("session_id")?.takeIf { it.isNotEmpty() }
    } catch (e: ApiException) {
        if (e.code == 409) null else throw e
    }

    /** True when a server URL is set (after normalization). */
    val isConfigured: Boolean get() = root.isNotEmpty()

    private fun url(path: String): String {
        if (root.isEmpty()) throw ApiException("No server URL configured — set one in Settings", 0)
        return root + path
    }

    suspend fun references(): List<ServerReference> =
        getObject("/v1/references").array("references").map { it.jsonObject }
            .map { ServerReference(it.str("id"), it.i("chords")) }

    suspend fun health(): Boolean = try {
        getObject("/health").b("ok") ?: false
    } catch (_: ApiException) {
        false
    } catch (_: Exception) {
        // Network failures (no connection, DNS, TLS, timeout) must read as "not
        // reachable" rather than crashing the caller's coroutine.
        false
    }

    suspend fun grade(reference: String, wav: OutFile): GradeResult {
        val o = postMultipart("/v1/grade", wav, "reference" to reference)
        return GradeResult(
            reference = o.strOr("reference", reference),
            runtimeSec = o.dOr("runtime_s", 0.0),
            summary = parseSummary(o.j("summary")),
            verdicts = o.array("verdicts").map { (it as JsonObject).let(::parseVerdict) },
        )
    }

    suspend fun speeches(): List<ServerSpeech> =
        getObject("/v1/speeches").array("speeches").map { it.jsonObject }
            .map {
                ServerSpeech(it.str("id"), it.strOr("title", it.str("id")), it.iOr("lines", 0), it.iOr("words", 0))
            }

    suspend fun recite(speech: String, wav: OutFile): ReciteApiResult {
        val o = postMultipart("/v1/recite", wav, "speech" to speech)
        val s = o.j("summary")
        return ReciteApiResult(
            speech = o.strOr("speech", speech),
            title = o.strOr("title", speech),
            transcript = o.strOr("transcript", ""),
            runtimeSec = o.dOr("runtime_s", 0.0),
            summary = ReciteSummary(
                totalRefWords = s.iOr("total_ref_words", 0),
                correct = s.iOr("correct", 0),
                substituted = s.iOr("substituted", 0),
                missing = s.iOr("missing", 0),
                extra = s.iOr("extra", 0),
                accuracy = s.dOr("accuracy", 0.0),
                linesTotal = s.iOr("lines_total", 0),
                linesComplete = s.iOr("lines_complete", 0),
            ),
            verdicts = o.array("verdicts").map { it.jsonObject }.map { v ->
                WordVerdict(
                    refIndex = v.iOr("ref_index", -1),
                    refWord = v.strOr("ref_word", ""),
                    spokenWord = v.strOr("spoken_word", ""),
                    label = v.strOr("label", "correct"),
                    line = v.iOr("line", 0),
                )
            },
        )
    }

    // ----- cloud song library -----

    suspend fun songs(): List<LibrarySong> =
        getObject("/v1/songs").array("songs").map { it.jsonObject }
            .map {
                LibrarySong(
                    id = it.str("id"),
                    title = it.strOr("title", it.str("id")),
                    notes = it.iOr("notes", 0),
                    bpm = it.iOr("bpm", 120),
                    createdAtMs = it.lOr("created_at", 0L),
                    pageCount = it.iOr("page_count", 0),
                )
            }

    /**
     * Ask the server whether the page photos are readable before committing to
     * a conversion. OMR cannot invent stems and barlines that a blurry photo
     * never captured, and the failure is silent -- you get MIDI and no warning
     * that it is wrong. Checking first lets the app say "retake this" in
     * seconds instead of failing silently after a multi-minute wait.
     *
     * Returns one verdict per page. If the check itself cannot run, every
     * verdict is marked ok so the conversion is still attempted.
     */
    suspend fun checkPageQuality(pages: List<Pair<String, ByteArray>>): List<PageQuality> {
        if (pages.isEmpty()) return emptyList()
        val boundary = "----NotecoachBoundary"
        val body = buildMultipartMany(
            boundary,
            fields = emptyList(),
            files = pages.map { (name, bytes) ->
                MultipartFile("files", name, "image/png", bytes)
            },
        )
        val o = parseObject(
            withSession { httpPostMultipart(url("/v1/songs/quality"), apiKey, it, "multipart/form-data; boundary=$boundary", body) }
        )
        return o.array("verdicts").mapNotNull { e ->
            val j = e as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
            val metrics = j.op("metrics")
            PageQuality(
                page = j.strOr("page", ""),
                ok = j.b("ok") ?: true,
                message = j.strOr("message", ""),
                stavesFound = metrics?.iOrNull("staves_found"),
                score = j.dOrNull("score"),
            )
        }
    }

    /** Upload page images; the server transcribes them in the background. Returns a job id. */
    suspend fun createSongJob(title: String, pages: List<Pair<String, ByteArray>>, bpm: Int = 120): String {
        val boundary = "----NotecoachBoundary"
        val body = buildMultipartMany(
            boundary,
            fields = listOf("title" to title, "bpm" to bpm.coerceIn(20, 400).toString()),
            files = pages.map { (name, bytes) ->
                MultipartFile("files", name, "image/png", bytes)
            },
        )
        val o = parseObject(withSession { httpPostMultipart(url("/v1/songs"), apiKey, it, "multipart/form-data; boundary=$boundary", body) })
        return o.strOr("job_id", "")
    }

    suspend fun songJob(jobId: String): SongJobResult {
        val o = getObject("/v1/jobs/$jobId")
        return SongJobResult(
            status = o.strOr("status", "pending"),
            songId = o.strOrNull("song_id"),
            error = o.strOrNull("error"),
            pagesDone = o.iOrNull("pages_done"),
            pagesTotal = o.iOrNull("pages_total"),
        )
    }

    /** In-flight conversions, oldest first. Empty when nothing is converting. */
    suspend fun activeJobs(): List<ActiveJob> {
        val o = getObject("/v1/jobs")
        return o.array("jobs").mapNotNull { e ->
            val j = e as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
            ActiveJob(
                id = j.strOr("id", ""),
                title = j.strOr("title", "Untitled"),
                status = j.strOr("status", "pending"),
                pagesDone = j.iOrNull("pages_done"),
                pagesTotal = j.iOrNull("pages_total"),
            )
        }
    }

    /** Ask the server to stop a background conversion (takes effect between pages). */
    suspend fun cancelSongJob(jobId: String) {
        withSession { httpGet(url("/v1/jobs/$jobId/cancel"), apiKey, it) }
    }

    suspend fun cloudSong(id: String): CloudSong {
        val o = getObject("/v1/songs/$id")
        return CloudSong(
            id = id,
            title = o.strOr("title", id),
            bpm = o.iOr("bpm", 120),
            durationMs = o.dOr("duration_ms", 0.0),
            notes = o.array("notes").mapNotNull { (it as? JsonObject)?.let { n ->
                NoteEvent(
                    midi = n.iOr("midi", 0),
                    startMs = n.dOr("start_ms", 0.0),
                    durationMs = n.dOr("duration_ms", 0.0),
                )
            } },
            // Older songs predate the field; OMR returned notes without a time
            // signature, so 4/4 stays the sensible default.
            beatsPerBar = o.iOr("beats_per_bar", 4).coerceIn(1, 32),
            beatUnit = o.iOr("beat_unit", 4).coerceIn(1, 32),
        )
    }

    /** Push an edited reference (MIDI + tempo) back to the library. */
    suspend fun updateSongMidi(id: String, bpm: Int, midi: ByteArray) {
        val boundary = "----NotecoachBoundary"
        val body = buildMultipartMany(
            boundary,
            fields = listOf("bpm" to bpm.toString()),
            files = listOf(MultipartFile("file", "song.mid", "audio/midi", midi)),
        )
        withSession { httpPutMultipart(url("/v1/songs/$id"), apiKey, it, "multipart/form-data; boundary=$boundary", body) }
    }

    suspend fun deleteSong(id: String) {
        withSession { httpDelete(url("/v1/songs/$id"), apiKey, it) }
    }

    /** Change a library song's title on the server. */
    suspend fun renameSong(id: String, title: String) {
        val boundary = "----NotecoachBoundary"
        val body = buildMultipartMany(boundary, fields = listOf("title" to title), files = emptyList())
        withSession { httpPostMultipart(url("/v1/songs/$id/rename"), apiKey, it, "multipart/form-data; boundary=$boundary", body) }
    }

    suspend fun downloadSongMidi(id: String): ByteArray =
        withSession { httpGetBytes(url("/v1/songs/$id/midi"), apiKey, it) }

    // ----- serialization helpers -----

    private fun parseSummary(o: JsonObject): ScSummary {
        val labels = mutableMapOf<String, Int>()
        val lb = o.op("labels")
        if (lb != null) for ((k, v) in lb) {
            labels[k] = (v as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: 0
        }
        return ScSummary(
            chordsCorrect = o.iOr("chords_correct", 0),
            chordsTotal = o.iOr("chords_total", 0),
            chordAccuracy = o.dOr("chord_accuracy", 0.0),
            notesCorrect = o.iOr("notes_correct", 0),
            notesTotal = o.iOr("notes_total", 0),
            notesAccuracy = o.dOr("notes_accuracy", 0.0),
            labels = labels,
        )
    }

    private fun parseVerdict(o: JsonObject): ScVerdict =
        ScVerdict(
            timeSec = o.dOr("t_s", 0.0),
            expected = o.array("expected").toIntSet(),
            played = o.array("played").toIntSet(),
            label = o.strOr("label", "correct"),
            detail = o.strOr("detail", ""),
        )

    private fun JsonArray.toIntSet(): Set<Int> =
        map { (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: 0 }.toSet()

    private fun parseObject(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun JsonObject.str(k: String): String =
        (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: ""

    private fun JsonObject.strOr(k: String, d: String): String =
        (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: d

    private fun JsonObject.strOrNull(k: String): String? =
        (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { it != "null" }

    private fun JsonObject.i(k: String): Int = iOr(k, 0)

    private fun JsonObject.iOr(k: String, d: Int): Int =
        (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: d

    private fun JsonObject.iOrNull(k: String): Int? =
        (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull()

    private fun JsonObject.lOr(k: String, d: Long): Long =
        (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull() ?: d

    private fun JsonObject.dOr(k: String, d: Double): Double =
        (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull() ?: d

    private fun JsonObject.dOrNull(k: String): Double? =
        (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull()

    private fun JsonObject.b(k: String): Boolean? =
        (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toBooleanStrictOrNull()
    private fun JsonObject.j(k: String): JsonObject = this[k] as? JsonObject ?: JsonObject(emptyMap())
    private fun JsonObject.array(k: String): JsonArray = this[k] as? JsonArray ?: JsonArray(emptyList())
    private fun JsonObject.op(k: String): JsonObject? = this[k] as? JsonObject

    // ----- HTTP -----

    private suspend fun getObject(path: String): JsonObject {
        val text = withSession { httpGet(url(path), apiKey, it) }
        return Json.parseToJsonElement(text).jsonObject
    }

    private suspend fun postMultipart(path: String, file: OutFile, field: Pair<String, String>): JsonObject {
        val boundary = "----NotecoachBoundary"
        val body = buildMultipart(boundary, file.name, file.readBytes(), field.first, field.second)
        return parseObject(
            withSession {
                httpPostMultipart(
                    url(path),
                    apiKey,
                    it,
                    "multipart/form-data; boundary=$boundary",
                    body,
                )
            },
        )
    }

    private fun buildMultipart(
        boundary: String,
        fileName: String,
        fileBytes: ByteArray,
        fieldName: String,
        fieldValue: String,
    ): ByteArray {
        val out = ArrayList<ByteArray>()
        out += "--$boundary\r\n".encodeToByteArray()
        out += "Content-Disposition: form-data; name=\"$fieldName\"\r\n\r\n".encodeToByteArray()
        out += fieldValue.encodeToByteArray()
        out += "\r\n".encodeToByteArray()
        out += "--$boundary\r\n".encodeToByteArray()
        out += "Content-Disposition: form-data; name=\"file\"; filename=\"$fileName\"\r\n".encodeToByteArray()
        out += "Content-Type: audio/wav\r\n\r\n".encodeToByteArray()
        out += fileBytes
        out += "\r\n--$boundary--\r\n".encodeToByteArray()
        return concatBytes(out)
    }

    private data class MultipartFile(val field: String, val filename: String, val contentType: String, val bytes: ByteArray)

    private fun concatBytes(parts: List<ByteArray>): ByteArray {
        var size = 0
        for (b in parts) size += b.size
        val result = ByteArray(size)
        var offset = 0
        for (b in parts) {
            b.copyInto(result, offset)
            offset += b.size
        }
        return result
    }

    private fun buildMultipartMany(
        boundary: String,
        fields: List<Pair<String, String>>,
        files: List<MultipartFile>,
    ): ByteArray {
        val parts = ArrayList<ByteArray>()
        for ((name, value) in fields) {
            parts += "--$boundary\r\n".encodeToByteArray()
            parts += "Content-Disposition: form-data; name=\"$name\"\r\n\r\n".encodeToByteArray()
            parts += value.encodeToByteArray()
            parts += "\r\n".encodeToByteArray()
        }
        for (f in files) {
            parts += "--$boundary\r\n".encodeToByteArray()
            parts += "Content-Disposition: form-data; name=\"${f.field}\"; filename=\"${f.filename}\"\r\n".encodeToByteArray()
            parts += "Content-Type: ${f.contentType}\r\n\r\n".encodeToByteArray()
            parts += f.bytes
            parts += "\r\n".encodeToByteArray()
        }
        parts += "--$boundary--\r\n".encodeToByteArray()
        return concatBytes(parts)
    }
}

/** Raw HTTP GET returning the response body as UTF-8 text. */
internal expect suspend fun httpGet(url: String, apiKey: String, sessionId: String?): String

/** Raw HTTP GET returning the response body as bytes. */
internal expect suspend fun httpGetBytes(url: String, apiKey: String, sessionId: String?): ByteArray

/** Raw multipart HTTP POST with an `X-API-Key` header. */
internal expect suspend fun httpPostMultipart(
    url: String,
    apiKey: String,
    sessionId: String?,
    contentType: String,
    body: ByteArray,
): String

/** Raw multipart HTTP PUT with an `X-API-Key` header. */
internal expect suspend fun httpPutMultipart(
    url: String,
    apiKey: String,
    sessionId: String?,
    contentType: String,
    body: ByteArray,
): String

/** Raw JSON HTTP POST with an `X-API-Key` header. */
internal expect suspend fun httpPostJson(url: String, apiKey: String, body: String): String

/** Raw HTTP DELETE with an `X-API-Key` header. */
internal expect suspend fun httpDelete(url: String, apiKey: String, sessionId: String?): String