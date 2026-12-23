package com.local.rowrite.export

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.vision.digitalink.DigitalInkRecognition
import com.google.mlkit.vision.digitalink.DigitalInkRecognitionModel
import com.google.mlkit.vision.digitalink.DigitalInkRecognitionModelIdentifier
import com.google.mlkit.vision.digitalink.DigitalInkRecognizerOptions
import com.google.mlkit.vision.digitalink.Ink
import com.local.rowrite.model.InkStroke
import kotlinx.coroutines.tasks.await

/**
 * Handwriting -> text with Google ML Kit Digital Ink (runs on the phone).
 * The language model (~20 MB) is downloaded once from Google, then recognition works offline.
 */
object HandwritingRecognizer {

    private fun model(languageTag: String): DigitalInkRecognitionModel {
        val id = DigitalInkRecognitionModelIdentifier.fromLanguageTag(languageTag)
            ?: DigitalInkRecognitionModelIdentifier.fromLanguageTag("en-US")
            ?: throw IllegalStateException("Không có mô hình nhận dạng cho $languageTag")
        return DigitalInkRecognitionModel.builder(id).build()
    }

    suspend fun isModelDownloaded(languageTag: String = "vi"): Boolean = try {
        RemoteModelManager.getInstance().isModelDownloaded(model(languageTag)).await()
    } catch (e: Throwable) {
        false
    }

    suspend fun downloadModel(languageTag: String = "vi") {
        RemoteModelManager.getInstance()
            .download(model(languageTag), DownloadConditions.Builder().build())
            .await()
    }

    /**
     * Recognises a whole page. Strokes are grouped into text lines first (the recogniser
     * works best one line at a time), then the lines are joined with new lines.
     */
    suspend fun recognizePage(strokes: List<InkStroke>, languageTag: String = "vi"): String {
        val inkStrokes = strokes.filter { it.points.isNotEmpty() && !it.highlighter }
        if (inkStrokes.isEmpty()) return ""
        val m = model(languageTag)
        val recognizer = DigitalInkRecognition.getClient(DigitalInkRecognizerOptions.builder(m).build())
        try {
            val lines = groupIntoLines(inkStrokes)
            val out = StringBuilder()
            for (line in lines) {
                val builder = Ink.builder()
                for (st in line) {
                    val sb = Ink.Stroke.builder()
                    val t0 = st.points.first().time
                    st.points.forEachIndexed { i, p ->
                        // Offline pages only store the stroke start time: spread points ~8 ms apart
                        val t = if (p.time > t0) p.time else t0 + i * 8L
                        sb.addPoint(Ink.Point.create(p.x, p.y, t))
                    }
                    builder.addStroke(sb.build())
                }
                val result = recognizer.recognize(builder.build()).await()
                val text = result.candidates.firstOrNull()?.text?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    if (out.isNotEmpty()) out.append('\n')
                    out.append(text)
                }
            }
            return out.toString()
        } finally {
            recognizer.close()
        }
    }

    /** Groups strokes into lines by their vertical centre (top to bottom), keeping writing order in a line. */
    fun groupIntoLines(strokes: List<InkStroke>): List<List<InkStroke>> {
        data class Box(val s: InkStroke, val top: Float, val bottom: Float, val order: Int) {
            val cy get() = (top + bottom) / 2f
        }
        val boxes = strokes.mapIndexed { i, s ->
            Box(s, s.points.minOf { it.y }, s.points.maxOf { it.y }, i)
        }.sortedBy { it.cy }
        val heights = boxes.map { (it.bottom - it.top).coerceAtLeast(60f) }.sorted()
        val typical = heights[heights.size / 2].coerceIn(150f, 900f)
        val lines = mutableListOf<MutableList<Box>>()
        var lineCenter = Float.NaN
        for (b in boxes) {
            if (lines.isEmpty() || kotlin.math.abs(b.cy - lineCenter) > typical * 0.8f) {
                lines.add(mutableListOf(b))
                lineCenter = b.cy
            } else {
                val line = lines.last()
                line.add(b)
                lineCenter = line.map { it.cy }.average().toFloat()
            }
        }
        return lines.map { line -> line.sortedBy { it.order }.map { it.s } }
    }
}
