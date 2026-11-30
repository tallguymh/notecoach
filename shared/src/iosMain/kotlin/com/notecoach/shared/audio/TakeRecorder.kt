@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.notecoach.shared.audio

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import platform.AVFAudio.AVAudioCommonFormat
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioFile
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMFormatFloat32
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryOptionDefaultToSpeaker
import platform.AVFAudio.AVAudioSessionCategoryPlayAndRecord
import platform.AVFAudio.AVAudioSessionModeDefault
import platform.AVFAudio.AVAudioSessionRecordPermissionGranted
import platform.AVFAudio.AVAudioSessionRecordPermissionUndetermined
import platform.AVFAudio.setActive
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.Foundation.dataWithContentsOfFile
import platform.posix.memcpy

@Suppress("FunctionName")
private class TakeRecorderImpl(
    override val sampleRate: Int = 22050,
) : TakeRecorder {

    @Volatile
    private var active = false
    private var engine: AVAudioEngine? = null
    private var audioFile: AVAudioFile? = null
    private var job: Job? = null
    private var onDoneCb: ((OutFile) -> Unit)? = null
    private var outFileRef: OutFile? = null

    override val isActive: Boolean get() = active

    override fun start(
        scope: CoroutineScope,
        outFile: OutFile,
        onDone: (OutFile) -> Unit,
        onFail: (Throwable) -> Unit,
    ) {
        if (active) return
        active = true
        onDoneCb = onDone
        outFileRef = outFile
        outFile.parentFile?.mkdirs()

        job = scope.launch(Dispatchers.Default) {
            val session = AVAudioSession.sharedInstance()
            when (session.recordPermission) {
                AVAudioSessionRecordPermissionGranted -> setupAndStart(outFile, onFail)
                AVAudioSessionRecordPermissionUndetermined ->
                    session.requestRecordPermission { granted ->
                        if (granted) setupAndStart(outFile, onFail)
                        else onFail(IllegalStateException("Microphone permission denied"))
                    }
                else -> onFail(IllegalStateException("Microphone permission not granted"))
            }
        }
    }

    private fun setupAndStart(outFile: OutFile, onFail: (Throwable) -> Unit) {
        val session = AVAudioSession.sharedInstance()
        session.setCategory(
            AVAudioSessionCategoryPlayAndRecord,
            AVAudioSessionCategoryOptionDefaultToSpeaker,
            error = null,
        )
        session.setMode(AVAudioSessionModeDefault, error = null)
        session.setActive(true, null)

        val engine = AVAudioEngine()
        this.engine = engine

        val inputNode = engine.inputNode
        val format = AVAudioFormat(
            commonFormat = AVAudioPCMFormatFloat32,
            sampleRate = sampleRate.toDouble(),
            channels = 1u,
            interleaved = false,
        )

        val outputUrl = NSURL.fileURLWithPath(outFile.absolutePath)
        val audioFile = AVAudioFile(
            forWriting = outputUrl,
            settings = format.settings,
            error = null,
        )
        this.audioFile = audioFile

        val inputFormat = inputNode.inputFormatForBus(0u)
        inputNode.installTapOnBus(0u, 4096u, inputFormat) { buffer, _ ->
            buffer?.let { runCatching { audioFile.writeFromBuffer(it, null) } }
        }

        engine.prepare()
        val ok = runCatching { engine.startAndReturnError(null) }.getOrDefault(false)
        if (!ok) onFail(IllegalStateException("Failed to start audio engine"))
    }

    override fun stop() {
        if (!active) return
        active = false
        engine?.stop()
        engine?.inputNode?.removeTapOnBus(0u)
        audioFile = null
        engine = null
        val ref = outFileRef
        if (ref != null) {
            onDoneCb?.invoke(ref)
            onDoneCb = null
        }
    }

    override fun cancel() {
        stop()
        job?.cancel()
    }
}

actual class OutFile(private val path: String) {
    actual val absolutePath: String = path
    actual val name: String = path.substringAfterLast('/')
    actual val parentFile: OutFile? = run {
        val idx = path.lastIndexOf('/')
        if (idx > 0) OutFile(path.substring(0, idx)) else null
    }
    actual fun exists(): Boolean = NSFileManager.defaultManager.fileExistsAtPath(path)
    actual fun length(): Long =
        (NSFileManager.defaultManager.attributesOfItemAtPath(path, null)
            ?.get("NSFileSize") as? NSNumber)?.longLongValue ?: 0L
    actual fun mkdirs(): Boolean =
        NSFileManager.defaultManager.createDirectoryAtPath(
            absolutePath,
            withIntermediateDirectories = true,
            attributes = null,
            error = null,
        )
    actual fun readBytes(): ByteArray {
        val data = NSData.dataWithContentsOfFile(path, 0u, null) ?: return ByteArray(0)
        val size = data.length.toInt()
        val bytes = ByteArray(size)
        if (size > 0) {
            bytes.usePinned { pinned ->
                memcpy(pinned.addressOf(0), data.bytes, size.toULong())
            }
        }
        return bytes
    }
}

actual fun createRecorder(sampleRate: Int): TakeRecorder = TakeRecorderImpl(sampleRate)

actual fun createOutFile(path: String): OutFile = OutFile(path)