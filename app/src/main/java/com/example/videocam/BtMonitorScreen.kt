package com.example.videocam

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.*
import android.widget.*
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer

/** Monitor phone: picture from Wi-Fi, focus / exposure / zoom / shutter over Bluetooth. */
class BtMonitorScreen(private val a: Activity, private var control: BtLink, private val onExit: () -> Unit) {
    private val accent = Ui.ACCENT
    private fun dp(v: Int) = (v * a.resources.displayMetrics.density).toInt()

    private val root = LinearLayout(a).apply { setBackgroundColor(Color.BLACK) }
    private val stage = FrameLayout(a)
    private val view = SurfaceView(a) // goes to the screen with less delay than a TextureView
    private val hevcDecoder = Codecs.hardwareHevc(false)
    @Volatile private var hevcFailed = false
    private val panel = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(18))
        background = GradientDrawable().apply { setColor(Ui.CARD); val r = dp(24).toFloat(); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) } }
    private val top = text("", 14f)
    private val note = text("Connecting video over Wi-Fi…", 14f).apply { gravity = Gravity.CENTER; setPadding(dp(24), 0, dp(24), 0) }
    private val value = text("", 22f)
    private val bar = SeekBar(a).apply {
        max = 1000
        progressTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
        thumbTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
    }
    private val tools = LinearLayout(a)
    private val shutter = View(a)

    private var tab = 0 // 0 focus, 1 exposure, 2 zoom
    private val tabs = ArrayList<TextView>()
    private var state = JSONObject()
    private var dragging = false
    private var sentAt = 0L

    @Volatile private var video: BtLink? = null
    @Volatile private var dialing = false
    @Volatile private var closed = false
    private var decoder: MediaCodec? = null
    private var surface: Surface? = null
    private val player = BtPlayer()
    private val spinner = PulseView(a).apply { connecting = true }
    private val exit = text("Disconnect", 14f)
    private val mute = text("Sound on", 14f)
    private val fullButton = text("Full screen", 14f)
    private val bottom = FrameLayout(a)
    private var full = false
    @Volatile private var waiting = true
    private val prefs = a.getSharedPreferences("bt_link", 0)
    private var res = prefs.getString("res", "720") ?: "720"
    private val resButton = text("", 14f)
    @Volatile private var active = true
    @Volatile private var seen = System.currentTimeMillis()
    private val wifiLock = if (Build.VERSION.SDK_INT >= 29)
        a.applicationContext.getSystemService(android.net.wifi.WifiManager::class.java).createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "iris:monitor") else null

    /** Asks for video until it arrives, and drops a link that has gone silent. */
    private val watch = object : Runnable {
        override fun run() {
            if (!active) return
            if (control.alive && System.currentTimeMillis() - seen > 5000) control.close()
            else if (waiting) control.send(BtLink.WANT_VIDEO, byteArrayOf(if (video?.alive == true) 0 else 1, if (hevcDecoder && !hevcFailed) 1 else 0))
            root.postDelayed(this, 1500)
        }
    }
    private var config: ByteArray? = null

    private fun text(t: String, size: Float) = TextView(a).apply { text = t; textSize = size; setTextColor(Color.WHITE) }

    private fun pill(t: String, tap: () -> Unit) = text(t, 14f).apply {
        gravity = Gravity.CENTER
        minHeight = dp(48)
        background = shape(Ui.TILE, 24)
        setOnClickListener { tap() }
        Ui.pressable(this)
    }

    private fun shape(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    private fun cmd(name: String, arg: String = "") = control.send(BtLink.CMD, "$name\n$arg".toByteArray())
    private fun row(v: View, weight: Float = 1f) = LinearLayout.LayoutParams(0, -2, weight).apply { setMargins(dp(3), 0, dp(3), 0) }.also { v.layoutParams = it }

    fun show() {
        stage.addView(view, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        stage.addView(spinner, FrameLayout.LayoutParams(dp(150), dp(150), Gravity.CENTER))
        stage.addView(note, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply { topMargin = dp(110) })
        view.setOnClickListener { if (!full) setFull(true) }
        stage.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob -> if (r - l != or - ol || b - t != ob - ot) stage.post { fit() } }
        note.setOnClickListener { requestVideo() }

        panel.addView(top)
        val tabRow = LinearLayout(a)
        listOf("Focus", "Exposure", "Zoom").forEachIndexed { i, n ->
            val p = pill(n) { tab = i; refresh() }
            tabs.add(p); row(p); tabRow.addView(p)
        }
        panel.addView(tabRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        value.gravity = Gravity.CENTER
        panel.addView(value, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        panel.addView(bar, LinearLayout.LayoutParams(-1, dp(48)))
        panel.addView(tools, LinearLayout.LayoutParams(-1, -2))

        shutter.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            it.animate().scaleX(0.85f).scaleY(0.85f).setDuration(70).withEndAction { it.animate().scaleX(1f).scaleY(1f).setDuration(120).start() }.start()
            cmd("rec")
        }
        for (t in listOf(exit, mute, fullButton)) t.setPadding(dp(8), dp(16), dp(8), dp(16))
        exit.setOnClickListener { onExit() }
        mute.setOnClickListener { player.muted = !player.muted; mute.text = if (player.muted) "Sound off" else "Sound on" }
        fullButton.setOnClickListener { setFull(true) }
        bottom.addView(exit, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL or Gravity.START))
        bottom.addView(mute, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL or Gravity.END))
        resButton.text = "Preview ${res}p"
        resButton.setPadding(dp(8), dp(16), dp(8), dp(16))
        resButton.setOnClickListener {
            res = if (res == "720") "1080" else "720"
            prefs.edit().putString("res", res).apply()
            resButton.text = "Preview ${res}p"
            cmd("monres", res)
        }
        val options = LinearLayout(a)
        options.addView(fullButton, LinearLayout.LayoutParams(0, -2, 1f))
        options.addView(resButton)
        panel.addView(options)
        panel.addView(bottom, LinearLayout.LayoutParams(-1, dp(76)))
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, user: Boolean) { if (user) send(false) }
            override fun onStartTrackingTouch(s: SeekBar) { dragging = true }
            override fun onStopTrackingTouch(s: SeekBar) { send(true); dragging = false }
        })
        view.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) { surface = h.surface; requestVideo() }
            override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {}
            override fun surfaceDestroyed(h: SurfaceHolder) { releaseDecoder(); surface = null }
        })
        a.window.attributes = a.window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
        arrange()
        a.setContentView(root)
        wifiLock?.acquire()
        attach(control)
        root.postDelayed(watch, 1500)
    }

    /** Uses [link] for controls and sound; called again after a reconnect. */
    fun attach(link: BtLink) {
        control = link
        seen = System.currentTimeMillis()
        link.onMessage = { type, data ->
            seen = System.currentTimeMillis()
            if (type == BtLink.STATE) a.runOnUiThread { state = JSONObject(String(data)); refresh() }
            if (type == BtLink.WIFI) connect(String(data))
            if (type == BtLink.AUDIO && active) player.play(data)
        }
        requestVideo()
    }

    fun reconnecting() {
        video?.onClosed = {}
        video?.close()
        video = null
        overlay("Reconnecting…", true)
    }

    fun pause() {
        active = false
        root.removeCallbacks(watch)
        control.send(BtLink.PAUSE)
    }

    fun resume() {
        if (active) return
        active = true
        seen = System.currentTimeMillis()
        requestVideo()
        root.post(watch)
    }

    private fun overlay(message: String?, busy: Boolean = false) {
        note.text = message ?: ""
        for (v in listOf(note, spinner)) {
            val show = message != null && (v === note || busy)
            v.animate().cancel()
            if (show) { v.visibility = View.VISIBLE; v.animate().alpha(1f).setDuration(150).start() }
            else v.animate().alpha(0f).setDuration(150).withEndAction { v.visibility = View.GONE }.start()
        }
    }

    private fun setFull(on: Boolean) {
        full = on
        @Suppress("DEPRECATION")
        a.window.decorView.systemUiVisibility = if (on) View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION else 0
        arrange()
        if (on) Toast.makeText(a, "Press back to leave full screen", Toast.LENGTH_SHORT).show()
    }

    fun leaveFullScreen(): Boolean {
        if (!full) return false
        setFull(false)
        return true
    }

    /** Portrait: picture on top. Landscape: controls on the right. Full screen: picture and shutter only. */
    fun arrange() {
        val land = a.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        for (v in listOf(stage, shutter)) (v.parent as? ViewGroup)?.removeView(v)
        (panel.parent as? ViewGroup)?.let { it.removeView(panel) }
        root.removeAllViews()
        root.orientation = if (land) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        root.addView(stage, if (land && !full) LinearLayout.LayoutParams(0, -1, 1f) else if (full) LinearLayout.LayoutParams(-1, -1) else LinearLayout.LayoutParams(-1, 0, 1f))
        if (full) {
            stage.addView(shutter, FrameLayout.LayoutParams(dp(76), dp(76), if (land) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                .apply { setMargins(dp(24), dp(24), dp(24), dp(32)) })
        } else {
            bottom.addView(shutter, FrameLayout.LayoutParams(dp(68), dp(68), Gravity.CENTER))
            val scroll = ScrollView(a).apply { addView(panel) }
            root.addView(scroll, if (land) LinearLayout.LayoutParams(dp(300), -1) else LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun range(): Pair<Double, Double> = when (tab) {
        0 -> 0.0 to 1.0
        1 -> state.optDouble("expMin", -2.0) to state.optDouble("expMax", 2.0)
        else -> state.optDouble("zoomMin", 1.0) to state.optDouble("zoomMax", 8.0)
    }

    private fun send(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - sentAt < 50) return
        sentAt = now
        val (lo, hi) = range()
        val v = lo + (hi - lo) * bar.progress / 1000.0
        cmd(listOf("focus", "exposure", "zoom")[tab], v.toString())
    }

    private var toolsKey = ""

    private var paused = ""

    private fun refresh() {
        val why = state.optString("paused")
        if (why != paused) {
            paused = why
            if (why.isNotEmpty()) { overlay("$why.\nThe picture returns when they do."); waiting = false }
            else requestVideo()
        }
        if (why.isNotEmpty()) return
        top.text = (if (state.optBoolean("rec")) "● ${state.optString("tc")}   " else "") +
            "ISO ${state.optInt("iso")}   1/${state.optInt("shutter")} s   ${state.optString("res")}   ${state.optInt("battery")}%"
        top.setTextColor(if (state.optBoolean("rec")) Color.rgb(255, 90, 90) else Ui.BODY)
        tabs.forEachIndexed { i, t -> t.background = shape(if (i == tab) accent else Ui.TILE, 24); t.setTextColor(if (i == tab) Ui.ON_ACCENT else Ui.TEXT) }
        value.text = when (tab) {
            0 -> if (state.optBoolean("manualFocus")) "Focus ${(state.optDouble("focus", 0.0) * 100).toInt()}%" else "Autofocus"
            1 -> state.optString("expText")
            else -> "%.1f×".format(state.optDouble("zoom", 1.0))
        }
        val now = when (tab) { 0 -> state.optDouble("focus", 0.0); 1 -> state.optDouble("expValue", 0.0); else -> state.optDouble("zoom", 1.0) }
        val (lo, hi) = range()
        if (!dragging && hi > lo) bar.progress = ((now - lo) / (hi - lo) * 1000).toInt()
        val photo = state.optString("mode") == "photo"
        shutter.background = shape(if (photo) Color.WHITE else Color.rgb(235, 60, 60), if (state.optBoolean("rec")) 12 else 34)
        val key = "$tab"
        if (key == toolsKey) return
        toolsKey = key
        tools.removeAllViews()
        val p = listOf("focus", "exp", "zoom")[tab]
        val buttons = arrayListOf(
            "Set A" to { cmd("${p}A") }, "Set B" to { cmd("${p}B") },
            "Pull A⇄B" to { cmd(listOf("focusRack", "expPull", "zoomPull")[tab]) }
        )
        if (tab == 0) buttons.add("AF" to { cmd("af") })
        if (tab == 1) buttons.add("Auto/Manual" to { cmd("manual") })
        for ((n, f) in buttons) { val b = pill(n) { f() }; row(b); tools.addView(b) }
    }

    // ---------- video ----------

    private fun requestVideo() {
        waiting = true
        overlay("Connecting video…", true)
        cmd("monres", res)
        control.send(BtLink.WANT_VIDEO, byteArrayOf(if (video?.alive == true) 0 else 1))
    }

    private fun failed() = a.runOnUiThread {
        waiting = true
        overlay("No video yet. Put both phones on the same Wi-Fi, or use one phone's hotspot.", true)
    }

    /** "port token ip ip …" from the camera phone. */
    private fun connect(offer: String) {
        if (video?.alive == true || dialing || closed) return
        dialing = true
        val parts = offer.split(' ').filter { it.isNotEmpty() }
        Thread {
            for (ip in parts.drop(2)) {
                val s = Socket()
                try {
                    s.tcpNoDelay = true
                    s.connect(InetSocketAddress(ip, parts[0].toInt()), 3000)
                    s.getOutputStream().write(parts[1].toByteArray())
                } catch (_: Exception) {
                    runCatching { s.close() }
                    continue
                }
                val link = BtLink(s.getInputStream(), s.getOutputStream(), s, control.peer)
                link.onMessage = { type, data ->
                    if (type == BtLink.CONFIG) { config = data; waiting = false; openDecoder() } // on this thread, so the first key frame is not lost
                    if (type == BtLink.FRAME) { decode(data); link.send(BtLink.ACK) }
                }
                link.onClosed = { if (video === link) failed() }
                video = link
                link.start()
                if (closed) link.close()
                dialing = false
                return@Thread
            }
            dialing = false
            failed()
        }.start()
    }

    private fun fit() {
        val c = ByteBuffer.wrap(config ?: return)
        val w = c.getInt(0); val h = c.getInt(4); val deg = c.getInt(8)
        if (stage.width == 0) return
        val turned = deg % 180 != 0
        val s = minOf(stage.width.toFloat() / (if (turned) h else w), stage.height.toFloat() / (if (turned) w else h))
        view.layoutParams = FrameLayout.LayoutParams((w * s).toInt(), (h * s).toInt(), Gravity.CENTER)
    }

    @Synchronized
    private fun openDecoder() {
        val c = config ?: return
        val out = surface ?: return
        releaseDecoder()
        val b = ByteBuffer.wrap(c)
        val hevc = b.getInt(12) == 1
        val mime = if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val f = MediaFormat.createVideoFormat(mime, b.getInt(0), b.getInt(4))
        f.setInteger(MediaFormat.KEY_ROTATION, b.getInt(8)) // the decoder turns the picture itself
        f.setByteBuffer("csd-0", ByteBuffer.wrap(c, 16, c.size - 16).slice())
        f.setInteger(MediaFormat.KEY_PRIORITY, 0)
        if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        // chip makers' own low-delay switches; decoders ignore the ones they don't know
        f.setInteger("vdec-lowlatency", 1)
        f.setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
        f.setInteger(MediaFormat.KEY_OPERATING_RATE, 120)
        val d = runCatching {
            MediaCodec.createDecoderByType(mime).apply { configure(f, out, null, 0); start() }
        }.getOrNull() ?: run {
            if (hevc) { hevcFailed = true; waiting = true } // ask again, for H.264 this time
            return
        }
        decoder = d
        a.runOnUiThread { overlay(null); fit() }
        // show each picture the moment it is decoded
        Thread {
            val info = MediaCodec.BufferInfo()
            try {
                while (decoder === d) {
                    val o = d.dequeueOutputBuffer(info, 10_000)
                    if (o >= 0) d.releaseOutputBuffer(o, true)
                }
            } catch (_: IllegalStateException) {
            }
        }.start()
    }

    @Synchronized
    private fun decode(data: ByteArray) {
        val d = decoder ?: return
        try {
            val i = d.dequeueInputBuffer(50_000)
            if (i < 0) return
            d.getInputBuffer(i)!!.apply { clear(); put(data) }
            d.queueInputBuffer(i, 0, data.size, System.nanoTime() / 1000, 0)
        } catch (_: IllegalStateException) {
        }
    }

    @Synchronized
    private fun releaseDecoder() {
        val d = decoder ?: return
        decoder = null
        runCatching { d.stop() }
        runCatching { d.release() }
    }

    fun close() {
        closed = true
        active = false
        root.removeCallbacks(watch)
        player.release()
        if (wifiLock?.isHeld == true) wifiLock.release()
        video?.onClosed = {}
        video?.close()
        releaseDecoder()
    }
}
