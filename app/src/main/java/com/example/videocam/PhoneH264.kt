package com.example.videocam

import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.view.Surface
import android.view.TextureView
import java.nio.ByteBuffer

/** Camera side: encodes the preview and sends it over [link] for as long as [ok]. Throws if the encoder fails. */
object H264Sender {
    fun run(link: BtLink, grade: () -> PreviewGrade, rotation: () -> Int, hd: () -> Boolean, ok: () -> Boolean) {
        var codec: MediaCodec? = null
        var surface: Surface? = null
        var current = emptyList<Int>()
        fun release() {
            if (surface != null && grade().mirror === surface) grade().mirror = null
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            surface?.release()
            codec = null; surface = null
        }
        try {
            val info = MediaCodec.BufferInfo()
            while (link.alive && ok()) {
                val g = grade()
                val sw = g.srcW
                val sh = g.srcH
                if (sw == 0 || sh == 0) { Thread.sleep(100); continue }
                val p = if (hd()) 1080 else 720
                fun round(x: Int) = (x + 8) / 16 * 16
                val w = if (sw <= sh) p else round(p * sw / sh)
                val h = if (sw <= sh) round(p * sh / sw) else p
                val want = listOf(w, h, rotation())
                if (want != current) {
                    release()
                    current = want
                    val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h)
                    f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    f.setInteger(MediaFormat.KEY_BIT_RATE, if (p == 1080) 12_000_000 else 7_000_000)
                    f.setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                    f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    f.setInteger(MediaFormat.KEY_PRIORITY, 0)
                    val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    codec = c
                    c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    surface = c.createInputSurface()
                    c.start()
                    g.mirrorW = w; g.mirrorH = h
                    // hold pictures back before encoding when the link is busy, so the stream has no gaps
                    g.mirrorGate = { link.pending() < 4 }
                }
                if (g.mirror !== surface) g.mirror = surface
                val c = codec ?: continue
                val i = c.dequeueOutputBuffer(info, 10_000)
                if (i < 0) continue
                val data = ByteArray(info.size)
                c.getOutputBuffer(i)!!.apply { position(info.offset); limit(info.offset + info.size); get(data) }
                c.releaseOutputBuffer(i, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0)
                    link.send(BtLink.H264_CONFIG, ByteBuffer.allocate(12 + data.size).putInt(current[0]).putInt(current[1]).putInt(current[2]).put(data).array())
                else {
                    val key = if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) 1 else 0
                    link.send(BtLink.H264, ByteBuffer.allocate(1 + data.size).put(key.toByte()).put(data).array())
                }
            }
        } finally {
            release()
        }
    }
}

/** Monitor side: decodes the stream and fits it, upright and unstretched, in this view. */
class H264View(context: Context) : TextureView(context), TextureView.SurfaceTextureListener {
    private var config: ByteArray? = null
    private var codec: MediaCodec? = null
    private var output: Surface? = null
    private var needKey = true
    private var pts = 0L

    init { isOpaque = false; surfaceTextureListener = this }

    @Synchronized
    fun configure(data: ByteArray) { config = data; stop(); post { fit() } }

    /** True if a picture was shown. */
    @Synchronized
    fun frame(data: ByteArray): Boolean {
        val cfg = config ?: return false
        val out = output ?: return false
        return try {
            if (codec == null) {
                val b = ByteBuffer.wrap(cfg)
                val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, b.getInt(0), b.getInt(4))
                f.setByteBuffer("csd-0", ByteBuffer.wrap(cfg.copyOfRange(12, cfg.size)))
                codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also { it.configure(f, out, null, 0); it.start() }
                needKey = true
            }
            if (needKey && data[0].toInt() != 1) return false
            needKey = false
            val c = codec!!
            val i = c.dequeueInputBuffer(50_000)
            if (i >= 0) {
                c.getInputBuffer(i)!!.apply { clear(); put(data, 1, data.size - 1) }
                pts += 33_000
                c.queueInputBuffer(i, 0, data.size - 1, pts, 0)
            } else needKey = true // a lost picture: wait for the next full one
            val info = MediaCodec.BufferInfo()
            var shown = false
            var o = c.dequeueOutputBuffer(info, 10_000)
            while (o != MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (o >= 0) { c.releaseOutputBuffer(o, true); shown = true }
                o = c.dequeueOutputBuffer(info, 0)
            }
            shown
        } catch (_: Exception) {
            stop()
            false
        }
    }

    /** A small upright copy of the picture, or null before the first one. */
    fun snapshot(): android.graphics.Bitmap? {
        val b = ByteBuffer.wrap(config ?: return null)
        val w = b.getInt(0)
        val h = b.getInt(4)
        val small = getBitmap(w * 240 / maxOf(w, h), h * 240 / maxOf(w, h)) ?: return null
        return android.graphics.Bitmap.createBitmap(small, 0, 0, small.width, small.height, Matrix().apply { postRotate(b.getInt(8).toFloat()) }, true)
    }

    @Synchronized
    fun stop() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
    }

    private fun fit() {
        val b = ByteBuffer.wrap(config ?: return)
        if (width == 0 || height == 0) return
        val w = b.getInt(0).toFloat()
        val h = b.getInt(4).toFloat()
        val deg = b.getInt(8)
        val turned = deg % 180 != 0
        val s = minOf(width / (if (turned) h else w), height / (if (turned) w else h))
        val x = width / 2f
        val y = height / 2f
        setTransform(Matrix().apply { postScale(w / width, h / height, x, y); postRotate(deg.toFloat(), x, y); postScale(s, s, x, y) })
    }

    override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) { synchronized(this) { output = Surface(t) }; fit() }
    override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) = fit()
    override fun onSurfaceTextureDestroyed(t: SurfaceTexture): Boolean {
        synchronized(this) { stop(); output?.release(); output = null }
        return true
    }
    override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}
}
