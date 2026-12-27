package com.example.videocam

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.nio.ByteBuffer

/** 24 kHz mono IMA ADPCM (about 96 kbit/s). Each packet carries its own start state, so a dropped one is harmless. */
object Adpcm {
    private val steps = IntArray(89).also { var s = 7.0; for (i in it.indices) { it[i] = s.toInt(); s = s * 1.1 + 0.5 } }
    private val moves = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)
    private var pred = 0
    private var index = 0

    private fun step(code: Int) {
        val s = steps[index]
        var d = s shr 3
        if (code and 4 != 0) d += s
        if (code and 2 != 0) d += s shr 1
        if (code and 1 != 0) d += s shr 2
        pred = (if (code and 8 != 0) pred - d else pred + d).coerceIn(-32768, 32767)
        index = (index + moves[code and 7]).coerceIn(0, 88)
    }

    /** [pcm] is 48 kHz 16-bit little-endian; pairs of samples are averaged to 24 kHz. */
    @Synchronized
    fun encode(pcm: ByteArray, n: Int): ByteArray {
        fun at(i: Int) = ((pcm[i * 2].toInt() and 255) or (pcm[i * 2 + 1].toInt() shl 8)).toShort().toInt()
        val count = n / 4
        val out = ByteBuffer.allocate(3 + (count + 1) / 2).putShort(pred.toShort()).put(index.toByte()).array()
        for (i in 0 until count) {
            var diff = (at(i * 2) + at(i * 2 + 1)) / 2 - pred
            var code = 0
            if (diff < 0) { code = 8; diff = -diff }
            var s = steps[index]
            if (diff >= s) { code = code or 4; diff -= s }
            s = s shr 1
            if (diff >= s) { code = code or 2; diff -= s }
            if (diff >= s shr 1) code = code or 1
            step(code)
            val at = 3 + i / 2
            out[at] = (out[at].toInt() or (code shl (if (i % 2 == 0) 0 else 4))).toByte()
        }
        return out
    }

    @Synchronized
    fun decode(data: ByteArray): ShortArray {
        if (data.size < 4) return ShortArray(0)
        val b = ByteBuffer.wrap(data)
        pred = b.short.toInt()
        index = b.get().toInt().coerceIn(0, 88)
        return ShortArray((data.size - 3) * 2) { i -> step((data[3 + i / 2].toInt() shr (if (i % 2 == 0) 0 else 4)) and 15); pred.toShort() }
    }
}

/** Low-latency playback: if the speaker falls behind, sound is dropped instead of queued. */
class BtPlayer {
    @Volatile var muted = false
    private var track: AudioTrack? = null
    private var lastGaps = -1

    @Synchronized
    fun play(packet: ByteArray) {
        if (muted) return
        val t = track ?: AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(24_000).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(24_000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT), 12_000)) // 250 ms ceiling
            .build().also { track = it; it.play() }
        val pcm = Adpcm.decode(packet)
        val gaps = t.underrunCount
        if (gaps != lastGaps) { // ran dry: rebuild 80 ms of slack so Wi-Fi jitter doesn't chop the sound
            lastGaps = gaps
            t.write(ShortArray(1920), 0, 1920, AudioTrack.WRITE_NON_BLOCKING)
        }
        t.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
    }

    @Synchronized
    fun release() {
        runCatching { track?.release() }
        track = null
        lastGaps = -1
    }
}
