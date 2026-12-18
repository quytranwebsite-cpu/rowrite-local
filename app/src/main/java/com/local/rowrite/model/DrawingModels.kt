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

enum class DrawTool { PEN, HIGHLIGHTER, ERASER }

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
    val syncKey: String? = null
)

object PageStorage {
    fun toJson(pages: List<NotePage>): String {
        val arr = JSONArray()
        for (page in pages) {
            val pObj = JSONObject()
            pObj.put("id", page.id)
            pObj.put("title", page.title)
            pObj.put("createdAt", page.createdAt)
            pObj.put("important", page.important)
            if (page.syncKey != null) pObj.put("syncKey", page.syncKey)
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
                    syncKey = if (pObj.has("syncKey")) pObj.getString("syncKey") else null
                )
            )
        }
        return result
    }
}
