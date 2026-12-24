package com.local.rowrite.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * Paper / sensor geometry of the Royole RoWrite RY0201 (A5 portrait).
 * Derived from the original app (NoteHelper): sensor * 0.11953514 -> 1080 x 1512 canvas.
 */
object PaperSpec {
    const val SENSOR_WIDTH = 9035f
    const val SENSOR_HEIGHT = 12649f
    const val MAX_PRESSURE = 2047f
    const val ASPECT = SENSOR_WIDTH / SENSOR_HEIGHT
}

enum class DrawTool { PEN, HIGHLIGHTER, ERASER, SELECT }

enum class PaperBackground(val label: String) {
    PLAIN("Trơn"), LINED("Kẻ dòng"), GRID("Ô vuông"), DOTS("Chấm")
}

/** Global ink rendering settings (persisted by the ViewModel). */
object InkSettings {
    /** Draw strokes as smooth curves instead of straight segments. */
    @Volatile
    var smoothing: Boolean = true

    /** Pressure response: < 1 = more sensitive (thicker on light touch), > 1 = less sensitive. */
    @Volatile
    var pressureGamma: Float = 1f
}

const val DEFAULT_NOTEBOOK = "Sổ chung"

data class StrokePoint(
    val x: Float,
    val y: Float,
    val pressure: Float,
    val time: Long
)

data class InkStroke(
    val points: List<StrokePoint>,
    val colorArgb: Long = 0xFF111827,
    val baseWidth: Float = 4f,
    val highlighter: Boolean = false
)

data class NotePage(
    val id: Int,
    val title: String,
    val strokes: List<InkStroke> = emptyList(),
    val createdAt: Long = System.currentTimeMillis(),
    val important: Boolean = false,
    /** Hash of the raw device page this note was imported from (to avoid duplicate imports). */
    val syncKey: String? = null,
    val notebook: String = DEFAULT_NOTEBOOK,
    val background: PaperBackground = PaperBackground.PLAIN,
    /** Text recognised from the handwriting (OCR), if done. */
    val ocrText: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    val tags: List<String> = emptyList(),
    // Global id, the same on every device (Wi-Fi sync)
    val uid: String = java.util.UUID.randomUUID().toString()
)

// A blank page nobody touched yet: not worth syncing (same rule as the Windows app)
fun NotePage.isPristine(): Boolean =
    strokes.isEmpty() && syncKey == null && !important && tags.isEmpty() &&
        kotlin.math.abs(updatedAt - createdAt) < 2000

object PageStorage {
    fun toJson(pages: List<NotePage>): String {
        val arr = JSONArray()
        for (page in pages) {
            val pObj = JSONObject()
            pObj.put("id", page.id)
            pObj.put("uid", page.uid)
            pObj.put("title", page.title)
            pObj.put("createdAt", page.createdAt)
            pObj.put("important", page.important)
            if (page.syncKey != null) pObj.put("syncKey", page.syncKey)
            pObj.put("notebook", page.notebook)
            pObj.put("bg", page.background.name)
            if (page.ocrText != null) pObj.put("ocr", page.ocrText)
            if (page.tags.isNotEmpty()) pObj.put("tags", JSONArray(page.tags))
            pObj.put("updatedAt", page.updatedAt)
            val strokesArr = JSONArray()
            for (s in page.strokes) {
                val sObj = JSONObject()
                sObj.put("color", s.colorArgb)
                sObj.put("width", s.baseWidth.toDouble())
                sObj.put("hl", s.highlighter)
                val ptsArr = JSONArray()
                for (pt in s.points) {
                    val ptArr = JSONArray()
                    ptArr.put(pt.x.toDouble())
                    ptArr.put(pt.y.toDouble())
                    ptArr.put(pt.pressure.toDouble())
                    ptArr.put(pt.time)
                    ptsArr.put(ptArr)
                }
                sObj.put("points", ptsArr)
                strokesArr.put(sObj)
            }
            pObj.put("strokes", strokesArr)
            arr.put(pObj)
        }
        return arr.toString()
    }

    fun fromJson(json: String): List<NotePage> {
        val arr = JSONArray(json)
        val result = ArrayList<NotePage>(arr.length())
        for (i in 0 until arr.length()) {
            val pObj = arr.getJSONObject(i)
            val strokesArr = pObj.getJSONArray("strokes")
            val strokes = ArrayList<InkStroke>(strokesArr.length())
            for (j in 0 until strokesArr.length()) {
                val sObj = strokesArr.getJSONObject(j)
                val ptsArr = sObj.getJSONArray("points")
                val pts = ArrayList<StrokePoint>(ptsArr.length())
                for (k in 0 until ptsArr.length()) {
                    val pt = ptsArr.getJSONArray(k)
                    pts.add(
                        StrokePoint(
                            x = pt.getDouble(0).toFloat(),
                            y = pt.getDouble(1).toFloat(),
                            pressure = pt.getDouble(2).toFloat(),
                            time = pt.getLong(3)
                        )
                    )
                }
                strokes.add(
                    InkStroke(
                        points = pts,
                        colorArgb = sObj.optLong("color", 0xFF111827),
                        baseWidth = sObj.optDouble("width", 4.0).toFloat(),
                        highlighter = sObj.optBoolean("hl", false)
                    )
                )
            }
            result.add(
                NotePage(
                    id = pObj.getInt("id"),
                    title = pObj.getString("title"),
                    strokes = strokes,
                    createdAt = pObj.optLong("createdAt", System.currentTimeMillis()),
                    important = pObj.optBoolean("important", false),
                    syncKey = if (pObj.has("syncKey")) pObj.getString("syncKey") else null,
                    notebook = pObj.optString("notebook", DEFAULT_NOTEBOOK).ifBlank { DEFAULT_NOTEBOOK },
                    background = try {
                        PaperBackground.valueOf(pObj.optString("bg", "PLAIN"))
                    } catch (e: IllegalArgumentException) {
                        PaperBackground.PLAIN
                    },
                    ocrText = if (pObj.has("ocr")) pObj.getString("ocr") else null,
                    updatedAt = pObj.optLong("updatedAt", pObj.optLong("createdAt", System.currentTimeMillis())),
                    tags = pObj.optJSONArray("tags")?.let { a -> List(a.length()) { k -> a.getString(k) } } ?: emptyList(),
                    uid = pObj.optString("uid", "").ifBlank { java.util.UUID.randomUUID().toString() }
                )
            )
        }
        return result
    }
}
