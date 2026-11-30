package com.notecoach.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.input.KeyboardType
import androidx.core.content.FileProvider
import com.notecoach.app.AppState
import com.notecoach.app.ConversionService
import com.notecoach.app.ConversionStatus
import com.notecoach.app.attempt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImportScreen(state: AppState, onDone: (String) -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current

    var title by remember { mutableStateOf(state.defaultTitle) }
    var bpmText by remember { mutableStateOf(state.defaultBpm.toString()) }
    var pages by remember { mutableStateOf<List<ByteArray>>(emptyList()) }
    var converting by remember { mutableStateOf(state.hasPendingJob || ConversionStatus.current.value != null) }
    var checking by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var nameSaved by remember { mutableStateOf(false) }
    var pendingCrop by remember { mutableStateOf<ByteArray?>(null) }
    val scope = rememberCoroutineScope()

    // OMR reads pitch and rhythm but not tempo, so the player has to be told.
    val bpm = bpmText.trim().toIntOrNull()?.coerceIn(20, 400)
    val bpmInvalid = bpm == null

    // Collected here, once, so both the in-flight rediscovery below and the
    // progress UI further down read the same snapshot. Reading
    // ConversionStatus.current.value directly inside composition is a
    // recomposition bug: the value is read during composition but is not a
    // state read the runtime tracks, so the effect never re-runs when the
    // conversion actually starts or ends.
    val progress by ConversionStatus.current.collectAsState()

    // Re-discover an in-flight conversion (e.g. the user reopened the app or
    // navigated away): show it again instead of pretending the upload failed.
    LaunchedEffect(state.pendingJobId(), progress) {
        converting = state.hasPendingJob || progress != null
    }

    val requestNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (pages.isNotEmpty()) {
            state.defaultTitle = title
            val tempo = bpm ?: 120
            state.defaultBpm = tempo
            ConversionService.start(context, title.trim().ifBlank { "Untitled" }, state.apiUrl, state.apiKey, pages, tempo)
            converting = true
            pages = emptyList()
        }
    }

    // Decoding, EXIF-rotating and PNG/JPEG-encoding a 4000-px page is seconds
    // of pure CPU — done on the main thread it froze the app (ANR class), so
    // all of it runs on Dispatchers.IO with a small "preparing" indicator.
    fun decodeAsync(work: () -> ByteArray, onDone: (ByteArray) -> Unit, what: String) {
        loading = true
        scope.launch(Dispatchers.IO) {
            val result = runCatching(work)
            withContext(Dispatchers.Main) {
                loading = false
                result
                    .onSuccess(onDone)
                    .onFailure { error = "Could not read $what: ${it.message ?: it.javaClass.simpleName}" }
            }
        }
    }

    val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) decodeAsync(
            { decodeUriToImage(context, uri, maxDimension = 4000) },
            { pendingCrop = it },
            "image",
        )
    }

    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val file = _pendingCameraFile
        _pendingCameraFile = null
        if (ok && file != null) {
            decodeAsync(
                { decodeFileToImage(file, maxDimension = 4000) },
                { pendingCrop = it },
                "camera photo",
            )
        } else if (!ok) {
            error = "Camera capture cancelled or returned no image."
        }
    }

    val pdf = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            loading = true
            scope.launch(Dispatchers.IO) {
                val result = runCatching { renderPdfPages(context, uri) }
                withContext(Dispatchers.Main) {
                    loading = false
                    result
                        .onSuccess { pages = pages + it }
                        .onFailure { error = "Could not read PDF: ${it.message}" }
                }
            }
        }
    }

    // A ready-made MIDI of a known piece beats any recognition of it: import
    // the file directly, review in the editor, practice. No cloud involved.
    val midiFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: error("could not open the file")
                val name = queryDisplayName(context, uri)?.substringBeforeLast('.')
                    ?: title.trim().ifBlank { "Imported MIDI" }
                val score = com.notecoach.shared.midi.MidiParser.parse(bytes, name)
                onDone(state.repository.save(score))
            }.onFailure { error = "Could not import MIDI: ${it.message ?: it.javaClass.simpleName}" }
        }
    }

    pendingCrop?.let { img ->
        CropScreen(
            imageBytes = img,
            onCropped = { cropped ->
                pendingCrop = null
                pages = pages + cropped
            },
            onCancel = { pendingCrop = null }
        )
        return@ImportScreen
    }
    
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Import sheet music") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
    ) { pad ->
        Column(
            modifier = Modifier.fillMaxSize().padding(pad).padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("How does this work?", style = MaterialTheme.typography.titleMedium)
            Text(
                "Photograph or import your sheet music, then Upload. The cloud converts each " +
                    "page to notes and adds the song to your library. You'll review and fix it in the " +
                    "editor before practicing.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = title,
                    onValueChange = {
                        title = it
                        nameSaved = false
                    },
                    label = { Text("Song title") },
                    supportingText = {
                        Text(if (nameSaved) "Name saved \u2713" else "Saved names are pre-filled next time")
                    },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = {
                        state.defaultTitle = title
                        nameSaved = true
                    },
                    modifier = Modifier.padding(start = 8.dp),
                ) { Text("Save name") }
            }

            OutlinedTextField(
                value = bpmText,
                onValueChange = { bpmText = it.filter(Char::isDigit).take(3) },
                label = { Text("Tempo (BPM)") },
                isError = bpmInvalid,
                supportingText = {
                    Text(
                        if (bpmInvalid) "Enter 20–400"
                        else "Used for playback, the metronome, and practice timing",
                    )
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                    Icon(Icons.Default.PhotoLibrary, null)
                    Text("Gallery")
                }
                OutlinedButton(onClick = { launchCamera(context, camera) }) {
                    Icon(Icons.Default.CameraAlt, null)
                    Text("Photo")
                }
                OutlinedButton(onClick = { pdf.launch(arrayOf("application/pdf")) }) {
                    Icon(Icons.Default.Description, null)
                    Text("PDF")
                }
            }

            OutlinedButton(
                onClick = {
                    midiFile.launch(arrayOf("audio/midi", "audio/x-mid", "audio/x-midi", "application/octet-stream"))
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Default.MusicNote, null)
                Text("Import MIDI file instead")
            }
            Text(
                "If the piece already exists as a MIDI file (from MuseScore or elsewhere), " +
                    "importing it skips recognition entirely — the most accurate reference of all.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (loading) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(
                        "  Preparing pages…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (pages.isNotEmpty()) {
                Text("Selected pages: ${pages.size}", style = MaterialTheme.typography.titleSmall)
                pages.forEach { bmp ->
                    Box(
                        Modifier.fillMaxWidth().padding(4.dp)
                            .background(Color.White, RoundedCornerShape(8.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        val b = remember(bmp) { previewBitmap(bmp, maxDim = 800) }
                        b?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxWidth(), filterQuality = FilterQuality.High) }
                    }
                }
                OutlinedButton(onClick = { pages = emptyList() }) { Text("Clear") }
            }

            if (converting) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Description, null, tint = MaterialTheme.colorScheme.primary)
                    Text(
                        "Converting in the background — we'll send a notification when it's ready to practice.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
                progress?.let { p ->
                    if (p.failed) {
                        // The service reports the reason (bad API key, service
                        // unreachable, unreadable photo). Show it and let the
                        // user try again rather than spinning forever.
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Warning, null, tint = MaterialTheme.colorScheme.error)
                            Text(
                                p.message ?: "Conversion failed.",
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                        OutlinedButton(
                            onClick = { ConversionStatus.clear() },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Dismiss") }
                    } else {
                        LinearProgressIndicator(
                            progress = { p.fraction },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            "Page ${p.page} of ${p.total}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } ?: LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                OutlinedButton(
                    onClick = {
                        val pending = state.pendingJobId()
                        if (pending != null) {
                            val p = pending
                            scope.launch { attempt { state.apiClient().cancelSongJob(p) } }
                            state.clearPendingJob()
                        }
                        ConversionStatus.clear()
                        ConversionService.cancel(context)
                        converting = false
                    },
                ) {
                    Text("Cancel conversion")
                }
            }

            if (checking) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(
                        "Checking photo quality…",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }

            error?.let {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Warning, null, tint = MaterialTheme.colorScheme.error)
                    Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(start = 8.dp))
                }
            }

            Button(
                enabled = !converting && !checking,
                onClick = {
                    if (pages.isEmpty()) {
                        error = "Add at least one page first."
                        return@Button
                    }
                    val tempo = bpm
                    if (tempo == null) {
                        error = "Tempo must be a whole number between 20 and 400 BPM."
                        return@Button
                    }
                    error = null
                    val name = title.trim().ifBlank { "Untitled" }
                    state.defaultTitle = name
                    state.defaultBpm = tempo
                    // Ask the server whether the photos are readable before
                    // uploading. OMR cannot recover stems and barlines a blurry
                    // photo never captured, and that failure is silent, so
                    // catching it here turns a wrong score into a retake prompt.
                    checking = true
                    scope.launch {
                        val shots = pages.mapIndexed { i, bytes -> "page-${i + 1}.png" to bytes }
                        val verdicts = attempt { state.apiClient().checkPageQuality(shots) }
                            .getOrDefault(emptyList())
                        checking = false
                        val unreadable = verdicts.firstOrNull { !it.ok }
                        if (unreadable != null) {
                            error = unreadable.message.ifBlank {
                                "That photo is too blurry to read reliably. Retake it closer, " +
                                    "in brighter even light, with the phone square to the page."
                            }
                            return@launch
                        }
                        if (
                            android.os.Build.VERSION.SDK_INT >= 33 &&
                            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                                android.content.pm.PackageManager.PERMISSION_GRANTED
                        ) {
                            requestNotifications.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                        } else {
                            ConversionService.start(context, name, state.apiUrl, state.apiKey, pages, tempo)
                            converting = true
                            pages = emptyList()
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Upload & convert to notes")
            }

            Text("Or, to build a song by hand:", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedButton(
                onClick = {
                    state.defaultTitle = title
                    state.defaultBpm = bpm ?: 120
                    val id = state.repository.save(com.notecoach.shared.model.ReferenceScore(title.trim().ifBlank { "Untitled" }, bpm ?: 120, emptyList()))
                    onDone(id)
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Start from scratch (add notes manually)")
            }
        }
    }
}

private var _pendingCameraFile: File? = null

private fun launchCamera(context: Context, launcher: androidx.activity.result.ActivityResultLauncher<Uri>) {
    val dir = File(context.cacheDir, "images").apply { mkdirs() }
    val file = File(dir, "cap_${System.currentTimeMillis()}.jpg")
    val uri = FileProvider.getUriForFile(context, "com.notecoach.app.fileprovider", file)
    _pendingCameraFile = file
    runCatching { launcher.launch(uri) }
        .onFailure {
            _pendingCameraFile = null
        }
}

/** Decode an image file into JPEG bytes, downscaled so the long edge is <= [maxDimension]. */
private fun decodeFileToImage(file: File, maxDimension: Int): ByteArray {
    if (!file.exists() || file.length() == 0L) error("camera produced an empty file")
    // Try to preserve original if it's a JPEG and reasonable size
    val raw = file.readBytes()
    return decodeBytesToImage(raw, maxDimension)
}

/**
 * Decode raw image bytes (JPEG/HEIC) into PNG, downscaling the long edge to <= [maxDimension].
 *
 * The decoded bitmap MUST have the EXIF orientation applied and baked in: iPhone/DSLR photos
 * carry an orientation tag (commonly 6 = rotate 90°) rather than storing rotated pixels. If we
 * drop it, the page uploads sideways and the OMR staff detector -- which looks for long
 * horizontal lines -- finds zero staves.
 *
 * On API 28+ [android.graphics.ImageDecoder] applies EXIF orientation (and reads HEIC) for us.
 * On API 26-27 we decode with BitmapFactory and rotate manually from the EXIF tag (JPEG only,
 * which is all BitmapFactory understands at that API level anyway).
 */
private fun decodeBytesToImage(raw: ByteArray, maxDimension: Int): ByteArray {
    if (raw.isEmpty()) error("image file is empty")

    val bmp: Bitmap = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
        decodeWithImageDecoder(raw, maxDimension)
    } else {
        decodeWithBitmapFactory(raw, maxDimension)
    }

    return ByteArrayOutputStream().use { out ->
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        out.toByteArray()
    }
}

/** Decoder used on API 28+; applies EXIF orientation and supports HEIC/JPEG/PNG. */
@androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.P)
private fun decodeWithImageDecoder(raw: ByteArray, maxDimension: Int): Bitmap {
    val source = android.graphics.ImageDecoder.createSource(java.nio.ByteBuffer.wrap(raw))
    return android.graphics.ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        // A software bitmap keeps compress()/cropping reliable; hardware bitmaps can't be
        // read back and are rejected by some downstream Bitmap operations.
        decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
        val w = info.size.width
        val h = info.size.height
        val scale = maxDimension.toFloat() / maxOf(w, h).toFloat()
        if (scale < 1f) {
            decoder.setTargetSize((w * scale).toInt(), (h * scale).toInt())
        }
    }
}

