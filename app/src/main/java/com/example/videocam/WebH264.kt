package com.example.videocam

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.view.Surface
import java.io.DataOutputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Hardware H.264 for up to two browsers over WebSockets. One encoder, drawn by the preview's GPU pass, feeds both. */
class WebH264(
    private val grade: () -> PreviewGrade,
    private val rotation: () -> Int,
    private val shortSide: () -> Int,
    private val taken: () -> Boolean // the nearby-phone monitor owns the encoder output, or JPEG is chosen
) {
    private class Viewer(val sock: Socket) {
        val queue = LinkedBlockingQueue<ByteArray>(30)
        @Volatile var needKey = true
    }

    private val viewers = CopyOnWriteArrayList<Viewer>()
    private var encoder: Thread? = null
    private var config: ByteArray? = null
    @Volatile private var wantKey = false

    fun close() { viewers.forEach { runCatching { it.sock.close() } } }

    fun serve(sock: Socket, key: String, raw: OutputStream) {
        val accept = android.util.Base64.encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
            android.util.Base64.NO_WRAP
        )
        raw.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
        raw.flush()
        val v = Viewer(sock)
        synchronized(this) {
            // closing without sending anything makes the page use the JPEG stream instead
            if (taken() || viewers.size >= 2) return
            config?.let { v.queue.offer(it) }
            viewers.add(v)
            wantKey = true
            startEncoder()
        }
        try {
            sock.sendBufferSize = 256 * 1024
            runCatching { sock.tcpNoDelay = true; sock.trafficClass = 0x88 }
            val out = DataOutputStream(raw.buffered(32 * 1024))
            while (!sock.isClosed && !taken()) {
                val m = v.queue.poll(1, TimeUnit.SECONDS) ?: message(0, ByteArray(0)) // notices a closed tab
                out.write(0x82)
                if (m.size < 126) out.write(m.size)
                else if (m.size < 65536) { out.write(126); out.writeShort(m.size) }
                else { out.write(127); out.writeLong(m.size.toLong()) }
                out.write(m)
                out.flush()
            }
        } catch (_: Exception) {
        } finally {
            viewers.remove(v)
        }
    }

    private fun message(type: Int, vararg parts: ByteArray): ByteArray {
        val b = ByteBuffer.allocate(1 + parts.sumOf { it.size }).put(type.toByte())
        parts.forEach { b.put(it) }
        return b.array()
    }

    private fun int(x: Int) = ByteBuffer.allocate(4).putInt(x).array()

    /** Call only while holding the lock. */
    private fun startEncoder() {
        if (encoder != null) return
        encoder = Thread {
            try {
                encode()
            } catch (e: Exception) {
                android.util.Log.w("IrisCam", "Browser H.264 failed", e)
                close()
                viewers.clear()
            }
            synchronized(this) {
                encoder = null
                config = null
                if (viewers.isNotEmpty() && !taken()) startEncoder()
            }
        }.also { it.start() }
    }

    private fun encode() {
        var codec: MediaCodec? = null
        var surface: Surface? = null
        var current = emptyList<Int>()
        var max1080 = true
        var high = true
        var turn = -1
        var turnAt = 0L
        var lastPts = 0L
        var rate = 0
        var congested = false
        var windowAt = System.currentTimeMillis()
        fun release() {
            if (surface != null && grade().mirror === surface) grade().mirror = null
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            surface?.release()
            codec = null; surface = null; current = emptyList()
        }
        try {
            val info = MediaCodec.BufferInfo()
            while (viewers.isNotEmpty() && !taken()) {
                val now = System.currentTimeMillis()
                val deg = rotation()
                if (deg != turn || now - turnAt > 1000) {
                    turn = deg; turnAt = now
                    val m = message(3, int(deg))
                    viewers.forEach { it.queue.offer(m) }
                }
                val g = grade()
                val sw = g.srcW
                val sh = g.srcH
                if (sw == 0 || sh == 0) { Thread.sleep(100); continue }
                val p = if (max1080) shortSide() else 720
                fun round(x: Int) = (x + 8) / 16 * 16
                val w = if (sw <= sh) p else round(p * sw / sh)
                val h = if (sw <= sh) round(p * sh / sw) else p
                val want = listOf(w, h)
                if (want != current) {
                    release()
                    current = want
                    rate = if (p == 1080) 16_000_000 else 10_000_000
                    val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                        setInteger(MediaFormat.KEY_BIT_RATE, rate)
                        setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        setInteger(MediaFormat.KEY_LATENCY, 1)
                        if (android.os.Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    }
                    if (high) {
                        f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                        f.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41)
                    }
                    val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    codec = c
                    try {
                        c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    } catch (e: Exception) {
                        if (high) high = false else if (p == 1080) max1080 = false else throw e
                        release()
                        continue
                    }
                    surface = c.createInputSurface()
                    c.start()
                    g.mirrorW = w; g.mirrorH = h
                    g.mirrorGate = { true }
                }
                if (g.mirror !== surface) g.mirror = surface
                val c = codec ?: continue
                if (wantKey) {
                    wantKey = false
                    runCatching { c.setParameters(android.os.Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
                }
                val i = c.dequeueOutputBuffer(info, 10_000)
                if (i < 0) continue
                val data = ByteArray(info.size)
                c.getOutputBuffer(i)!!.apply { position(info.offset); limit(info.offset + info.size); get(data) }
                c.releaseOutputBuffer(i, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    val m = message(1, int(current[0]), int(current[1]), int(rotation()), data)
                    synchronized(this) {
                        config = m
                        viewers.forEach { it.needKey = true; it.queue.offer(m) }
                    }
                    turn = -1
                } else {
                    // how long this picture lasts (90 kHz ticks)
                    val ticks = if (lastPts == 0L) 3000 else ((info.presentationTimeUs - lastPts) * 9 / 100).coerceIn(1500L, 18000L).toInt()
                    lastPts = info.presentationTimeUs
                    val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    val m = message(2, byteArrayOf(if (key) 1 else 0), int(ticks), data)
                    for (v in viewers) {
                        // a viewer that falls behind skips to the next full picture, without holding up the other
                        if (v.queue.size > 10) { v.needKey = true; congested = true }
                        else if (key || !v.needKey) { if (v.queue.offer(m)) v.needKey = false }
                    }
                    if (now - windowAt >= 2000) {
                        val top = if (minOf(current[0], current[1]) >= 1080) 16_000_000 else 10_000_000
                        val next = if (congested) (rate * 3 / 4).coerceAtLeast(4_000_000) else (rate / 8 * 9).coerceAtMost(top)
                        if (next != rate) {
                            rate = next
                            runCatching { c.setParameters(android.os.Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, next) }) }
                        }
                        congested = false; windowAt = now
                    }
                }
            }
        } finally {
            release()
        }
    }
}
