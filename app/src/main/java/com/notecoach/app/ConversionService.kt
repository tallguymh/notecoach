package com.notecoach.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.notecoach.app.net.ApiClient
import com.notecoach.shared.model.ReferenceScore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

/** Live progress of the in-flight conversion, animated on the import screen. */
object ConversionStatus {
    data class Progress(
        val page: Int,
        val total: Int,
        /** Set when the conversion ended in an error rather than finishing. */
        val failed: Boolean = false,
        /** User-facing reason, shown alongside [failed]. */
        val message: String? = null,
    ) {
        val fraction: Float get() = if (total <= 0) 0f else (page.toFloat() / total).coerceIn(0f, 1f)
    }

    private val _current = MutableStateFlow<Progress?>(null)
    val current: StateFlow<Progress?> = _current

    /** Job id of the running conversion, so other screens can cancel it directly. */
    @Volatile
    var jobId: String? = null

    fun report(page: Int, total: Int) {
        _current.value = Progress(page, total)
    }

    fun report(progress: Progress) {
        _current.value = progress
    }

    fun clear() {
        _current.value = null
        jobId = null
    }
}

/**
 * Runs a cloud song conversion in the foreground so it survives screen-off,
 * backgrounding, and even the user leaving the app. Polls the server until the
 * job is done, caches the song locally, then posts a completion notification.
 */