/** Decoder used on API 26-27; BitmapFactory ignores EXIF, so rotate explicitly. */
private fun decodeWithBitmapFactory(raw: ByteArray, maxDimension: Int): Bitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true; inPreferredConfig = Bitmap.Config.ARGB_8888 }
    BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) error("unrecognized image format")

    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDimension) sample *= 2
    val opts = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size, opts) ?: error("decode failed")
    return applyExifOrientation(bmp, readExifOrientation(raw))
}

/** Read the JPEG EXIF orientation (1 = normal) from raw bytes, defaulting to normal on any error. */
private fun readExifOrientation(raw: ByteArray): Int = try {
    android.media.ExifInterface(java.io.ByteArrayInputStream(raw)).getAttributeInt(
        android.media.ExifInterface.TAG_ORIENTATION,
        android.media.ExifInterface.ORIENTATION_NORMAL,
    )
} catch (_: Exception) {
    android.media.ExifInterface.ORIENTATION_NORMAL
}

/** Return [bmp] rotated/flipped to match an EXIF [orientation] value, or [bmp] if already upright. */
private fun applyExifOrientation(bmp: Bitmap, orientation: Int): Bitmap {
    val m = android.graphics.Matrix()
    when (orientation) {
        android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.setScale(-1f, 1f)
        android.media.ExifInterface.ORIENTATION_ROTATE_180 -> m.setRotate(180f)
        android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.setScale(1f, -1f)
        android.media.ExifInterface.ORIENTATION_TRANSPOSE -> { m.setRotate(90f); m.postScale(-1f, 1f) }
        android.media.ExifInterface.ORIENTATION_ROTATE_90 -> m.setRotate(90f)
        android.media.ExifInterface.ORIENTATION_TRANSVERSE -> { m.setRotate(270f); m.postScale(-1f, 1f) }
        android.media.ExifInterface.ORIENTATION_ROTATE_270 -> m.setRotate(270f)
        else -> return bmp
    }
    val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
    if (rotated != bmp) bmp.recycle()
    return rotated
}

