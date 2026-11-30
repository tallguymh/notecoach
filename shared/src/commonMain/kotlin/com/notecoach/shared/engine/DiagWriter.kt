package com.notecoach.shared.engine

/**
 * Platform sink for session diagnostics (every strike and verdict, one line
 * each). Android writes to app-private files pulled over USB; iOS can write
 * to the app's documents directory for sharing.
 */
interface DiagWriter {
    fun line(text: String)
    fun close()
}