class ConversionService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var notificationId = 1
    private val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var jobId: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.getStringExtra(EXTRA_ACTION) == ACTION_CANCEL) {
            cancelled.set(true)
            return START_NOT_STICKY
        }

        val title = intent?.getStringExtra(EXTRA_TITLE) ?: "Untitled"
        val apiUrl = intent?.getStringExtra(EXTRA_API_URL) ?: return START_NOT_STICKY
        val apiKey = intent?.getStringExtra(EXTRA_API_KEY)?.takeIf { it.isNotEmpty() }
            ?: return START_NOT_STICKY
        val pages = intent?.getStringArrayListExtra(EXTRA_PAGES)?.map { File(it) }
            ?: return START_NOT_STICKY
        val bpm = (intent?.getIntExtra(EXTRA_BPM, DEFAULT_BPM) ?: DEFAULT_BPM).coerceIn(20, 400)

        startForeground(
            notificationId,
            buildNotification(
                title = title,
                text = "Converting — come back in a few minutes.",
                jobId = null,
            ),
        )

        scope.launch {
            try {
                convert(title, apiUrl, apiKey, pages, bpm)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Without this the coroutine dies silently: an ApiException from
                // createSongJob (401/502/503) or from a poll reached only the log,
                // and the user was left with a spinner that never resolved.
                ConversionStatus.report(
                    ConversionStatus.Progress(
                        page = 0,
                        total = pages.size,
                        failed = true,
                        message = "Conversion failed: ${e.message ?: e.javaClass.simpleName}",
                    )
                )
                showResultNotification(title, "Upload failed: ${e.message ?: e.javaClass.simpleName}", failed = true)
            } finally {
                pages.forEach { it.delete() }
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun convert(title: String, apiUrl: String, apiKey: String, pages: List<File>, bpm: Int) {
        val api = ApiClient(apiUrl, apiKey)
        val state = AppState(applicationContext)

        val pagesBytes = pages.map { it.readBytes() }
        state.setPendingJob(title, pagesBytes.size, null)
        val newJobId = api.createSongJob(
            title,
            pagesBytes.mapIndexed { i, png -> "page-${i + 1}.png" to png },
            bpm,
        )
        jobId = newJobId
        state.setPendingJob(title, pagesBytes.size, newJobId)
        ConversionStatus.jobId = newJobId
        ConversionStatus.report(0, pagesBytes.size)

        if (cancelled.get()) {
            doCancel(api, newJobId)
            return
        }

        // Surface the Cancel action now that the job id is known.
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(
            notificationId,
            buildNotification(
                title,
                "Converting — come back in a few minutes.",
                jobId = newJobId,
            ),
        )

        var songId: String? = null
        while (songId == null) {
            if (cancelled.get()) {
                doCancel(api, newJobId)
                return
            }
            val job = api.songJob(newJobId)
            when (job.status) {
                "done" -> {
                    val finished = job.songId
                    if (finished == null) {
                        // Server reported done without a song id; don't spin forever.
                        ConversionStatus.clear()
                        state.clearPendingJob()
                        showResultNotification(title, "Conversion finished but no song was returned.", failed = true)
                        return
                    }
                    ConversionStatus.clear()
                    state.clearPendingJob()
                    songId = finished
                }
                "wrong_job_state", "cancelled" -> {
                    ConversionStatus.clear()
                    state.clearPendingJob()
                    showResultNotification(title, "Cancelled.", failed = true)
                    return
                }
                "error", "failed" -> {
                    ConversionStatus.clear()
                    state.clearPendingJob()
                    showResultNotification(title, job.error ?: "Conversion failed.", failed = true)
                    return
                }
                else -> {
                    val done = job.pagesDone
                    val total = job.pagesTotal
                    if (done != null && total != null) {
                        ConversionStatus.report(done, total)
                        val text = "Converting page $done of $total."
                        manager.notify(
                            notificationId,
                            buildNotification(
                                title,
                                text,
                                jobId = newJobId,
                                progress = ConversionStatus.Progress(done, total),
                            ),
                        )
                    } else {
                        manager.notify(
                            notificationId,
                            buildNotification(title, "Converting…", jobId = newJobId),
                        )
                    }
                    delay(3000)
                }
            }
        }

        val song = api.cloudSong(songId!!)
        state.cacheCloud(
            ReferenceScore(
                title = song.title,
                bpm = song.bpm,
                notes = song.notes,
                beatsPerBar = song.beatsPerBar,
                beatUnit = song.beatUnit,
            ),
            songId!!,
        )
        showResultNotification(song.title, "Converted — ready to practice.", failed = false)
    }

    /** Stop a running conversion server-side and tell the user it was cancelled. */
    private suspend fun doCancel(api: ApiClient, id: String) {
        ConversionStatus.clear()
        AppState(applicationContext).clearPendingJob()
        try {
            api.cancelSongJob(id)
        } catch (_: Exception) {
        }
        showResultNotification("NoteCoach", "Conversion cancelled.", failed = true)
    }

    private fun showResultNotification(songTitle: String, text: String, failed: Boolean) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(notificationId, buildNotification(songTitle, text, jobId = null, failed = failed))
        stopForeground(STOP_FOREGROUND_DETACH)
    }

    private fun buildNotification(
        title: String,
        text: String,
        jobId: String?,
        failed: Boolean = false,
        progress: ConversionStatus.Progress? = null,
    ): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(if (failed) "Conversion" else title)
            .setContentText(text)
            .setContentIntent(openApp)
            .setOngoing(!failed)
            .setAutoCancel(failed)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
        if (progress != null) {
            builder.setProgress(progress.total, progress.page, false)
        } else if (jobId != null) {
            builder.setProgress(0, 0, true)
        }
        if (jobId != null) {
            val cancel = PendingIntent.getService(
                this,
                1,
                Intent(this, ConversionService::class.java)
                    .putExtra(EXTRA_ACTION, ACTION_CANCEL)
                    .putExtra(EXTRA_JOB_ID, jobId),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            builder.addAction(0, "Cancel", cancel)
        }
        return builder.build()
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Conversions",
            NotificationManager.IMPORTANCE_DEFAULT,
        )
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(channel)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "conversions"
        const val EXTRA_TITLE = "title"
        const val EXTRA_API_URL = "api_url"
        const val EXTRA_API_KEY = "api_key"
        const val EXTRA_PAGES = "pages"
        const val EXTRA_ACTION = "action"
        const val EXTRA_JOB_ID = "job_id"
        const val EXTRA_BPM = "bpm"
        const val ACTION_CANCEL = "cancel"
        const val DEFAULT_BPM = 120

        /** Writes [pages] to cache files and starts the foreground conversion. */
        fun start(
            context: Context,
            title: String,
            apiUrl: String,
            apiKey: String,
            pages: List<ByteArray>,
            bpm: Int = DEFAULT_BPM,
        ) {
            val dir = File(context.cacheDir, "conversions").apply { mkdirs() }
            val pageFiles = pages.mapIndexed { i, bytes ->
                File(dir, "pg-${i + 1}-${System.currentTimeMillis()}.png").apply {
                    writeBytes(bytes)
                }
            }
            val intent = Intent(context, ConversionService::class.java).apply {
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_API_URL, apiUrl)
                putExtra(EXTRA_API_KEY, apiKey)
                putExtra(EXTRA_BPM, bpm.coerceIn(20, 400))
                putStringArrayListExtra(EXTRA_PAGES, ArrayList(pageFiles.map { it.absolutePath }))
            }
            context.startForegroundService(intent)
        }

        /** Asks the running conversion (if any) to stop. Only for the service's own notification. */
        fun cancel(context: Context) {
            val intent = Intent(context, ConversionService::class.java)
                .putExtra(EXTRA_ACTION, ACTION_CANCEL)
            context.startService(intent)
        }
    }
}