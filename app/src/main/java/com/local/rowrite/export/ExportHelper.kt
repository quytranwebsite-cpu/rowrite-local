package com.local.rowrite.export

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.local.rowrite.model.InkSettings
import com.local.rowrite.model.InkStroke
import com.local.rowrite.model.NotePage
import com.local.rowrite.model.PaperBackground
import com.local.rowrite.model.PaperSpec
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ExportHelper {

    /** Spacing of the paper pattern, in sensor units. */
    const val PATTERN_SPACING = 560f

    /** Draws one page onto an Android canvas of size w x h (white paper + pattern + ink). */
    fun drawPage(
        canvas: Canvas,
        page: NotePage,
        w: Float,
        h: Float,
        usePressure: Boolean,
        maxPoints: Int = Int.MAX_VALUE
    ) {
        canvas.drawColor(Color.WHITE)
        drawBackground(canvas, page.background, w, h)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val scaleX = w / PaperSpec.SENSOR_WIDTH
        val scaleY = h / PaperSpec.SENSOR_HEIGHT
        val widthScale = w / 1080f * 2f
        var remaining = maxPoints
        for (stroke in page.strokes) {
            if (remaining <= 0) break
            drawStroke(canvas, paint, stroke, scaleX, scaleY, widthScale, usePressure, remaining)
            remaining -= stroke.points.size
        }
    }

    fun drawBackground(canvas: Canvas, bg: PaperBackground, w: Float, h: Float) {
        if (bg == PaperBackground.PLAIN) return
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFCBD5E1.toInt()
            strokeWidth = (w / 1080f).coerceAtLeast(0.6f)
            style = Paint.Style.STROKE
        }
        val step = PATTERN_SPACING * w / PaperSpec.SENSOR_WIDTH
        when (bg) {
            PaperBackground.LINED -> {
                var y = step * 2
                while (y < h) {
                    canvas.drawLine(0f, y, w, y, paint)
                    y += step
                }
            }
            PaperBackground.GRID -> {
                var x = step
                while (x < w) {
                    canvas.drawLine(x, 0f, x, h, paint)
                    x += step
                }
                var y = step
                while (y < h) {
                    canvas.drawLine(0f, y, w, y, paint)
                    y += step
                }
            }
            PaperBackground.DOTS -> {
                paint.style = Paint.Style.FILL
                val r = (w / 1080f * 2.2f).coerceAtLeast(0.8f)
                var y = step
                while (y < h) {
                    var x = step
                    while (x < w) {
                        canvas.drawCircle(x, y, r, paint)
                        x += step
                    }
                    y += step
                }
            }
            PaperBackground.PLAIN -> Unit
        }
    }

    private fun drawStroke(
        canvas: Canvas,
        paint: Paint,
        stroke: InkStroke,
        scaleX: Float,
        scaleY: Float,
        widthScale: Float,
        usePressure: Boolean,
        maxPoints: Int
    ) {
        val pts = stroke.points
        if (pts.isEmpty() || maxPoints <= 0) return
        val n = minOf(pts.size, maxPoints)
        val argb = stroke.colorArgb.toInt()
        paint.color = if (stroke.highlighter) (argb and 0x00FFFFFF) or 0x60000000 else argb
        if (n == 1) {
            val p = pts[0]
            paint.strokeWidth = strokeWidth(stroke, p.pressure, usePressure) * widthScale
            canvas.drawPoint(p.x * scaleX, p.y * scaleY, paint)
            return
        }
        val path = android.graphics.Path()
        if (stroke.highlighter) {
            // One path so overlapping segments don't darken the highlighter
            path.moveTo(pts[0].x * scaleX, pts[0].y * scaleY)
            for (i in 1 until n) path.lineTo(pts[i].x * scaleX, pts[i].y * scaleY)
            paint.strokeWidth = strokeWidth(stroke, 0f, false) * widthScale
            canvas.drawPath(path, paint)
            return
        }
        if (!InkSettings.smoothing || n < 3) {
            for (i in 1 until n) {
                val a = pts[i - 1]
                val b = pts[i]
                paint.strokeWidth = strokeWidth(stroke, (a.pressure + b.pressure) * 0.5f, usePressure) * widthScale
                canvas.drawLine(a.x * scaleX, a.y * scaleY, b.x * scaleX, b.y * scaleY, paint)
            }
            return
        }
        // Quadratic curves through the mid-points: smooth ink with per-segment pressure width
        for (i in 1 until n - 1) {
            val prev = pts[i - 1]
            val cur = pts[i]
            val next = pts[i + 1]
            val sx = if (i == 1) prev.x else (prev.x + cur.x) * 0.5f
            val sy = if (i == 1) prev.y else (prev.y + cur.y) * 0.5f
            val ex = if (i == n - 2) next.x else (cur.x + next.x) * 0.5f
            val ey = if (i == n - 2) next.y else (cur.y + next.y) * 0.5f
            path.reset()
            path.moveTo(sx * scaleX, sy * scaleY)
            path.quadTo(cur.x * scaleX, cur.y * scaleY, ex * scaleX, ey * scaleY)
            paint.strokeWidth = strokeWidth(stroke, cur.pressure, usePressure) * widthScale
            canvas.drawPath(path, paint)
        }
    }

    fun exportPng(context: Context, page: NotePage, usePressure: Boolean): Uri? {
        val outW = 1440
        val outH = (outW / PaperSpec.ASPECT).toInt()
        val bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        drawPage(Canvas(bitmap), page, outW.toFloat(), outH.toFloat(), usePressure)
        val filename = "QUYTM_${safeName(page.title)}_${stamp()}.png"
        return saveBytes(context, filename, "image/png", Environment.DIRECTORY_PICTURES) { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
    }

    /** One A5 page (420 x 595 pt) per note. */
    fun exportPdf(context: Context, pages: List<NotePage>, usePressure: Boolean, title: String): Uri? {
        if (pages.isEmpty()) return null
        val doc = PdfDocument()
        try {
            val pw = 420
            val ph = 595
            pages.forEachIndexed { idx, page ->
                val info = PdfDocument.PageInfo.Builder(pw, ph, idx + 1).create()
                val pdfPage = doc.startPage(info)
                drawPage(pdfPage.canvas, page, pw.toFloat(), ph.toFloat(), usePressure)
                doc.finishPage(pdfPage)
            }
            val filename = "QUYTM_${safeName(title)}_${stamp()}.pdf"
            return saveBytes(context, filename, "application/pdf", Environment.DIRECTORY_DOCUMENTS) { out ->
                doc.writeTo(out)
            }
        } finally {
            doc.close()
        }
    }

    fun exportSvg(context: Context, page: NotePage, usePressure: Boolean): Uri? {
        val w = PaperSpec.SENSOR_WIDTH.toInt()
        val h = PaperSpec.SENSOR_HEIGHT.toInt()
        val widthScale = PaperSpec.SENSOR_WIDTH / 1080f * 2f
        val sb = StringBuilder()
        sb.append("""<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 $w $h" width="148mm" height="210mm">""").append('\n')
        sb.append("""  <rect width="100%" height="100%" fill="#FFFFFF"/>""").append('\n')
        for (stroke in page.strokes) {
            if (stroke.points.isEmpty()) continue
            val hexColor = String.format("#%06X", stroke.colorArgb.toInt() and 0xFFFFFF)
            val avgP = stroke.points.map { it.pressure }.average().toFloat()
            val sw = strokeWidth(stroke, avgP, usePressure) * widthScale
            val opacity = if (stroke.highlighter) " stroke-opacity=\"0.38\"" else ""
            val path = StringBuilder()
            stroke.points.forEachIndexed { idx, pt ->
                path.append(if (idx == 0) "M" else "L")
                    .append("%.0f".format(Locale.US, pt.x)).append(' ')
                    .append("%.0f".format(Locale.US, pt.y)).append(' ')
            }
            if (stroke.points.size == 1) {
                path.append("l1 0")
            }
            sb.append(
                """  <path d="${path.toString().trim()}" fill="none" stroke="$hexColor"$opacity stroke-width="${"%.1f".format(Locale.US, sw)}" stroke-linecap="round" stroke-linejoin="round"/>"""
            ).append('\n')
        }
        sb.append("</svg>\n")
        val bytes = sb.toString().toByteArray(Charsets.UTF_8)
        val filename = "QUYTM_${safeName(page.title)}_${stamp()}.svg"
        return saveBytes(context, filename, "image/svg+xml", Environment.DIRECTORY_DOCUMENTS) { it.write(bytes) }
    }

    fun saveBytes(
        context: Context,
        filename: String,
        mime: String,
        publicDir: String,
        writer: (java.io.OutputStream) -> Unit
    ): Uri? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "$publicDir/QUYTM_ROWRITE")
                }
                val collection = when (publicDir) {
                    Environment.DIRECTORY_PICTURES -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    Environment.DIRECTORY_MOVIES -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    Environment.DIRECTORY_DOWNLOADS -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
                    else -> MediaStore.Files.getContentUri("external")
                }
                val uri = context.contentResolver.insert(collection, values)
                if (uri != null) {
                    context.contentResolver.openOutputStream(uri)?.use { writer(it) }
                }
                uri
            } else {
                val dir = File(context.cacheDir, "exports").apply { mkdirs() }
                val file = File(dir, filename)
                file.outputStream().use { writer(it) }
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            }
        } catch (e: Throwable) {
            null
        }
    }

    fun shareFiles(context: Context, uris: List<Uri>, mimeType: String) {
        if (uris.isEmpty()) return
        if (uris.size == 1) {
            shareFile(context, uris[0], mimeType)
            return
        }
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = mimeType
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, "Chia sẻ ghi chú").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }

    fun shareFile(context: Context, uri: Uri, mimeType: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, "Chia sẻ ghi chú").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }

    /** Stroke width in "1080-wide canvas" units. */
    fun strokeWidth(stroke: InkStroke, pressure: Float, usePressure: Boolean): Float {
        if (stroke.highlighter) return stroke.baseWidth * 4f
        if (!usePressure) return stroke.baseWidth
        val linear = (pressure / PaperSpec.MAX_PRESSURE).coerceIn(0.02f, 1f)
        val curved = Math.pow(linear.toDouble(), InkSettings.pressureGamma.toDouble()).toFloat()
        val normalized = (curved * 2f).coerceIn(0.15f, 2f)
        return (stroke.baseWidth * (0.35f + normalized * 0.65f)).coerceIn(0.8f, 24f)
    }

    fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    fun safeName(s: String): String =
        s.replace(Regex("[^A-Za-z0-9_-]"), "_").take(30).ifEmpty { "note" }
}
