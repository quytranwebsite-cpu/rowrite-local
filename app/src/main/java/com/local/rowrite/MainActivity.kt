package com.local.rowrite

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.local.rowrite.ble.BleConnectionState
import com.local.rowrite.export.ExportHelper
import com.local.rowrite.model.DEFAULT_NOTEBOOK
import com.local.rowrite.model.DrawTool
import com.local.rowrite.model.InkSettings
import com.local.rowrite.model.InkStroke
import com.local.rowrite.model.NotePage
import com.local.rowrite.model.PaperBackground
import com.local.rowrite.model.PaperSpec

class MainActivity : ComponentActivity() {
    private val viewModel: RoWriteViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val settings by viewModel.settings.collectAsState()
            val dark = when (settings.themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            val ctx = LocalContext.current
            // Material You: colours follow the wallpaper on Android 12+
            val scheme = when {
                settings.dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                    if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
                dark -> darkColorScheme(primary = Color(0xFF7AA7FF))
                else -> lightColorScheme(primary = Color(0xFF1F6FEB))
            }
            MaterialTheme(colorScheme = scheme) {
                AppRoot(viewModel)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Quiet Wi-Fi sync with the paired computer, if any
        viewModel.onAppResumed()
    }
}

internal val InkColors = listOf(
    0xFF111827L, 0xFF2563EBL, 0xFFDC2626L, 0xFF16A34AL,
    0xFF9333EAL, 0xFFF59E0BL, 0xFF0891B2L, 0xFFFACC15L
)

// ====================================================================== paper (zoom + draw)

@Composable
internal fun PaperArea(
    viewModel: RoWriteViewModel,
    uiState: RoWriteUiState,
    modifier: Modifier,
    fingerDraws: Boolean = true
) {
    BoxWithConstraints(
        modifier = modifier.padding(horizontal = 12.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        val ratio = PaperSpec.ASPECT
        val matchHeight = (maxWidth / maxHeight) > ratio
        val selectionBox = if (uiState.selection.isNotEmpty()) viewModel.selectionBounds() else null
        ZoomablePaper(
            uiState = uiState,
            selectionBox = selectionBox,
            onTouchStart = viewModel::onTouchStart,
            onTouchMove = viewModel::onTouchMove,
            onTouchEnd = viewModel::onTouchEnd,
            onTouchCancel = viewModel::onTouchCancel,
            fingerDraws = fingerDraws,
            modifier = (if (matchHeight) {
                Modifier.fillMaxHeight().aspectRatio(ratio, matchHeightConstraintsFirst = true)
            } else {
                Modifier.fillMaxWidth().aspectRatio(ratio, matchHeightConstraintsFirst = false)
            })
                .shadow(4.dp, RoundedCornerShape(6.dp))
                .clip(RoundedCornerShape(6.dp))
                .background(Color.White)
        )
    }
}

/**
 * The paper: one finger draws (pen, highlighter, eraser, lasso), two fingers pinch-zoom and pan.
 */
@Composable
internal fun ZoomablePaper(
    uiState: RoWriteUiState,
    selectionBox: FloatArray?,
    onTouchStart: (Float, Float) -> Unit,
    onTouchMove: (Float, Float) -> Unit,
    onTouchEnd: () -> Unit,
    onTouchCancel: () -> Unit,
    modifier: Modifier,
    fingerDraws: Boolean = true
) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val page = uiState.currentPage

    Box(modifier = modifier.clipToBounds()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(fingerDraws) {
                    var lastTapTime = 0L
                    var lastTapPos = Offset.Zero
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        val h = size.height.toFloat().coerceAtLeast(1f)
                        fun toSensor(p: Offset): Offset {
                            val cx = w / 2f
                            val cy = h / 2f
                            val lx = (p.x - offset.x - cx) / scale + cx
                            val ly = (p.y - offset.y - cy) / scale + cy
                            return Offset(lx / w * PaperSpec.SENSOR_WIDTH, ly / h * PaperSpec.SENSOR_HEIGHT)
                        }
                        fun clampOffset(o: Offset, s: Float): Offset {
                            val maxX = (s - 1f) * w / 2f
                            val maxY = (s - 1f) * h / 2f
                            return Offset(o.x.coerceIn(-maxX, maxX), o.y.coerceIn(-maxY, maxY))
                        }
                        if (!fingerDraws) {
                            // View mode: double tap zooms in/out, one finger pans, two fingers pinch
                            val isDouble = down.uptimeMillis - lastTapTime < 320 &&
                                (down.position - lastTapPos).getDistance() < 80f
                            if (isDouble) {
                                lastTapTime = 0L
                                if (scale > 1.01f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    scale = 2.5f
                                    offset = clampOffset((Offset(w / 2f, h / 2f) - down.position) * 1.5f, 2.5f)
                                }
                            } else {
                                lastTapTime = down.uptimeMillis
                                lastTapPos = down.position
                            }
                            down.consume()
                            while (true) {
                                val event = awaitPointerEvent()
                                if (event.changes.none { it.pressed }) break
                                val zoom = event.calculateZoom()
                                val pan = event.calculatePan()
                                val newScale = (scale * zoom).coerceIn(1f, 5f)
                                scale = newScale
                                offset = clampOffset(offset + pan, newScale)
                                event.changes.forEach { it.consume() }
                            }
                            return@awaitEachGesture
                        }
                        val start = toSensor(down.position)
                        onTouchStart(start.x, start.y)
                        down.consume()
                        var multi = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            if (pressed.size >= 2) {
                                if (!multi) {
                                    multi = true
                                    onTouchCancel()
                                }
                                val zoom = event.calculateZoom()
                                val pan = event.calculatePan()
                                val newScale = (scale * zoom).coerceIn(1f, 5f)
                                val maxX = (newScale - 1f) * w / 2f
                                val maxY = (newScale - 1f) * h / 2f
                                scale = newScale
                                offset = Offset(
                                    (offset.x + pan.x).coerceIn(-maxX, maxX),
                                    (offset.y + pan.y).coerceIn(-maxY, maxY)
                                )
                                event.changes.forEach { it.consume() }
                            } else if (!multi) {
                                val c = pressed[0]
                                val sp = toSensor(c.position)
                                onTouchMove(sp.x, sp.y)
                                c.consume()
                            }
                        }
                        if (!multi) onTouchEnd()
                    }
                }
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    }
            ) {
                drawRect(Color.White)
                drawPaperBackground(page.background)
                val sx = size.width / PaperSpec.SENSOR_WIDTH
                val sy = size.height / PaperSpec.SENSOR_HEIGHT
                val smooth = InkSettings.smoothing
                val replay = uiState.replayPoints
                if (replay != null) {
                    var remaining = replay
                    for (s in page.strokes) {
                        if (remaining <= 0) break
                        drawInk(s, sx, sy, uiState.usePressure, remaining, smooth)
                        remaining -= s.points.size
                    }
                } else {
                    page.strokes.forEachIndexed { i, s ->
                        drawInk(s, sx, sy, uiState.usePressure, Int.MAX_VALUE, smooth)
                        if (i in uiState.selection) {
                            // Light halo on selected strokes
                            drawInk(
                                s.copy(colorArgb = 0xFF60A5FA, highlighter = true, baseWidth = 1.5f),
                                sx, sy, false, Int.MAX_VALUE, false
                            )
                        }
                    }
                    uiState.activeStroke?.let { drawInk(it, sx, sy, uiState.usePressure, Int.MAX_VALUE, smooth) }
                }
                // Lasso being drawn
                val lasso = uiState.lasso
                if (lasso.size >= 4) {
                    val path = Path()
                    path.moveTo(lasso[0] * sx, lasso[1] * sy)
                    var k = 2
                    while (k + 1 < lasso.size) {
                        path.lineTo(lasso[k] * sx, lasso[k + 1] * sy)
                        k += 2
                    }
                    drawPath(
                        path,
                        color = Color(0xFF2563EB),
                        style = Stroke(width = 2.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(14f, 10f)))
                    )
                }
                // Selection box
                if (selectionBox != null) {
                    val pad = 60f
                    drawRect(
                        color = Color(0xFF2563EB),
                        topLeft = Offset((selectionBox[0] - pad) * sx, (selectionBox[1] - pad) * sy),
                        size = Size((selectionBox[2] - selectionBox[0] + 2 * pad) * sx, (selectionBox[3] - selectionBox[1] + 2 * pad) * sy),
                        style = Stroke(width = 1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f)))
                    )
                }
            }
        }
        if (scale > 1.01f) {
            SmallFloatingActionButton(
                onClick = {
                    scale = 1f
                    offset = Offset.Zero
                },
                modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp)
            ) {
                Text("${(scale * 100).toInt()}%", fontSize = 11.sp)
            }
        }
    }
}

