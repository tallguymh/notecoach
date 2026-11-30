package com.notecoach.shared.audio

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel

/**
 * Platform-agnostic audio recorder for practice takes.
 * Records mono 16-bit PCM WAV at 22050 Hz.
 */
interface TakeRecorder {

    val sampleRate: Int
    val isActive: Boolean

    fun start(
        scope: CoroutineScope,
        outFile: OutFile,
        onDone: (OutFile) -> Unit,
        onFail: (Throwable) -> Unit,
    )

    fun stop()

    fun cancel()
}

expect class OutFile {
    val absolutePath: String
    val name: String
    val parentFile: OutFile?
    fun exists(): Boolean
    fun length(): Long
    fun mkdirs(): Boolean
    fun readBytes(): ByteArray
}

expect fun createOutFile(path: String): OutFile

expect fun createRecorder(sampleRate: Int = 22050): TakeRecorder

class RecorderSession internal constructor(
    private val recorder: TakeRecorder,
    private val scope: CoroutineScope,
) {
    val isActive: Boolean get() = recorder.isActive
    fun stop() = recorder.stop()
    fun cancel() {
        recorder.cancel()
        scope.cancel()
    }
}

/**
 * Scope-free entry point for hosts (e.g. Swift) that cannot construct a Kotlin CoroutineScope.
 */
fun createRecorderSession(
    path: String,
    sampleRate: Int = 22050,
    onDone: (OutFile) -> Unit,
    onFail: (Throwable) -> Unit,
): RecorderSession {
    val scope = CoroutineScope(Dispatchers.Default + Job())
    val outFile = createOutFile(path)
    outFile.parentFile?.mkdirs()
    val recorder = createRecorder(sampleRate)
    recorder.start(scope, outFile, onDone, onFail)
    return RecorderSession(recorder, scope)
}