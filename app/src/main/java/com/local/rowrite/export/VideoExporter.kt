package com.local.rowrite.export

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import com.local.rowrite.model.NotePage
import java.io.File

/**
 * Renders the writing of a page as an MP4 (H.264) video, like the replay in the app.
 * Uses the platform encoder only (no extra libraries, fully offline).
 */
object VideoExporter {
    private const val WIDTH = 720
    private const val HEIGHT = 1008 // A5 portrait, even sizes for the encoder
    private const val FPS = 30
    private const val MIME = "video/avc"

    /**
     * @param onProgress called with 0..1 while encoding (from the calling thread)
     * @return the Uri of the saved video, or null on failure
     */
    fun export(
        context: Context,
        page: NotePage,
        usePressure: Boolean,
        durationSec: Int = 10,
        onProgress: (Float) -> Unit = {}
    ): Uri? {
        val totalPoints = page.strokes.sumOf { it.points.size }
        if (totalPoints == 0) return null
        val drawFrames = (durationSec * FPS).coerceIn(FPS, 60 * FPS)
        val holdFrames = FPS * 2 // keep the finished page on screen for 2 s
        val tmp = File(context.cacheDir, "exports").apply { mkdirs() }
            .let { File(it, "replay_${System.currentTimeMillis()}.mp4") }

        val format = MediaFormat.createVideoFormat(MIME, WIDTH, HEIGHT).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 3_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var surface: android.view.Surface? = null
        try {
            codec = MediaCodec.createEncoderByType(MIME)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = codec.createInputSurface()
            codec.start()
            muxer = MediaMuxer(tmp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val state = DrainState()
            val total = drawFrames + holdFrames
            for (f in 0 until total) {
                val shown = if (f >= drawFrames) totalPoints else ((f + 1).toLong() * totalPoints / drawFrames).toInt()
                val canvas = surface.lockHardwareCanvas()
                try {
                    ExportHelper.drawPage(canvas, page, WIDTH.toFloat(), HEIGHT.toFloat(), usePressure, shown)
                } finally {
                    surface.unlockCanvasAndPost(canvas)
                }
                drain(codec, muxer, state, endOfStream = false)
                if (f % 10 == 0) onProgress(f.toFloat() / total)
            }
            codec.signalEndOfInputStream()
            drain(codec, muxer, state, endOfStream = true)
            onProgress(1f)
        } catch (e: Throwable) {
            tmp.delete()
            return null
        } finally {
            try { codec?.stop() } catch (e: Throwable) { }
            try { codec?.release() } catch (e: Throwable) { }
            try { surface?.release() } catch (e: Throwable) { }
            try { muxer?.stop() } catch (e: Throwable) { }
            try { muxer?.release() } catch (e: Throwable) { }
        }
        if (!tmp.exists() || tmp.length() == 0L) return null
        val name = "QUYTM_${ExportHelper.safeName(page.title)}_${ExportHelper.stamp()}.mp4"
        val uri = ExportHelper.saveBytes(context, name, "video/mp4", Environment.DIRECTORY_MOVIES) { out ->
            tmp.inputStream().use { it.copyTo(out) }
        }
        tmp.delete()
        return uri
    }

    private class DrainState {
        var track = -1
        var started = false
        var frames = 0L
    }

    private fun drain(codec: MediaCodec, muxer: MediaMuxer, st: DrainState, endOfStream: Boolean) {
        val info = MediaCodec.BufferInfo()
        var idleLoops = 0
        while (true) {
            val idx = codec.dequeueOutputBuffer(info, 10_000)
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return
                    idleLoops++
                    if (idleLoops > 300) return // ~3 s without output: give up waiting for EOS
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    st.track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    st.started = true
                }
                idx >= 0 -> {
                    val buf = codec.getOutputBuffer(idx)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        info.size = 0
                    }
                    if (buf != null && info.size > 0 && st.started) {
                        // Surface timestamps follow wall-clock; use a fixed frame clock instead
                        info.presentationTimeUs = st.frames * 1_000_000L / FPS
                        st.frames++
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        muxer.writeSampleData(st.track, buf, info)
                    }
                    codec.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }
}
