package com.example.videocam

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioDeviceInfo
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import android.view.Surface
import java.io.FileDescriptor
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * MediaCodec + MediaMuxer replacement for MediaRecorder, fed by the GL surface of CropRenderer / the camera.
 * What MediaRecorder could not do: bitrate mode (VBR / CBR / CQ), colour tags (BT.709, limited range, SDR transfer),
 * low-latency realtime priority, and a gapless-enough file split at a key frame.
 *
 * Timestamps: video frames carry the monotonic clock (CropRenderer converts to it); audio is anchored to the same
 * monotonic clock through AudioRecord.getTimestamp. Both tracks are written relative to the first video frame.
 * Records 8-bit.
 */
class GlVideoRecorder(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitrate: Int,
    private val hevc: Boolean,
    /** 0 = VBR, 1 = CBR, 2 = CQ (constant quality; falls back to VBR when the encoder lacks it). */
    private val bitrateMode: Int,
    private val profileLevel: Pair<Int, Int>?,
    private val audioSource: Int,          // MediaRecorder.AudioSource id, or -1 for no audio
    private val micDevice: AudioDeviceInfo?,
    private val orientationHint: Int,
    private val location: Pair<Float, Float>?,
    private val splitBytes: Long,
    private val firstOutput: () -> FileDescriptor, // called by start(), so no file exists until you record
    /** Called on the drain thread at a key frame once [splitBytes] is reached; returns the next file or null to stop splitting. */
    private val nextOutput: () -> FileDescriptor?,
    /** Called after the previous file's muxer was stopped (finalize it) and the new one started. */
    private val onSplit: () -> Unit,
    private val onError: (String) -> Unit,
    private val tenBit: Boolean = false
) {
    private val lock = Object()
    private lateinit var vEnc: MediaCodec
    private var aEnc: MediaCodec? = null
    private var audio: AudioRecord? = null
    private val dsp = AudioDsp(48_000)
    private var pcm = ShortArray(2048)
    private var left = ShortArray(0)
    private var right = ShortArray(0)
    @Volatile private var audioFailed = false
    private var muxer: MediaMuxer? = null
    private var vFormat: MediaFormat? = null
    private var aFormat: MediaFormat? = null
    private var vTrack = -1
    private var aTrack = -1
    private var muxStarted = false
    private var baseUs = -1L
    private var lastVUs = -1L
    private var lastAUs = -1L
    private var bytes = 0L
    private var splitFailed = false
    private var splits = 0
    private var pendingSince = 0L
    /** True when a stop came right after a file split and the new file holds no frames (the earlier files are complete). */
    @Volatile var tailEmpty = false
        private set
    /** Called when the microphone stops delivering sound; the video carries on without it. */
    @Volatile var onAudioLost: ((String) -> Unit)? = null
    private var vDone = false
    private var aDone = true
    private var vThread: Thread? = null
    private var aThread: Thread? = null
    @Volatile private var stopRequested = false
    @Volatile private var stopNs = 0L
    private val pendingV = ArrayList<Pair<ByteArray, MediaCodec.BufferInfo>>()
    @Volatile private var started = false
    private val peak = AtomicInteger(0)
    private val needAudio = audioSource >= 0

    lateinit var surface: Surface
        private set

    /** Peak mic amplitude since the last call (0..32767), like MediaRecorder.getMaxAmplitude. */
    val maxAmplitude: Int get() = peak.getAndSet(0)

    private fun pickEncoder(mime: String): String? {
        var best: String? = null
        for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (!info.isEncoder || !info.supportedTypes.any { it.equals(mime, true) }) continue
            if (info.isHardwareAccelerated && !info.isSoftwareOnly) return info.name
            if (best == null) best = info.name
        }
        return best
    }

    fun prepare() {
        val mime = if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val name = pickEncoder(mime) ?: throw IllegalStateException("No $mime encoder")
        vEnc = MediaCodec.createByCodecName(name)
        val caps = vEnc.codecInfo.getCapabilitiesForType(mime).encoderCapabilities
        val f = MediaFormat.createVideoFormat(mime, width, height)
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        val mode = when (bitrateMode) {
            1 -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            2 -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ
            else -> MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        }
        f.setInteger(
            MediaFormat.KEY_BITRATE_MODE,
            if (caps != null && caps.isBitrateModeSupported(mode)) mode else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        )
        // The picture is display-referred SDR (Rec.709 primaries/transfer); say so, and tag limited range like normal video.
        f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
        f.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        f.setInteger(MediaFormat.KEY_PRIORITY, 0) // realtime
        if (tenBit) {
            f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
            f.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
            f.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
        }
        profileLevel?.let { (p, l) ->
            f.setInteger(MediaFormat.KEY_PROFILE, p)
            f.setInteger(MediaFormat.KEY_LEVEL, l)
        }
        try {
            vEnc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            if (tenBit) throw e // the bare retry below would silently record 8-bit
            // some encoders refuse an optional key: retry with the bare minimum
            try { vEnc.reset() } catch (_: Exception) {}
            val g = MediaFormat.createVideoFormat(mime, width, height)
            g.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            g.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            g.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            g.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            g.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            g.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            vEnc.configure(g, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        surface = vEnc.createInputSurface()

        if (needAudio) {
            val rate = 48_000
            fun open(count: Int): AudioRecord? = runCatching {
                val mask = if (count == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
                val min = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
                val ar = AudioRecord.Builder()
                    .setAudioSource(audioSource)
                    .setAudioFormat(
                        AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
                            .setChannelMask(mask).build()
                    )
                    .setBufferSizeInBytes(maxOf(min * 4, 16384))
                    .build()
                micDevice?.let { ar.setPreferredDevice(it) }
                if (ar.state == AudioRecord.STATE_INITIALIZED) ar else { ar.release(); null }
            }.getOrNull()
            var ar: AudioRecord? = if (SoundStudio.stereo) open(2) else null
            channels = if (ar != null) 2 else 1
            if (ar == null) ar = open(1) ?: throw IllegalStateException("Microphone could not be opened")
            audio = ar
            val ae = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            val af = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels)
            af.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            af.setInteger(MediaFormat.KEY_BIT_RATE, 256_000)
            af.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            ae.configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aEnc = ae
            aDone = false
        }
    }

    fun start() {
        val m = MediaMuxer(firstOutput(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        m.setOrientationHint(orientationHint)
        location?.let { try { m.setLocation(it.first, it.second) } catch (_: Exception) {} }
        muxer = m
        vEnc.start()
        vThread = Thread({ drainVideo() }, "rec-video").also { it.start() }
        aEnc?.let { ae ->
            ae.start()
            audio!!.startRecording()
            aThread = Thread({ audioLoop(ae) }, "rec-audio").also { it.start() }
        }
        started = true
    }

    /** Ends the clip: both tracks finish together, then the file is closed. Throws when no valid video was written. */
    fun stop() {
        if (!started) throw IllegalStateException("not started")
        stopNs = System.nanoTime()
        stopRequested = true
        try { vEnc.signalEndOfInputStream() } catch (_: Exception) {}
        vThread?.join(4000)
        aThread?.join(2000)
        val m = muxer
        muxer = null
        synchronized(lock) {
            if (!muxStarted || vTrack < 0 || baseUs < 0) {
                try { m?.release() } catch (_: Exception) {}
                throw IllegalStateException("no video frames")
            }
            if (splits > 0 && bytes == 0L) { // stopped the instant a split began: the new file is empty, the earlier ones are fine
                tailEmpty = true
                try { m?.release() } catch (_: Exception) {}
                muxStarted = false
                throw IllegalStateException("empty last segment")
            }
            muxStarted = false
        }
        m?.stop()
        m?.release()
    }

    fun reset() { /* MediaRecorder API parity; everything is released in release() */ }

    fun release() {
        stopRequested = true
        try { audio?.stop() } catch (_: Exception) {}
        try { audio?.release() } catch (_: Exception) {}
        try { aEnc?.stop() } catch (_: Exception) {}
        try { aEnc?.release() } catch (_: Exception) {}
        try { vEnc.stop() } catch (_: Exception) {}
        try { vEnc.release() } catch (_: Exception) {}
        synchronized(lock) {
            try { if (muxStarted) muxer?.stop() } catch (_: Exception) {}
            muxStarted = false
            try { muxer?.release() } catch (_: Exception) {}
            muxer = null
        }
        audio = null
        aEnc = null
    }

    // ---------- muxing ----------

    private fun startMuxerIfReady() {
        if (muxStarted) return
        val m = muxer ?: return
        val vf = vFormat ?: return
        val withAudio = needAudio && !audioFailed
        if (withAudio && aFormat == null) return
        vTrack = m.addTrack(vf)
        if (needAudio && !audioFailed) aTrack = m.addTrack(aFormat!!)
        m.start()
        muxStarted = true
        val p = ArrayList(pendingV)
        pendingV.clear()
        for ((a, i) in p) writeVideo(java.nio.ByteBuffer.wrap(a), i)
    }

    private fun writeVideo(buf: java.nio.ByteBuffer, info: MediaCodec.BufferInfo) {
        synchronized(lock) {
            if (!muxStarted) { // waiting for the audio format: keep the first frames instead of losing the opening key frame
                if (pendingV.isEmpty()) pendingSince = SystemClock.elapsedRealtime()
                // never wait for sound for long: start the file without it rather than dropping video
                if (vFormat != null && needAudio && (pendingV.size >= 240 || SystemClock.elapsedRealtime() - pendingSince > 1500L)) {
                    audioFailed = true
                    startMuxerIfReady()
                    onAudioLost?.invoke("Microphone did not start: recording without sound")
                }
                if (!muxStarted) {
                    val a = ByteArray(info.size); buf.get(a)
                    pendingV.add(Pair(a, MediaCodec.BufferInfo().also { it.set(0, info.size, info.presentationTimeUs, info.flags) }))
                    return
                }
            }
            val key = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
            if (baseUs < 0) baseUs = info.presentationTimeUs
            // split at a key frame once the size limit is reached
            if (key && !splitFailed && bytes >= splitBytes) switchFile(info.presentationTimeUs)
            var t = info.presentationTimeUs - baseUs
            if (t <= lastVUs) t = lastVUs + 1
            lastVUs = t
            info.presentationTimeUs = t
            muxer!!.writeSampleData(vTrack, buf, info)
            bytes += info.size
        }
    }

    private fun writeAudio(buf: java.nio.ByteBuffer, info: MediaCodec.BufferInfo) {
        synchronized(lock) {
            if (!muxStarted || baseUs < 0 || aTrack < 0 || audioFailed) return // audio before the first video frame is dropped
            var t = info.presentationTimeUs - baseUs
            if (t < 0) return
            if (t <= lastAUs) t = lastAUs + 1
            lastAUs = t
            info.presentationTimeUs = t
            muxer!!.writeSampleData(aTrack, buf, info)
            bytes += info.size
        }
    }

    private fun switchFile(keyUs: Long) {
        val fd = try { nextOutput() } catch (_: Exception) { null }
        if (fd == null) { splitFailed = true; return }
        try {
            val old = muxer
            old?.stop()
            old?.release()
            val m = MediaMuxer(fd, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            m.setOrientationHint(orientationHint)
            location?.let { try { m.setLocation(it.first, it.second) } catch (_: Exception) {} }
            vTrack = m.addTrack(vFormat!!)
            aTrack = if (needAudio && !audioFailed) m.addTrack(aFormat!!) else -1
            m.start()
            muxer = m
            splits++
            baseUs = keyUs
            lastVUs = -1L
            lastAUs = -1L
            bytes = 0L
            onSplit()
        } catch (e: Exception) {
            splitFailed = true
            onError("Auto-split failed: ${e.message}")
        }
    }

    // ---------- threads ----------

    private fun drainVideo() {
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                val i = vEnc.dequeueOutputBuffer(info, 10_000)
                when {
                    i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> synchronized(lock) { vFormat = vEnc.outputFormat; startMuxerIfReady() }
                    i >= 0 -> {
                        val b = vEnc.getOutputBuffer(i)
                        if (b != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            b.position(info.offset); b.limit(info.offset + info.size)
                            // camera-direct frames are stamped on the boot clock: bring them onto the monotonic clock the audio uses
                            val ns = info.presentationTimeUs * 1000L
                            val boot = SystemClock.elapsedRealtimeNanos()
                            val mono = System.nanoTime()
                            if (abs(ns - boot) < abs(ns - mono)) info.presentationTimeUs = (ns - (boot - mono)) / 1000L
                            writeVideo(b, info)
                        }
                        val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        vEnc.releaseOutputBuffer(i, false)
                        if (eos) break
                    }
                    i == MediaCodec.INFO_TRY_AGAIN_LATER -> if (stopRequested && System.nanoTime() - stopNs > 3_000_000_000L) break
                }
            }
        } catch (e: Exception) {
            onError("Video encoder: ${e.message}")
        }
        vDone = true
    }

    private var channels = 1
    private val dspRight by lazy { AudioDsp(48_000) }

    private fun audioLoop(ae: MediaCodec) {
        val ar = audio ?: return
        val info = MediaCodec.BufferInfo()
        val rate = 48_000L
        var frames = 0L
        var anchorNs = 0L
        val ts = AudioTimestamp()
        var eosSent = false
        try {
            while (true) {
                if (stopRequested && System.nanoTime() - stopNs > 3_000_000_000L) break
                if (!eosSent) {
                    val ii = ae.dequeueInputBuffer(5_000)
                    if (ii >= 0) {
                        val ib = ae.getInputBuffer(ii)!!
                        ib.clear()
                        val n = ar.read(ib, minOf(ib.capacity(), 4096), AudioRecord.READ_BLOCKING)
                        if (n < 0) throw IllegalStateException("microphone read error $n")
                        if (anchorNs == 0L) {
                            // first sample time on the monotonic clock, shared with the video frames
                            anchorNs = if (ar.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS)
                                ts.nanoTime - ts.framePosition * 1_000_000_000L / rate
                            else System.nanoTime() - maxOf(n, 0) / (2 * channels) * 1_000_000_000L / rate
                        }
                        if (n > 0) {
                            val sb = ib.duplicate().order(java.nio.ByteOrder.nativeOrder()).asShortBuffer()
                            var pk = 0
                            val count = n / 2
                            if (pcm.size < count) pcm = ShortArray(count)
                            sb.get(pcm, 0, count)
                            Speech.fromRecorder(pcm, count, channels) // untouched microphone sound, before Sound Studio
                            // Sound Studio: EQ, gain, gate, peak ceiling
                            if (channels == 1) dsp.process(SoundStudio.settings, pcm, count) else {
                                // each side keeps its own filter memory
                                val half = count / 2
                                if (left.size < half) { left = ShortArray(half); right = ShortArray(half) }
                                for (k in 0 until half) { left[k] = pcm[k * 2]; right[k] = pcm[k * 2 + 1] }
                                dsp.process(SoundStudio.settings, left, half)
                                dspRight.process(SoundStudio.settings, right, half)
                                for (k in 0 until half) { pcm[k * 2] = left[k]; pcm[k * 2 + 1] = right[k] }
                            }
                            sb.clear()
                            sb.put(pcm, 0, count)
                            for (k in 0 until count) { val a = abs(pcm[k].toInt()); if (a > pk) pk = a }
                            if (pk > peak.get()) peak.set(pk)
                            val ptsUs = (anchorNs + frames * 1_000_000_000L / rate) / 1000L
                            frames += n / (2 * channels)
                            val last = stopRequested
                            ae.queueInputBuffer(ii, 0, n, ptsUs, if (last) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                            if (last) eosSent = true
                        } else {
                            ae.queueInputBuffer(ii, 0, 0, 0, if (stopRequested) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                            if (stopRequested) eosSent = true
                        }
                    }
                }
                var o = ae.dequeueOutputBuffer(info, 0)
                while (o != MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        synchronized(lock) { aFormat = ae.outputFormat; startMuxerIfReady() }
                    } else if (o >= 0) {
                        val b = ae.getOutputBuffer(o)
                        if (b != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            b.position(info.offset); b.limit(info.offset + info.size)
                            writeAudio(b, info)
                        }
                        val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        ae.releaseOutputBuffer(o, false)
                        if (eos) { aDone = true; return }
                    }
                    o = ae.dequeueOutputBuffer(info, 0)
                }
            }
        } catch (e: Exception) {
            // The video must never be lost to a microphone problem: carry on without sound, whether or not the file has started.
            synchronized(lock) {
                audioFailed = true
                if (!muxStarted) startMuxerIfReady()
            }
            onAudioLost?.invoke("Microphone stopped (${e.message}): recording continues without sound")
        }
        aDone = true
    }
}
