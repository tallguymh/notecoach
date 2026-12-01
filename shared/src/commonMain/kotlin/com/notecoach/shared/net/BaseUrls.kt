package com.notecoach.shared.net

/**
 * Accept a bare host (`192.168.1.113:8788`, `api.example.com`) by adding a
 * scheme: `http://` for loopback/LAN addresses (the self-hosted default),
 * `https://` for anything public. An explicit scheme is always kept as-is.
 * Blank stays blank — callers treat that as "no server configured".
 */
fun normalizeBaseUrl(raw: String): String {
    val url = raw.trim().trimEnd('/')
    if (url.isEmpty()) return url
    if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(url)) return url
    val host = url.substringBefore('/').substringBefore(':').lowercase()
    val lan = host == "localhost" || host == "::1" || host == "127.0.0.1" ||
        host.startsWith("192.168.") || host.startsWith("10.") ||
        (host.startsWith("172.") &&
            host.split('.').getOrNull(1)?.toIntOrNull()?.let { it in 16..31 } == true) ||
        host.endsWith(".local")
    return (if (lan) "http://" else "https://") + url
}