/** Ruled / grid / dotted paper, same spacing as the PDF export. */
internal fun DrawScope.drawPaperBackground(bg: PaperBackground) {
    if (bg == PaperBackground.PLAIN) return
    val color = Color(0xFFCBD5E1)
    val step = ExportHelper.PATTERN_SPACING * size.width / PaperSpec.SENSOR_WIDTH
    val line = (size.width / 1080f).coerceAtLeast(0.6f)
    when (bg) {
        PaperBackground.LINED -> {
            var y = step * 2
            while (y < size.height) {
                drawLine(color, Offset(0f, y), Offset(size.width, y), strokeWidth = line)
                y += step
            }
        }
        PaperBackground.GRID -> {
            var x = step
            while (x < size.width) {
                drawLine(color, Offset(x, 0f), Offset(x, size.height), strokeWidth = line)
                x += step
            }
            var y = step
            while (y < size.height) {
                drawLine(color, Offset(0f, y), Offset(size.width, y), strokeWidth = line)
                y += step
            }
        }
        PaperBackground.DOTS -> {
            val r = (size.width / 1080f * 2.2f).coerceAtLeast(0.8f)
            var y = step
            while (y < size.height) {
                var x = step
                while (x < size.width) {
                    drawCircle(color, radius = r, center = Offset(x, y))
                    x += step
                }
                y += step
            }
        }
        PaperBackground.PLAIN -> Unit
    }
}