/**
 * Decode a stored page into a smaller bitmap for on-screen preview only. We
 * pre-downscale with progressive halving (an anti-aliased box average) so the
 * GPU never has to scale the full-resolution image down in one step, which
 * creates Moire streaks across fine staff lines.
 */
private fun previewBitmap(bytes: ByteArray, maxDim: Int = 1440): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDim) sample *= 2
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
    return downscaleForPreview(bmp, maxDim)
}

/** Anti-aliased downscale via repeated 2x halving, then a final resize. */
private fun downscaleForPreview(src: Bitmap, maxDim: Int): Bitmap {
    var cur = src
    while (maxOf(cur.width, cur.height) / 2 >= maxDim) {
        cur = Bitmap.createScaledBitmap(cur, (cur.width / 2).coerceAtLeast(1), (cur.height / 2).coerceAtLeast(1), true)
    }
    val maxSide = maxOf(cur.width, cur.height)
    if (maxSide > maxDim) {
        val scale = maxDim.toFloat() / maxSide
        cur = Bitmap.createScaledBitmap(cur, (cur.width * scale).toInt().coerceAtLeast(1), (cur.height * scale).toInt().coerceAtLeast(1), true)
    }
    return cur
}

/** Decode an image Uri into JPEG bytes, downscaled so the long edge is <= [maxDimension]. */
private fun decodeUriToImage(context: Context, uri: Uri, maxDimension: Int): ByteArray {
    // Read the whole stream once; content-resolver streams (camera HEIC,
    // FileProvider photos) often don't support mark/reset, so never rewind.
    val raw = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        ?: error("no stream")
    return decodeBytesToImage(raw, maxDimension)
}

/** Render all pages of a PDF into JPEG byte arrays. */
private fun renderPdfPages(context: Context, uri: Uri): List<ByteArray> {
    val fd: ParcelFileDescriptor = context.contentResolver.openFileDescriptor(uri, "r") ?: error("no fd")
    fd.use { pfd ->
        val renderer = PdfRenderer(pfd)
        val out = ArrayList<ByteArray>()
        for (i in 0 until renderer.pageCount) {
            renderer.openPage(i).use { page ->
                val w = page.width * 2
                val h = page.height * 2
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(android.graphics.Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                ByteArrayOutputStream().use { bos ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 95, bos)
                    out += bos.toByteArray()
                }
            }
        }
        renderer.close()
        return out
    }
}
/** The picker's display name for a chosen document, or null. */
private fun queryDisplayName(context: Context, uri: Uri): String? =
    runCatching {
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
        }
    }.getOrNull()
