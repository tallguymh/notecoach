package com.notecoach.shared.net

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal actual suspend fun httpGet(url: String, apiKey: String, sessionId: String?): String = withContext(Dispatchers.IO) {
    val conn = URL(url).openConnection() as HttpURLConnection
    try {
        conn.requestMethod = "GET"
        conn.setRequestProperty("X-API-Key", apiKey)
        sessionId?.let { conn.setRequestProperty("X-Session-Id", it) }
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("User-Agent", "NoteCoach-Android")
        conn.connectTimeout = 10_000
        conn.readTimeout = 30_000
        readResponse(conn)
    } finally {
        conn.disconnect()
    }
}

internal actual suspend fun httpGetBytes(url: String, apiKey: String, sessionId: String?): ByteArray = withContext(Dispatchers.IO) {
    val conn = URL(url).openConnection() as HttpURLConnection
    try {
        conn.requestMethod = "GET"
        conn.setRequestProperty("X-API-Key", apiKey)
        sessionId?.let { conn.setRequestProperty("X-Session-Id", it) }
        conn.connectTimeout = 10_000
        conn.readTimeout = 60_000
        check(conn)
        conn.inputStream.use { it.readBytes() }
    } finally {
        conn.disconnect()
    }
}

internal actual suspend fun httpPostMultipart(
    url: String,
    apiKey: String,
    sessionId: String?,
    contentType: String,
    body: ByteArray,
): String = withContext(Dispatchers.IO) {
    val conn = URL(url).openConnection() as HttpURLConnection
    try {
        conn.requestMethod = "POST"
        conn.setRequestProperty("X-API-Key", apiKey)
        sessionId?.let { conn.setRequestProperty("X-Session-Id", it) }
        conn.setRequestProperty("Content-Type", contentType)
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("User-Agent", "NoteCoach-Android")
        conn.connectTimeout = 10_000
        conn.readTimeout = 300_000
        conn.setRequestProperty("Connection", "close")
        conn.doOutput = true
        conn.outputStream.use { it.write(body) }
        readResponse(conn)
    } finally {
        conn.disconnect()
    }
}

internal actual suspend fun httpPutMultipart(
    url: String,
    apiKey: String,
    sessionId: String?,
    contentType: String,
    body: ByteArray,
): String = withContext(Dispatchers.IO) {
    val conn = URL(url).openConnection() as HttpURLConnection
    try {
        conn.requestMethod = "PUT"
        conn.setRequestProperty("X-API-Key", apiKey)
        sessionId?.let { conn.setRequestProperty("X-Session-Id", it) }
        conn.setRequestProperty("Content-Type", contentType)
        conn.setRequestProperty("Accept", "application/json")
        conn.setRequestProperty("User-Agent", "NoteCoach-Android")
        conn.connectTimeout = 10_000
        conn.readTimeout = 60_000
        conn.doOutput = true
        conn.outputStream.use { it.write(body) }
        readResponse(conn)
    } finally {
        conn.disconnect()
    }
}

internal actual suspend fun httpDelete(url: String, apiKey: String, sessionId: String?): String = withContext(Dispatchers.IO) {
    val conn = URL(url).openConnection() as HttpURLConnection
    try {
        conn.requestMethod = "DELETE"
        conn.setRequestProperty("X-API-Key", apiKey)
        sessionId?.let { conn.setRequestProperty("X-Session-Id", it) }
        conn.connectTimeout = 10_000
        conn.readTimeout = 30_000
        readResponse(conn)
    } finally {
        conn.disconnect()
    }
}

internal actual suspend fun httpPostJson(url: String, apiKey: String, body: String): String = withContext(Dispatchers.IO) {
    val conn = URL(url).openConnection() as HttpURLConnection
    try {
        conn.requestMethod = "POST"
        conn.setRequestProperty("X-API-Key", apiKey)
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("Accept", "application/json")
        conn.connectTimeout = 10_000
        conn.readTimeout = 30_000
        conn.doOutput = true
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        readResponse(conn)
    } finally {
        conn.disconnect()
    }
}

private fun check(conn: HttpURLConnection) {
    val code = conn.responseCode
    if (code !in 200..299) {
        val body = conn.errorStream?.readBytes()?.toString(Charsets.UTF_8) ?: ""
        throw ApiException("HTTP $code: $body", code)
    }
}

private fun readResponse(conn: HttpURLConnection): String {
    val code = conn.responseCode
    val body = if (code in 200..299) {
        conn.inputStream.readText()
    } else {
        conn.errorStream?.readText() ?: ""
    }
    if (code !in 200..299) {
        throw ApiException("HTTP $code: $body", code)
    }
    return body
}

private fun InputStream.readText(): String {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(4096)
    while (true) {
        val n = read(buf)
        if (n <= 0) break
        out.write(buf, 0, n)
    }
    return out.toString("UTF-8")
}