/** Draws a stroke scaled from sensor units; [maxPoints] limits how much is drawn (replay). */
internal fun DrawScope.drawInk(
    stroke: InkStroke,
    scaleX: Float,
    scaleY: Float,
    usePressure: Boolean,
    maxPoints: Int,
    smooth: Boolean
) {
    val pts = stroke.points
    if (pts.isEmpty() || maxPoints <= 0) return
    val n = minOf(pts.size, maxPoints)
    val base = Color(stroke.colorArgb)
    val color = if (stroke.highlighter) base.copy(alpha = 0.38f) else base
    val widthScale = size.width / 1080f * 2f
    if (n == 1) {
        val p = pts[0]
        drawCircle(
            color = color,
            radius = ExportHelper.strokeWidth(stroke, p.pressure, usePressure) * widthScale * 0.5f,
            center = Offset(p.x * scaleX, p.y * scaleY)
        )
        return
    }
    if (stroke.highlighter) {
        val path = Path()
        path.moveTo(pts[0].x * scaleX, pts[0].y * scaleY)
        for (i in 1 until n) path.lineTo(pts[i].x * scaleX, pts[i].y * scaleY)
        drawPath(
            path,
            color = color,
            style = Stroke(width = ExportHelper.strokeWidth(stroke, 0f, false) * widthScale, cap = StrokeCap.Round)
        )
        return
    }
    if (!smooth || n < 3) {
        for (i in 1 until n) {
            val a = pts[i - 1]
            val b = pts[i]
            drawLine(
                color = color,
                start = Offset(a.x * scaleX, a.y * scaleY),
                end = Offset(b.x * scaleX, b.y * scaleY),
                strokeWidth = ExportHelper.strokeWidth(stroke, (a.pressure + b.pressure) * 0.5f, usePressure) * widthScale,
                cap = StrokeCap.Round
            )
        }
        return
    }
    val path = Path()
    for (i in 1 until n - 1) {
        val prev = pts[i - 1]
        val cur = pts[i]
        val next = pts[i + 1]
        val startX = if (i == 1) prev.x else (prev.x + cur.x) * 0.5f
        val startY = if (i == 1) prev.y else (prev.y + cur.y) * 0.5f
        val endX = if (i == n - 2) next.x else (cur.x + next.x) * 0.5f
        val endY = if (i == n - 2) next.y else (cur.y + next.y) * 0.5f
        path.reset()
        path.moveTo(startX * scaleX, startY * scaleY)
        path.quadraticBezierTo(cur.x * scaleX, cur.y * scaleY, endX * scaleX, endY * scaleY)
        drawPath(
            path,
            color = color,
            style = Stroke(
                width = ExportHelper.strokeWidth(stroke, cur.pressure, usePressure) * widthScale,
                cap = StrokeCap.Round
            )
        )
    }
}
