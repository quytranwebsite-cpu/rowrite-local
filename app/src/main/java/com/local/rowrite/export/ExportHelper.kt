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
import com.local.rowrite.model.InkStroke
import com.local.rowrite.model.NotePage
import com.local.rowrite.model.PaperSpec
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ExportHelper {

    /** Draws one page onto an Android canvas of size w x h (white background). */
    fun drawPage(canvas: Canvas, page: NotePage, w: Float, h: Float, usePressure: Boolean) {
        canvas.drawColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val scaleX = w / PaperSpec.SENSOR_WIDTH
        val scaleY = h / PaperSpec.SENSOR_HEIGHT
        val widthScale = w / 1080f * 2f
        for (stroke in page.strokes) {
            drawStroke(canvas, paint, stroke, scaleX, scaleY, widthScale, usePressure)
        }
    }

    private fun drawStroke(
        canvas: Canvas,
        paint: Paint,
        stroke: InkStroke,
        scaleX: Float,
        scaleY: Float,
        widthScale: Float,
        usePressure: Boolean
    ) {
        val pts = stroke.points
        if (pts.isEmpty()) return
        val argb = stroke.colorArgb.toInt()
        paint.color = if (stroke.highlighter) (argb and 0x00FFFFFF) or 0x60000000 else argb
        if (pts.size == 1) {
            val p = pts[0]
            paint.strokeWidth = strokeWidth(stroke, p.pressure, usePressure) * widthScale
            canvas.drawPoint(p.x * scaleX, p.y * scaleY, paint)
            return
        }
        if (stroke.highlighter) {
            val path = android.graphics.Path()
            path.moveTo(pts[0].x * scaleX, pts[0].y * scaleY)
            for (i in 1 until pts.size) path.lineTo(pts[i].x * scaleX, pts[i].y * scaleY)
            paint.strokeWidth = strokeWidth(stroke, 0f, false) * widthScale
            canvas.drawPath(path, paint)
            return
        }
        for (i in 1 until pts.size) {
            val a = pts[i - 1]
            val b = pts[i]
            paint.strokeWidth = strokeWidth(stroke, (a.pressure + b.pressure) * 0.5f, usePressure) * widthScale
            canvas.drawLine(a.x * scaleX, a.y * scaleY, b.x * scaleX, b.y * scaleY, paint)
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

    private fun saveBytes(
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
                val collection = if (publicDir == Environment.DIRECTORY_PICTURES) {
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                } else {
                    MediaStore.Files.getContentUri("external")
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
        val normalized = (pressure / (PaperSpec.MAX_PRESSURE / 2f)).coerceIn(0.15f, 2f)
        return (stroke.baseWidth * (0.35f + normalized * 0.65f)).coerceIn(0.8f, 24f)
    }

    private fun stamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun safeName(s: String): String =
        s.replace(Regex("[^A-Za-z0-9_-]"), "_").take(30).ifEmpty { "note" }
}
