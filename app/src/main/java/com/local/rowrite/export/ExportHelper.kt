package com.local.rowrite.export

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.local.rowrite.model.NotePage
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ExportHelper {

    fun exportPng(
        context: Context,
        page: NotePage,
        sensorWidth: Float,
        sensorHeight: Float,
        usePressure: Boolean
    ): Uri? {
        val outW = 1480
        val outH = (outW * (sensorHeight / sensorWidth)).toInt().coerceIn(800, 2800)
        val bitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        val scaleX = outW / sensorWidth
        val scaleY = outH / sensorHeight

        for (stroke in page.strokes) {
            if (stroke.points.isEmpty()) continue
            paint.color = stroke.colorArgb.toInt()
            if (stroke.points.size == 1) {
                val p = stroke.points[0]
                paint.strokeWidth = strokeWidth(stroke.baseWidth, p.pressure, usePressure) * 2f
                canvas.drawPoint(p.x * scaleX, p.y * scaleY, paint)
                continue
            }
            for (i in 1 until stroke.points.size) {
                val a = stroke.points[i - 1]
                val b = stroke.points[i]
                val avgP = (a.pressure + b.pressure) * 0.5f
                paint.strokeWidth = strokeWidth(stroke.baseWidth, avgP, usePressure) * 2f
                canvas.drawLine(a.x * scaleX, a.y * scaleY, b.x * scaleX, b.y * scaleY, paint)
            }
        }

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val filename = "RoWrite_${page.id}_$stamp.png"

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/RoWriteLocal")
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
            }
            uri
        } else {
            val dir = File(context.cacheDir, "exports").apply { mkdirs() }
            val file = File(dir, filename)
            FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }
    }

    fun exportSvg(
        context: Context,
        page: NotePage,
        sensorWidth: Float,
        sensorHeight: Float,
        usePressure: Boolean
    ): Uri? {
        val sb = StringBuilder()
        sb.append(
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${sensorWidth.toInt()} ${sensorHeight.toInt()}" width="${sensorWidth.toInt()}" height="${sensorHeight.toInt()}">"""
        ).append('\n')
        sb.append("""  <rect width="100%" height="100%" fill="#FFFFFF"/>""").append('\n')

        for (stroke in page.strokes) {
            if (stroke.points.isEmpty()) continue
            val hexColor = String.format("#%06X", stroke.colorArgb.toInt() and 0xFFFFFF)
            val avgP = stroke.points.map { it.pressure }.average().toFloat()
            val sw = strokeWidth(stroke.baseWidth, avgP, usePressure) * (sensorWidth / 700f)
            if (stroke.points.size == 1) {
                val p = stroke.points[0]
                sb.append(
                    """  <circle cx="${"%.1f".format(Locale.US, p.x)}" cy="${"%.1f".format(Locale.US, p.y)}" r="${"%.1f".format(Locale.US, sw * 0.5f)}" fill="$hexColor"/>"""
                ).append('\n')
            } else {
                val path = StringBuilder()
                stroke.points.forEachIndexed { idx, pt ->
                    val cmd = if (idx == 0) "M" else "L"
                    path.append(cmd)
                        .append("%.1f".format(Locale.US, pt.x))
                        .append(' ')
                        .append("%.1f".format(Locale.US, pt.y))
                        .append(' ')
                }
                sb.append(
                    """  <path d="${path.toString().trim()}" fill="none" stroke="$hexColor" stroke-width="${"%.1f".format(Locale.US, sw)}" stroke-linecap="round" stroke-linejoin="round"/>"""
                ).append('\n')
            }
        }
        sb.append("</svg>\n")

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val filename = "RoWrite_${page.id}_$stamp.svg"
        val bytes = sb.toString().toByteArray(Charsets.UTF_8)

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/svg+xml")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOCUMENTS + "/RoWriteLocal")
            }
            val uri = context.contentResolver.insert(MediaStore.Files.getContentUri("external"), values)
            if (uri != null) {
                context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            }
            uri
        } else {
            val dir = File(context.cacheDir, "exports").apply { mkdirs() }
            val file = File(dir, filename)
            file.writeBytes(bytes)
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }
    }

    fun shareFile(context: Context, uri: Uri, mimeType: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, "Chia sẻ ghi chú").apply {
            // Called with the Application context from the ViewModel, so a new task is required.
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }

    fun strokeWidth(baseWidth: Float, pressure: Float, usePressure: Boolean): Float {
        if (!usePressure) return baseWidth
        val normalized = (pressure / 1024f).coerceIn(0.15f, 2.5f)
        return (baseWidth * (0.4f + normalized * 0.9f)).coerceIn(1.2f, 18f)
    }
}
