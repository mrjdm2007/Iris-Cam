package com.example.videocam

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.view.Surface
import java.io.DataInputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Camera side: controls and status travel over Bluetooth, 720p H.264 over Wi-Fi. */
class BtStreamer(
    private val control: BtLink,
    private val grade: PreviewGrade,
    private val rotation: () -> Int,
    private val state: ((String) -> Unit) -> Unit,
    private val onCommand: (String, String) -> Unit,
    private val onClosed: () -> Unit
) {
    @Volatile private var running = true
    @Volatile private var video: BtLink? = null
    private var server: ServerSocket? = null
    private var offeredAt = 0L
    @Volatile private var ackAt = 0L
    /** Why the camera side is paused (app in background, settings open), or null while live. */
    @Volatile var pause: String? = null
    @Volatile private var viewerAway = false
    @Volatile private var restart = false
    @Volatile private var shortSide = 720
    @Volatile private var viewerHevc = false
    private var hevcFailed = false
    private val hevcEncoder = Codecs.hardwareHevc(true)
    @Volatile private var highFailed = false
    private val inFlight = AtomicInteger(0)

    fun start() {
        control.onMessage = { type, data ->
            if (type == BtLink.WANT_VIDEO) { // data: 1 = the monitor has no video connection
                viewerAway = false
                viewerHevc = data.getOrNull(1) == 1.toByte()
                if (video?.alive == true && data.firstOrNull() != 1.toByte()) restart = true // fresh key frame on the open connection
                else if (System.currentTimeMillis() - offeredAt > 4000) offerVideo()
            }
            if (type == BtLink.PAUSE) viewerAway = true
            if (type == BtLink.CMD) String(data).split('\n').let { if (it.size == 2) { if (it[0] == "monres") shortSide = if (it[1] == "1080") 1080 else 720 else onCommand(it[0], it[1]) } }
        }
        control.onClosed = { onClosed() }
        Thread {
            while (running && control.alive) {
                val why = pause
                if (why == null) state { control.send(BtLink.STATE, it.toByteArray()) }
                else control.send(BtLink.STATE, org.json.JSONObject().put("paused", why).toString().toByteArray())
                Thread.sleep(400)
            }
        }.start()
        Thread { encodeLoop() }.start()
    }

    /** Microphone samples from the camera phone (48 kHz mono). Dropped when the link is busy, to stay live. */
    fun pushAudio(pcm: ByteArray, n: Int) {
        if (pause == null && !viewerAway && control.pending() < 5) control.send(BtLink.AUDIO, Adpcm.encode(pcm, n))
    }

    fun stop(sayBye: Boolean = false) {
        running = false
        control.onClosed = {}
        if (sayBye) control.bye() else control.close()
        video?.close()
        runCatching { server?.close() }
    }

    private fun addresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && (it.name.startsWith("wlan") || it.name.startsWith("ap") || it.name.startsWith("swlan")) }
            .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().mapNotNull { it.hostAddress }
    }.getOrDefault(emptyList())

    /** Opens a one-time port and tells the monitor, over Bluetooth, where to connect. */
    private fun offerVideo() {
        offeredAt = System.currentTimeMillis()
        video?.close()
        runCatching { server?.close() }
        val s = ServerSocket(0).also { server = it; it.soTimeout = 15_000 }
        val token = UUID.randomUUID().toString()
        Thread {
            runCatching {
                val sock = s.accept()
                sock.soTimeout = 3000
                val got = ByteArray(token.length).also { DataInputStream(sock.getInputStream()).readFully(it) }
                if (String(got) != token) { sock.close(); return@runCatching }
                sock.soTimeout = 0
                sock.tcpNoDelay = true
                sock.trafficClass = 0x88 // ask the network to treat this as video
                inFlight.set(0)
                val link = BtLink(sock.getInputStream(), sock.getOutputStream(), sock, control.peer)
                link.onMessage = { type, _ -> if (type == BtLink.ACK) ackAt = System.currentTimeMillis()
                    if (type == BtLink.ACK) inFlight.updateAndGet { maxOf(0, it - 1) } }
                video = link
                link.start()
            }
            runCatching { s.close() }
        }.start()
        control.send(BtLink.WIFI, "${s.localPort} $token ${addresses().joinToString(" ")}".toByteArray())
    }

    private fun p1080() = shortSide == 1080

    private fun encodeLoop() {
        var codec: MediaCodec? = null
        var surface: Surface? = null
        var current: List<Int> = emptyList()
        var link: BtLink? = null
        var config = ByteArray(0)
        val info = MediaCodec.BufferInfo()
        var bitrate = 8_000_000
        var offered = 0
        var skipped = 0
        fun release() {
            if (surface != null && grade.mirror === surface) grade.mirror = null
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            surface?.release()
            codec = null; surface = null; current = emptyList()
        }
        try {
            while (running && control.alive) {
                val v = video?.takeIf { it.alive }
                val sw = grade.srcW
                val sh = grade.srcH
                if (v == null || sw == 0 || sh == 0 || pause != null || viewerAway) { release(); Thread.sleep(100); continue }
                // short side 720, same shape as the preview, sizes divisible by 16
                fun round(x: Int) = (x + 8) / 16 * 16
                val p = shortSide
                val w = if (sw <= sh) p else round(p * sw / sh)
                val h = if (sw <= sh) round(p * sh / sw) else p
                val hevc = viewerHevc && hevcEncoder && !hevcFailed
                val mime = if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
                val want = listOf(w, h, rotation(), if (hevc) 1 else 0)
                if (want != current || v !== link || restart) {
                    restart = false
                    release()
                    current = want; link = v; inFlight.set(0)
                    bitrate = if (p == 1080) 20_000_000 else 12_000_000
                    val f = MediaFormat.createVideoFormat(mime, w, h).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                        setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                        setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5) // TCP loses nothing, so fewer large key frames
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        setInteger(MediaFormat.KEY_LATENCY, 1)
                        setInteger(MediaFormat.KEY_OPERATING_RATE, 60)
                        if (android.os.Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    }
                    val high = !hevc && !highFailed
                    if (high) {
                        f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                        f.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41)
                    }
                    val c = MediaCodec.createEncoderByType(mime)
                    codec = c
                    try {
                        c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    } catch (e: Exception) {
                        // drop one feature at a time until this phone's encoder accepts the format
                        if (hevc) hevcFailed = true else if (high) highFailed = true else if (p == 1080) shortSide = 720 else throw e
                        release()
                        continue
                    }
                    surface = c.createInputSurface()
                    c.start()
                    grade.mirrorW = w; grade.mirrorH = h
                    // skip camera frames while 4 are still on their way, so delay can't pile up
                    grade.mirrorGate = { offered++; (inFlight.get() < 2).also { if (it) inFlight.incrementAndGet() else skipped++ } }
                    grade.mirror = surface
                }
                val c = codec ?: continue
                if (inFlight.get() >= 2 && System.currentTimeMillis() - ackAt > 1500) { inFlight.set(0); ackAt = System.currentTimeMillis() }
                if (offered >= 60) { // raise quality on a good network, lower it when frames back up
                    bitrate = if (skipped > 8) (bitrate * 3 / 4).coerceAtLeast(4_000_000) else if (skipped == 0) (bitrate * 9 / 8).coerceAtMost(if (p1080()) 35_000_000 else 22_000_000) else bitrate
                    offered = 0; skipped = 0
                    c.setParameters(android.os.Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrate) })
                }
                val i = c.dequeueOutputBuffer(info, 10_000)
                if (i < 0) continue
                val data = ByteArray(info.size)
                c.getOutputBuffer(i)!!.apply { position(info.offset); limit(info.offset + info.size); get(data) }
                c.releaseOutputBuffer(i, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    config = data
                    v.send(BtLink.CONFIG, ByteBuffer.allocate(16 + config.size).putInt(current[0]).putInt(current[1]).putInt(current[2]).putInt(current[3]).put(config).array())
                } else v.send(BtLink.FRAME, data)
            }
        } catch (t: Throwable) {
            android.util.Log.w("IrisCam", "Monitor video failed", t)
            control.close()
        } finally {
            release()
        }
    }
}
