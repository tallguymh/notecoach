package com.notecoach.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

enum class Handle { NONE, TL, TR, BL, BR, T, B, L, R, MOVE }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CropScreen(
    imageBytes: ByteArray,
    onCropped: (ByteArray) -> Unit,
    onCancel: () -> Unit
) {
    val bmp = remember(imageBytes) { BitmapFactory.decodeByteArray(imageBytes, 0, imageBytes.size) }
    if (bmp == null) {
        onCancel()
        return
    }
    var size by remember { mutableStateOf(IntSize.Zero) }
    var rx by remember { mutableFloatStateOf(0f) }
    var ry by remember { mutableFloatStateOf(0f) }
    var rw by remember { mutableFloatStateOf(0f) }
    var rh by remember { mutableFloatStateOf(0f) }
    var handle by remember { mutableStateOf(Handle.NONE) }
    var startRx by remember { mutableFloatStateOf(0f) }
    var startRy by remember { mutableFloatStateOf(0f) }
    var startRw by remember { mutableFloatStateOf(0f) }
    var startRh by remember { mutableFloatStateOf(0f) }
    var startX by remember { mutableFloatStateOf(0f) }
    var startY by remember { mutableFloatStateOf(0f) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Crop") },
                navigationIcon = { IconButton(onClick = onCancel) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null) } }
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = {
                if (size.width > 0 && size.height > 0) {
                    val scale = minOf(size.width.toFloat() / bmp.width.toFloat(), size.height.toFloat() / bmp.height.toFloat())
                    val imgW = bmp.width.toFloat() * scale
                    val imgH = bmp.height.toFloat() * scale
                    val left = (size.width.toFloat() - imgW) / 2f
                    val top = (size.height.toFloat() - imgH) / 2f
                    val srcX = ((rx - left) / scale).roundToInt().coerceIn(0, bmp.width - 1)
                    val srcY = ((ry - top) / scale).roundToInt().coerceIn(0, bmp.height - 1)
                    val srcW = (rw / scale).roundToInt().coerceIn(1, bmp.width - srcX)
                    val srcH = (rh / scale).roundToInt().coerceIn(1, bmp.height - srcY)
                    val cropped = Bitmap.createBitmap(bmp, srcX, srcY, srcW, srcH)
                    val out = ByteArrayOutputStream()
                    cropped.compress(Bitmap.CompressFormat.JPEG, 95, out)
                    onCropped(out.toByteArray())
                    return@FloatingActionButton
                }
            }) {
                Icon(Icons.Default.Check, contentDescription = null)
            }
        }
    ) { pad ->
        Box(
            modifier = Modifier.fillMaxSize().padding(pad),
            contentAlignment = Alignment.Center
        ) {
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().onSizeChanged { s ->
                    size = s
                    if (s.width > 0 && s.height > 0) {
                        val scale = minOf(s.width.toFloat() / bmp.width.toFloat(), s.height.toFloat() / bmp.height.toFloat())
                        val imgW = bmp.width.toFloat() * scale
                        val imgH = bmp.height.toFloat() * scale
                        val left = (s.width.toFloat() - imgW) / 2f
                        val top = (s.height.toFloat() - imgH) / 2f
                        rx = left
                        ry = top
                        rw = imgW
                        rh = imgH
                    }
                }
            )
            Canvas(modifier = Modifier.fillMaxSize().pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { pos ->
                        if (size.width > 0 && size.height > 0) {
                            val scale = minOf(size.width.toFloat() / bmp.width.toFloat(), size.height.toFloat() / bmp.height.toFloat())
                            val imgW = bmp.width.toFloat() * scale
                            val imgH = bmp.height.toFloat() * scale
                            val left = (size.width.toFloat() - imgW) / 2f
                            val top = (size.height.toFloat() - imgH) / 2f
                            val hs = 80f
                            handle = when {
                                pos.x >= rx - hs && pos.x <= rx + hs && pos.y >= ry - hs && pos.y <= ry + hs -> Handle.TL
                                pos.x >= rx + rw - hs && pos.x <= rx + rw + hs && pos.y >= ry - hs && pos.y <= ry + hs -> Handle.TR
                                pos.x >= rx - hs && pos.x <= rx + hs && pos.y >= ry + rh - hs && pos.y <= ry + rh + hs -> Handle.BL
                                pos.x >= rx + rw - hs && pos.x <= rx + rw + hs && pos.y >= ry + rh - hs && pos.y <= ry + rh + hs -> Handle.BR
                                pos.x >= rx && pos.x <= rx + rw && pos.y >= ry - hs && pos.y <= ry + hs -> Handle.T
                                pos.x >= rx && pos.x <= rx + rw && pos.y >= ry + rh - hs && pos.y <= ry + rh + hs -> Handle.B
                                pos.x >= rx - hs && pos.x <= rx + hs && pos.y >= ry && pos.y <= ry + rh -> Handle.L
                                pos.x >= rx + rw - hs && pos.x <= rx + rw + hs && pos.y >= ry && pos.y <= ry + rh -> Handle.R
                                pos.x >= rx && pos.x <= rx + rw && pos.y >= ry && pos.y <= ry + rh -> Handle.MOVE
                                else -> Handle.NONE
                            }
                            startRx = rx
                            startRy = ry
                            startRw = rw
                            startRh = rh
                            startX = pos.x
                            startY = pos.y
                        }
                    },
                    onDrag = { change: PointerInputChange, _: Offset ->
                        if (size.width > 0 && size.height > 0 && handle != Handle.NONE) {
                            val scale = minOf(size.width.toFloat() / bmp.width.toFloat(), size.height.toFloat() / bmp.height.toFloat())
                            val imgW = bmp.width.toFloat() * scale
                            val imgH = bmp.height.toFloat() * scale
                            val left = (size.width.toFloat() - imgW) / 2f
                            val top = (size.height.toFloat() - imgH) / 2f
                            val rightBound = left + imgW
                            val bottomBound = top + imgH
                            val dx = change.position.x - startX
                            val dy = change.position.y - startY
                            when (handle) {
                                Handle.MOVE -> {
                                    rx = startRx + dx
                                    ry = startRy + dy
                                }
                                Handle.TL -> {
                                    rx = startRx + dx
                                    ry = startRy + dy
                                    rw = startRw - dx
                                    rh = startRh - dy
                                }
                                Handle.BR -> {
                                    rw = startRw + dx
                                    rh = startRh + dy
                                }
                                Handle.TR -> {
                                    ry = startRy + dy
                                    rw = startRw + dx
                                    rh = startRh - dy
                                }
                                Handle.BL -> {
                                    rx = startRx + dx
                                    rw = startRw - dx
                                    rh = startRh + dy
                                }
                                Handle.T -> {
                                    ry = startRy + dy
                                    rh = startRh - dy
                                }
                                Handle.B -> {
                                    rh = startRh + dy
                                }
                                Handle.L -> {
                                    rx = startRx + dx
                                    rw = startRw - dx
                                }
                                Handle.R -> {
                                    rw = startRw + dx
                                }
                                Handle.NONE -> {}
                            }
                            rw = rw.coerceIn(40f, imgW)
                            rh = rh.coerceIn(40f, imgH)
                            if (rx < left) rx = left
                            if (ry < top) ry = top
                            if (rx + rw > rightBound) rx = rightBound - rw
                            if (ry + rh > bottomBound) ry = bottomBound - rh
                        }
                        change.consume()
                    },
                    onDragEnd = { handle = Handle.NONE }
                )
            }) {
                if (size.width > 0 && size.height > 0) {
                    val scale = minOf(size.width.toFloat() / bmp.width.toFloat(), size.height.toFloat() / bmp.height.toFloat())
                    val imgW = bmp.width.toFloat() * scale
                    val imgH = bmp.height.toFloat() * scale
                    val left = (size.width.toFloat() - imgW) / 2f
                    val top = (size.height.toFloat() - imgH) / 2f
                    drawRect(color = Color.Black.copy(alpha = 0.5f))
                    val rect = Rect(rx, ry, rx + rw, ry + rh)
                    val path = Path().apply { addRect(rect) }
                    clipPath(path) { drawRect(color = Color.Transparent) }
                    drawRect(color = Color.White, style = Stroke(width = 2.dp.toPx()), topLeft = rect.topLeft, size = rect.size)
                }
            }
        }
    }
}
