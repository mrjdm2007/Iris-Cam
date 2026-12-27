package com.example.videocam

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.graphics.*
import android.hardware.camera2.*
import android.media.*
import android.os.*
import android.provider.MediaStore
import android.view.*
import android.widget.*
import java.nio.ByteBuffer

/**
 * Live datamosh, the same method as supermosh.github.io's Live tab: the camera goes through a real H.264
 * encoder (one key frame, then only deltas) into a decoder, and the glitches act on the frames in between.
 * A recording stores those same frames, so the file moshes exactly like the screen.
 */
class DatamoshActivity : Activity() {
    @Volatile private var stretch = false
    @Volatile private var glide = false
    @Volatile private var broken = false
    @Volatile private var running = false
    private lateinit var out: TextureView
    private lateinit var live: TextureView
    private var camera: CameraDevice? = null
    private var encoder: MediaCodec? = null
    private var input: Surface? = null
    private var worker: Thread? = null
    private var rotation = 90
    private var front = false
    private var generation = 0 // ignores a camera that opens after it was already replaced
    @Volatile private var videoFormat: MediaFormat? = null
    @Volatile private var rec: Rec? = null

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val w = resources.displayMetrics.widthPixels
        out = TextureView(this)
        live = TextureView(this).apply { alpha = 0f }
        fun dp(v: Int) = Ui.dp(this, v)
        fun row() = LinearLayout(this)
        val effects = row()
        val actions = row().apply { setPadding(0, dp(8), 0, 0) }
        fun TextView.paint(fill: Int, color: Int) {
            background = Ui.surface(this@DatamoshActivity, fill, 18f, Ui.STROKE)
            setTextColor(color)
        }
        fun TextView.lit(on: Boolean) = paint(if (on) Ui.ACCENT else Ui.TILE, if (on) Ui.ON_ACCENT else Ui.TEXT)
        fun chip(into: LinearLayout, name: String, action: (TextView) -> Unit): TextView {
            val v = Ui.text(this, name, 13f, Ui.TEXT, bold = true)
            v.gravity = Gravity.CENTER
            v.maxLines = 1
            v.lit(false)
            v.setOnClickListener { action(v) }
            into.addView(v, LinearLayout.LayoutParams(0, dp(44), 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
            return v
        }
        chip(effects, "Stretch") { stretch = !stretch; it.lit(stretch) }
        chip(effects, "Glide") { glide = !glide; it.lit(glide) }
        chip(effects, "Break") { broken = !broken; it.lit(broken); live.alpha = if (broken) 0.5f else 0f }
        chip(effects, "Clean") { keyFrame() }
        chip(actions, "Selfie") { b ->
            if (rec != null) { toast("Stop recording first"); return@chip }
            front = !front
            b.text = if (front) "Main" else "Selfie"
            stopCamera()
            start()
        }
        chip(actions, "● Record") { b ->
            val r = rec
            if (r == null) {
                val format = videoFormat ?: return@chip
                rec = runCatching { Rec(format) }.onFailure { toast("Recording could not start") }.getOrNull()
                if (rec != null) { b.text = "■ Stop"; b.paint(Ui.REC, Ui.TEXT) }
            } else {
                rec = null; b.text = "● Record"; b.paint(Ui.TILE, Ui.TEXT)
                toast(if (r.stop()) "Saved to gallery" else "Nothing was saved")
            }
        }
        val header = row().apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(12), dp(8))
            addView(Ui.text(this@DatamoshActivity, "DATAMOSH · LIVE", 12f, Ui.ACCENT, bold = true, spacing = 0.16f),
                LinearLayout.LayoutParams(0, -2, 1f))
            addView(Ui.text(this@DatamoshActivity, "Done", 14f, Ui.ACCENT, bold = true).apply {
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setOnClickListener { finish() }
            })
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(10), dp(8), dp(22))
            background = Ui.rounded(this@DatamoshActivity, Ui.BAR, 20f)
            addView(effects); addView(actions)
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Ui.BG)
            val box = FrameLayout.LayoutParams(w, w * 16 / 9, Gravity.TOP).apply { topMargin = dp(52) }
            addView(out, box); addView(live, box)
            addView(header, FrameLayout.LayoutParams(-1, dp(52), Gravity.TOP))
            addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        })
    }

    override fun onResume() {
        super.onResume()
        val ready = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(t: SurfaceTexture, w: Int, h: Int) = start()
            override fun onSurfaceTextureSizeChanged(t: SurfaceTexture, w: Int, h: Int) {}
            override fun onSurfaceTextureDestroyed(t: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(t: SurfaceTexture) {}
        }
        out.surfaceTextureListener = ready
        live.surfaceTextureListener = ready
        start()
    }

    @SuppressLint("MissingPermission")
    private fun start() {
        if (running || !out.isAvailable || !live.isAvailable) return
        running = true
        try {
            val manager = getSystemService(CAMERA_SERVICE) as CameraManager
            val id = manager.cameraIdList.first {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    if (front) CameraMetadata.LENS_FACING_FRONT else CameraMetadata.LENS_FACING_BACK
            }
            rotation = manager.getCameraCharacteristics(id).get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val w = out.width.toFloat(); val h = out.height.toFloat()
            out.setTransform(Matrix().apply {
                postRotate(rotation.toFloat(), w / 2, h / 2)
                if (rotation % 180 != 0) postScale(w / h, h / w, w / 2, h / 2)
                if (front) postScale(-1f, 1f, w / 2, h / 2) // selfie view is a mirror; the saved video is not
            })
            val format = MediaFormat.createVideoFormat("video/avc", 1280, 720).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, 5_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, -1) // only the first frame and Clean
            }
            val enc = MediaCodec.createEncoderByType("video/avc")
            encoder = enc
            enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = enc.createInputSurface()
            input = surface
            enc.start()
            out.surfaceTexture!!.setDefaultBufferSize(1280, 720)
            live.surfaceTexture!!.setDefaultBufferSize(1280, 720)
            worker = Thread { mosh(enc) }.also { it.start() }
            val preview = Surface(live.surfaceTexture)
            val mine = ++generation
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                @Suppress("DEPRECATION")
                override fun onOpened(c: CameraDevice) {
                    if (!running || mine != generation) { c.close(); return }
                    camera = c
                    runCatching {
                        c.createCaptureSession(listOf(surface, preview), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                runCatching {
                                    val r = c.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                                    r.addTarget(surface); r.addTarget(preview)
                                    s.setRepeatingRequest(r.build(), null, null)
                                }
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) = toast("Camera could not start")
                        }, null)
                    }
                }
                override fun onDisconnected(c: CameraDevice) = c.close()
                override fun onError(c: CameraDevice, e: Int) { c.close(); toast("Camera error $e") }
            }, Handler(Looper.getMainLooper()))
        } catch (e: Exception) {
            toast("Datamosh is not available: ${e.message}")
            finish()
        }
    }

    /** Encoder output -> glitch -> decoder (and the recording). */
    private fun mosh(enc: MediaCodec) {
        var dec: MediaCodec? = null
        val info = MediaCodec.BufferInfo()
        val shown = MediaCodec.BufferInfo()
        var last: ByteArray? = null
        var pts = 0L
        fun show() {
            val d = dec ?: return
            while (true) {
                val o = d.dequeueOutputBuffer(shown, 0)
                if (o >= 0) d.releaseOutputBuffer(o, true)
                else if (o != MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) return
            }
        }
        fun decode(chunk: ByteArray) {
            val d = dec ?: return
            var i = -1
            var tries = 0
            while (i < 0 && running && tries++ < 20) { i = d.dequeueInputBuffer(5_000); show() }
            if (i < 0) return
            d.getInputBuffer(i)!!.apply { clear(); put(chunk) }
            pts += 33_333
            d.queueInputBuffer(i, 0, chunk.size, pts, 0)
            rec?.video(chunk)
            show()
        }
        try {
            while (running) {
                val i = enc.dequeueOutputBuffer(info, 10_000)
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    videoFormat = enc.outputFormat
                    dec = MediaCodec.createDecoderByType("video/avc").apply {
                        configure(enc.outputFormat, Surface(out.surfaceTexture), null, 0); start()
                    }
                } else if (i >= 0) {
                    val chunk = ByteArray(info.size)
                    enc.getOutputBuffer(i)!!.apply { position(info.offset); get(chunk) }
                    enc.releaseOutputBuffer(i, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 || broken) continue
                    val repeat = last
                    if (glide && repeat != null) decode(repeat)
                    else {
                        // a key frame is never repeated by Glide
                        last = if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) null else chunk
                        repeat(if (stretch) 4 else 1) { decode(chunk) }
                    }
                }
                show()
            }
        } catch (e: Exception) {
            if (running) toast("Datamosh stopped: ${e.message}")
        } finally {
            runCatching { dec?.stop() }; runCatching { dec?.release() }
        }
    }

    private fun keyFrame() {
        runCatching { encoder?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }

    private fun toast(m: String) = runOnUiThread { Toast.makeText(this, m, Toast.LENGTH_SHORT).show() }

    /** MP4 of the moshed frames plus the microphone. Both pause during Break. */
    @SuppressLint("MissingPermission")
    private inner class Rec(private val vf: MediaFormat) {
        private val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "MOSH_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
        })!!
        private val file = contentResolver.openFileDescriptor(uri, "rw")!!
        private val muxer = MediaMuxer(file.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        @Volatile private var on = true
        private var started = false
        private var videoTrack = -1
        private var audioTrack = -1
        private var keySeen = false
        private var lastVideo = -1L
        private var frames = 0
        private var time = 0L
        private var tick = System.nanoTime()
        private val sound = Thread { audio() }.also { it.start() }

        /** Microseconds of recording so far, not counting Break. */
        @Synchronized private fun now(): Long {
            val t = System.nanoTime()
            if (!broken) time += (t - tick) / 1000
            tick = t
            return time
        }

        @Synchronized fun video(chunk: ByteArray) {
            if (!on || !started) return
            // nal type 5 or 7 (after the start code) marks a key frame
            val key = chunk.size > 4 && (chunk[4].toInt() and 0x1f).let { it == 5 || it == 7 }
            if (!keySeen && !key) return
            keySeen = true
            lastVideo = maxOf(now(), lastVideo + 1000)
            write(videoTrack, ByteBuffer.wrap(chunk), MediaCodec.BufferInfo().apply {
                set(0, chunk.size, lastVideo, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
            })
            frames++
        }

        private fun write(track: Int, data: ByteBuffer, info: MediaCodec.BufferInfo) {
            runCatching { muxer.writeSampleData(track, data, info) }
        }

        private fun audio() {
            var mic: AudioRecord? = null
            var aac: MediaCodec? = null
            try {
                val size = maxOf(AudioRecord.getMinBufferSize(44100, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT), 4096)
                mic = AudioRecord(MediaRecorder.AudioSource.CAMCORDER, 44100, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size * 2)
                aac = MediaCodec.createEncoderByType("audio/mp4a-latm")
                aac.configure(MediaFormat.createAudioFormat("audio/mp4a-latm", 44100, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, size)
                }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                aac.start(); mic.startRecording()
                val pcm = ByteArray(2048)
                val info = MediaCodec.BufferInfo()
                var lastAudio = -1L
                while (on) {
                    val n = mic.read(pcm, 0, pcm.size)
                    if (n > 0 && !broken) {
                        val i = aac.dequeueInputBuffer(5_000)
                        if (i >= 0) {
                            aac.getInputBuffer(i)!!.apply { clear(); put(pcm, 0, n) }
                            aac.queueInputBuffer(i, 0, n, now(), 0)
                        }
                    }
                    var o = aac.dequeueOutputBuffer(info, 0)
                    while (o != MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) synchronized(this) {
                            videoTrack = muxer.addTrack(vf)
                            audioTrack = muxer.addTrack(aac.outputFormat)
                            muxer.setOrientationHint(rotation)
                            muxer.start(); started = true
                            time = 0; tick = System.nanoTime()
                            keyFrame()
                        } else if (o >= 0) {
                            synchronized(this) {
                                if (started && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 &&
                                    info.presentationTimeUs > lastAudio) {
                                    lastAudio = info.presentationTimeUs
                                    write(audioTrack, aac.getOutputBuffer(o)!!, info)
                                }
                            }
                            aac.releaseOutputBuffer(o, false)
                        }
                        o = aac.dequeueOutputBuffer(info, 0)
                    }
                }
            } catch (e: Exception) {
                toast("Recording sound failed: ${e.message}")
            } finally {
                runCatching { mic?.release() }; runCatching { aac?.release() }
            }
        }

        fun stop(): Boolean {
            on = false
            runCatching { sound.join(1500) }
            val ok = synchronized(this) { started && frames > 0 && runCatching { muxer.stop() }.isSuccess }
            runCatching { muxer.release() }; runCatching { file.close() }
            if (!ok) runCatching { contentResolver.delete(uri, null, null) }
            return ok
        }
    }

    private fun stopCamera() {
        running = false
        generation++
        runCatching { camera?.close() }; camera = null
        runCatching { worker?.join(1000) }
        runCatching { encoder?.stop() }; runCatching { encoder?.release() }; encoder = null
        input?.release(); input = null
        videoFormat = null
    }

    override fun onPause() {
        rec?.stop(); rec = null
        stopCamera()
        super.onPause()
        finish()
    }
}
