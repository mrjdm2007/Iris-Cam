package com.example.videocam

import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.*
import android.widget.*
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.Socket

/** Monitor phone: picture from Wi-Fi, focus / exposure / zoom / shutter over Bluetooth. */
class BtMonitorScreen(private val a: Activity, private var control: BtLink, private val onExit: () -> Unit) {
    private val accent = Ui.ACCENT
    private fun dp(v: Int) = (v * a.resources.displayMetrics.density).toInt()

    private val root = LinearLayout(a).apply { setBackgroundColor(Color.BLACK) }
    private val stage = FrameLayout(a)
    private val hardware = H264View(a)
    private val scope = ScopeView(a)
    @Volatile private var delay = -1L
    private val analyse = object : Runnable {
        override fun run() {
            if (closed) return
            if (scope.mode != 0 && !waiting) runCatching {
                val jpeg = (view.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
                val small = if (jpeg != null) android.graphics.Bitmap.createScaledBitmap(jpeg, jpeg.width * 240 / maxOf(jpeg.width, jpeg.height), jpeg.height * 240 / maxOf(jpeg.width, jpeg.height), true)
                    else hardware.snapshot()
                if (small != null) scope.analyse(small)
            }
            video?.send(BtLink.PING, java.nio.ByteBuffer.allocate(8).putLong(android.os.SystemClock.elapsedRealtime()).array())
            root.postDelayed(this, 300)
        }
    }
    private val view = ImageView(a).apply { scaleType = ImageView.ScaleType.FIT_CENTER } // never stretches
    private val panel = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(14), dp(16), dp(18))
        background = GradientDrawable().apply { setColor(Ui.CARD); val r = dp(24).toFloat(); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) } }
    private val readouts = LinearLayout(a)
    private val isoText = text("ISO", 15f)
    private val shutterText = text("Shutter", 15f)
    private val resText = text("", 15f)
    private val note = text("Connecting video over Wi-Fi…", 14f).apply { gravity = Gravity.CENTER; setPadding(dp(24), 0, dp(24), 0) }
    private val value = text("", 22f)
    private val bar = SeekBar(a).apply {
        max = 1000
        splitTrack = false
    }
    private val tools = LinearLayout(a)
    private val smart = LinearLayout(a) // smart focus targets, on their own scrolling row
    private val smartScroll = android.widget.HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(smart) }
    private val shutter = View(a)

    private var tab = 0 // 0 focus, 1 exposure, 2 zoom
    private val tabs = ArrayList<TextView>()
    private var state = JSONObject()
    private var dragging = false
    private var sentAt = 0L

    @Volatile private var video: BtLink? = null
    @Volatile private var dialing = false
    @Volatile private var closed = false
    private val decode = java.util.concurrent.Executors.newSingleThreadExecutor() // keeps sound from waiting on pictures
    private val buffers = arrayOfNulls<android.graphics.Bitmap>(5) // reused, so memory churn can't cause stutter
    private var next = 0
    private val newest = java.util.concurrent.atomic.AtomicReference<ByteArray?>()
    private val player = BtPlayer()
    private val spinner = PulseView(a).apply { connecting = true }
    private val exit = text("Disconnect", 14f)
    private val mute = text("", 22f).apply { text = Ui.iconText(a, R.drawable.ic_ui_volume_on, sizeDp = 24, colour = Color.WHITE); contentDescription = "Sound on" }
    private val fullButton = text("", 24f).apply { text = Ui.iconText(a, R.drawable.ic_ui_fullscreen, sizeDp = 26, colour = Color.WHITE); contentDescription = "Full screen"; gravity = Gravity.CENTER }
    private val bottom = FrameLayout(a)
    private var full = false
    @Volatile private var waiting = true
    private val prefs = a.getSharedPreferences("bt_link", 0)
    private var res = prefs.getString("res", "720") ?: "1080"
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
            else if (control.alive) {
                control.send(BtLink.PING)
                val silent = System.currentTimeMillis() - pictureAt
                // a Wi-Fi link can die without an error, so replace one that stops delivering pictures
                if (paused.isEmpty() && video?.alive == true && silent > 5000) video?.close()
                else if (waiting && paused.isEmpty()) {
                    want()
                    if (lostAt != 0L && System.currentTimeMillis() - lostAt > 8000)
                        overlay("Still reconnecting…\nCheck that both phones are on the same Wi-Fi or hotspot.", true)
                }
            }
            root.postDelayed(this, 1500)
        }
    }
    @Volatile private var pictureAt = 0L
    private val fastWifi = LanCameras.fastWifi(a)
    private var lostAt = 0L

    /** Keeps the last picture on screen, dimmed, while the link comes back. */
    private fun dim() {
        if (lostAt == 0L) lostAt = System.currentTimeMillis()
        waiting = true
        view.animate().cancel()
        hardware.alpha = 0.35f
        view.animate().alpha(0.35f).setDuration(250).start()
        live.text = "○ RECONNECTING"
        live.setTextColor(Ui.WARN)
        overlay("Reconnecting…", true)
    }

    private val turned = Runnable {
        if (!closed) {
            view.animate().alpha(1f).setDuration(260).start()
            if (!waiting && paused.isEmpty()) overlay(null)
        }
    }
    private var frames = 0
    private var countedAt = 0L
    private var seenChat = 0L
    private var chatLines = listOf<ChatLog.Line>()
    private val chatSheet = ChatSheet(a, "Monitor") { cmd("chat", it) }
    private val grid = object : View(a) {
        private val line = android.graphics.Paint().apply { color = 0x66FFFFFF; strokeWidth = 2f }
        private val red = android.graphics.Paint().apply { color = 0xFFE53935.toInt(); strokeWidth = 14f; style = android.graphics.Paint.Style.STROKE }
        var lines = false
        var recording = false
        override fun onDraw(c: android.graphics.Canvas) {
            if (lines) for (i in 1..2) { c.drawLine(width * i / 3f, 0f, width * i / 3f, height.toFloat(), line); c.drawLine(0f, height * i / 3f, width.toFloat(), height * i / 3f, line) }
            if (recording) c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), red)
        }
    }
    private fun chipText() = text("", 12f).apply { setPadding(dp(14), dp(7), dp(14), dp(7)); minHeight = dp(48); gravity = Gravity.CENTER; background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0xAA000000.toInt()) } }
    private val live = chipText().apply { text = "● LIVE" }
    private val scopeButton = chipText().apply {
        text = "Tools"
        setOnClickListener { scope.mode = (scope.mode + 1) % 4; text = listOf("Tools", "Histogram", "Zebras", "Peaking")[scope.mode] }
    }
    private val info = chipText().apply { text = "Camera" }
    private val promptButton = chipText().apply { text = "Prompter"; setOnClickListener { Prompter.show(a) } }
    private val replay = ClipPlayer(a) { type, data -> video?.send(type, data) }
    private val replayButton = chipText().apply {
        text = "Playback"
        setOnClickListener {
            if (video?.alive != true) Toast.makeText(a, "Wait for the Wi-Fi picture first", Toast.LENGTH_SHORT).show()
            else { val wasMuted = player.muted; player.muted = true; replay.show { player.muted = wasMuted } }
        }
    }
    private val gridButton = chipText().apply { text = "Grid"; setOnClickListener { grid.lines = !grid.lines; grid.invalidate() } }
    private val chatButton = chipText().apply { text = chatLabel("Chat"); setOnClickListener { seenChat = chatLines.lastOrNull()?.id ?: seenChat; text = chatLabel("Chat"); chatSheet.show(chatLines) } }

    private var locked = false
    private val lockButton = chipText().apply { text = "Lock"; setOnClickListener { locked = !locked; text = if (locked) "Unlock" else "Lock" } }

    /** Camera status carries the recording flag and the crew messages. */
    private fun hud(o: JSONObject) {
        val rec = o.optBoolean("rec")
        if (rec != grid.recording) { grid.recording = rec; grid.invalidate() }
        val a = o.optJSONArray("chat") ?: return
        chatLines = ChatLog.parse(a)
        val last = chatLines.lastOrNull() ?: return
        if (chatSheet.isOpen) { chatSheet.update(chatLines); seenChat = last.id }
        else if (last.id > seenChat && last.from != "Monitor") {
            val n = chatLines.count { it.id > seenChat && it.from != "Monitor" }
            if (!chatButton.text.endsWith("Chat ($n)")) { chatButton.text = chatLabel("Chat ($n)"); chatButton.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); chatButton.scaleX = 1.3f; chatButton.scaleY = 1.3f; chatButton.animate().scaleX(1f).scaleY(1f).setDuration(300).start() }
        }
    }

    private fun countFrame() {
        frames++
        val now = System.currentTimeMillis()
        if (now - countedAt < 1000) return
        val fps = frames * 1000 / (now - countedAt).coerceAtLeast(1)
        live.text = (if (grid.recording) "● REC" else "● LIVE") + "  $fps fps" + (if (delay >= 0) "  $delay ms" else "") + (if (fps < 15) "  Weak link" else "")
        live.setTextColor(if (grid.recording) 0xFFFF6B60.toInt() else if (fps < 15) Ui.WARN else Ui.GOOD)
        frames = 0; countedAt = now
    }
    private var wide: Boolean? = null

    private fun turning(nowWide: Boolean) {
        val before = wide
        wide = nowWide
        if (before == null || before == nowWide) return
        view.animate().cancel()
        view.alpha = 0f
        overlay("Please wait…", true)
        root.removeCallbacks(turned) // quick back-and-forth turns restart the wait
        root.postDelayed(turned, 320)
    }

    private fun want() = control.send(BtLink.WANT_VIDEO, byteArrayOf(if (video?.alive == true) 0 else 1))

    private fun showPicture(data: ByteArray, link: BtLink) {
        if (closed) return
        link.send(BtLink.ACK) // acknowledged on arrival, so the next one travels while this one is decoded
        // only the newest picture is kept: if decoding falls behind, older ones are skipped instead of queueing
        if (newest.getAndSet(data) != null) return
        decode.execute {
            val data = newest.getAndSet(null) ?: return@execute
            val options = android.graphics.BitmapFactory.Options().apply { inMutable = true; inSampleSize = 1; inBitmap = buffers[next] }
            // a reused buffer of the wrong size throws, so fall back to a fresh one
            val bmp = runCatching { android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, options) }.getOrNull()
                ?: android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, android.graphics.BitmapFactory.Options().apply { inMutable = true })
            if (bmp != null) { buffers[next] = bmp; next = (next + 1) % buffers.size }
            a.runOnUiThread {
                if (bmp != null && !closed && paused.isEmpty()) {
                    turning(bmp.width > bmp.height)
                    view.setImageBitmap(bmp)
                    hardware.alpha = 0f
                    countFrame()
                    pictureAt = System.currentTimeMillis()
                    if (waiting) {
                        waiting = false
                        lostAt = 0L
                        overlay(null)
                        view.animate().alpha(1f).setDuration(300).start()
                    }
                }
            }
        }
    }

    private fun shownH264() {
        if (closed || paused.isNotEmpty()) return
        view.setImageDrawable(null)
        hardware.alpha = 1f
        countFrame()
        pictureAt = System.currentTimeMillis()
        if (waiting) {
            waiting = false
            lostAt = 0L
            overlay(null)
            view.animate().alpha(1f).setDuration(300).start()
        }
    }

    private fun chatLabel(t: String) = Ui.iconText(a, R.drawable.ic_ui_chat, t, 14, Color.WHITE)

    private fun text(t: String, size: Float) = TextView(a).apply { text = t; textSize = size; setTextColor(Color.WHITE) }

    private fun pill(t: String, tap: () -> Unit) = text(t, 14f).apply {
        gravity = Gravity.CENTER
        minHeight = dp(48)
        background = shape(Ui.TILE, 24)
        setOnClickListener { tap() }
        Ui.pressable(this)
    }

    private fun shape(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    private fun cmd(name: String, arg: String = "") {
        if (locked && name != "monres" && name != "chat") Toast.makeText(a, "Controls are locked", Toast.LENGTH_SHORT).show()
        else control.send(BtLink.CMD, "$name\n$arg".toByteArray())
    }
    private fun row(v: View, weight: Float = 1f) = LinearLayout.LayoutParams(0, -2, weight).apply { setMargins(dp(3), 0, dp(3), 0) }.also { v.layoutParams = it }

    fun show() {
        stage.addView(hardware, FrameLayout.LayoutParams(-1, -1))
        stage.addView(view, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        stage.addView(scope, FrameLayout.LayoutParams(-1, -1))
        stage.addView(scopeButton, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(12), dp(68), 0, 0) })
        stage.addView(promptButton, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(12), dp(124), 0, 0) })
        stage.addView(replayButton, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(12), dp(180), 0, 0) })
        stage.addView(grid, FrameLayout.LayoutParams(-1, -1))
        stage.addView(live, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(12), dp(12), 0, 0) })
        stage.addView(chatButton, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(12), dp(12), 0) })
        stage.addView(gridButton, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(68), dp(12), 0) })
        stage.addView(lockButton, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(124), dp(12), 0) })
        stage.addView(info, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(12), dp(12)) })
        stage.addView(spinner, FrameLayout.LayoutParams(dp(150), dp(150), Gravity.CENTER))
        stage.addView(note, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply { topMargin = dp(110) })
        view.setOnClickListener { if (!full) setFull(true) }
        note.setOnClickListener { requestVideo() }

        for (t in listOf(isoText, shutterText, resText)) {
            t.gravity = Gravity.CENTER
            t.minHeight = dp(48)
            t.background = shape(Ui.TILE, 12)
            row(t)
            readouts.addView(t)
        }
        for (t in listOf(isoText, shutterText)) { t.setOnClickListener { tab = 1; refresh() }; Ui.pressable(t) }
        panel.addView(readouts)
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
        (smartScroll.parent as? android.view.ViewGroup)?.removeView(smartScroll)
        panel.addView(smartScroll)

        shutter.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            it.animate().scaleX(0.85f).scaleY(0.85f).setDuration(70).withEndAction { it.animate().scaleX(1f).scaleY(1f).setDuration(120).start() }.start()
            cmd("rec")
        }
        for (t in listOf(exit, mute, fullButton)) t.setPadding(dp(8), dp(16), dp(8), dp(16))
        exit.setOnClickListener {
            com.google.android.material.dialog.MaterialAlertDialogBuilder(a).setTitle("Disconnect from the camera?")
                .setPositiveButton("Disconnect") { _, _ -> onExit() }.setNegativeButton("Stay", null).show().also { Ui.sheet(it) }
        }
        mute.setOnClickListener { player.muted = !player.muted; mute.text = Ui.iconText(a, if (player.muted) R.drawable.ic_ui_volume_off else R.drawable.ic_ui_volume_on, sizeDp = 24, colour = Color.WHITE); mute.contentDescription = if (player.muted) "Sound off" else "Sound on" }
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
        a.window.attributes = a.window.attributes.apply { layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES }
        arrange()
        a.setContentView(root)
        root.post { Ui.applyPressFx(root); Ui.enter(root) }
        a.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        wifiLock?.acquire()
        attach(control)
        root.postDelayed(watch, 1500)
        root.postDelayed(analyse, 300)
    }

    /** Uses [link] for controls and sound; called again after a reconnect. */
    fun attach(link: BtLink) {
        control = link
        seen = System.currentTimeMillis()
        link.onMessage = { type, data ->
            seen = System.currentTimeMillis()
            if (type == BtLink.STATE) a.runOnUiThread { runCatching { JSONObject(String(data)) }.onSuccess { state = it; hud(it); refresh() } }
            if (type == BtLink.WIFI) connect(String(data))
        }
        requestVideo()
    }

    fun reconnecting() {
        video?.onClosed = {}
        video?.close()
        video = null
        dim()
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
        if (chatSheet.isOpen) { chatSheet.dismiss(); root.post { if (!closed) chatSheet.show(chatLines) } }
        root.alpha = 0f
        root.animate().alpha(1f).setDuration(220).start()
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
        isoText.text = "ISO ${state.optInt("iso")}"
        shutterText.text = "1/${state.optInt("shutter")} s"
        resText.text = state.optString("res")
        val rec = state.optBoolean("rec")
        info.text = (if (rec) "● ${state.optString("tc")}   " else "") + "Camera ${state.optInt("battery")}%" + (if (state.optBoolean("silent")) "  ⚠ Mic silent" else "")
        info.setTextColor(if (rec) Color.rgb(255, 90, 90) else Color.WHITE)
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
        val targets = state.optJSONArray("targets")
        val key = "$tab ${state.optBoolean("smartOn")} $targets"
        if (key == toolsKey) return
        toolsKey = key
        tools.removeAllViews()
        val p = listOf("focus", "exp", "zoom")[tab]
        val buttons = arrayListOf(
            "Set A" to { cmd("${p}A") }, "Set B" to { cmd("${p}B") },
            "Pull A⇄B" to { cmd(listOf("focusRack", "expPull", "zoomPull")[tab]) }
        )
        if (tab == 0) {
            buttons.add("AF" to { cmd("af") })
        }
        if (tab == 1) buttons.add("Auto/Manual" to { cmd("manual") })
        smart.removeAllViews()
        if (tab == 0) {
            fun add(label: String, tap: () -> Unit) = smart.addView(pill(label, tap), LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(3), dp(6), dp(3), 0) })
            add(if (state.optBoolean("smartOn")) "Smart focus ✓" else "Smart focus") { cmd("smart") }
            if (targets != null) for (i in 0 until targets.length()) {
                val t = targets.getJSONObject(i)
                add((if (t.optBoolean("on")) "◉ " else "○ ") + t.getString("label")) { cmd("smartPick", t.getInt("id").toString()) }
            }
        }
        for ((n, f) in buttons) { val b = pill(n) { f() }; row(b); tools.addView(b) }
    }

    // ---------- video ----------

    private fun requestVideo() {
        waiting = true
        overlay("Connecting video…", true)
        pictureAt = System.currentTimeMillis()
        cmd("monres", res)
        want()
    }

    private fun failed() = a.runOnUiThread {
        if (closed || !active) return@runOnUiThread
        dim()
        if (control.alive) want() // ask for a new link straight away
    }

    /** "port token ip ip …" from the camera phone. */
    private fun connect(offer: String) {
        if (video?.alive == true || dialing || closed) return
        dialing = true
        val parts = offer.split(' ').filter { it.isNotEmpty() }
        val port = parts.firstOrNull()?.toIntOrNull()
        if (port == null || parts.size < 3) { dialing = false; failed(); return }
        Thread {
            for (ip in parts.drop(2)) {
                val s = Socket()
                try {
                    s.tcpNoDelay = true
                    runCatching { // a hotspot without internet isn't the default route: pin the socket to Wi-Fi
                        val cm = a.getSystemService(android.net.ConnectivityManager::class.java)
                        cm.allNetworks.firstOrNull { n ->
                            cm.getLinkProperties(n)?.routes?.any { r -> !r.isDefaultRoute && r.matches(java.net.InetAddress.getByName(ip)) } == true
                        }?.bindSocket(s)
                    }
                    s.connect(InetSocketAddress(ip, port), 3000)
                    s.getOutputStream().write(parts[1].toByteArray())
                } catch (_: Exception) {
                    runCatching { s.close() }
                    continue
                }
                val link = BtLink(s.getInputStream(), s.getOutputStream(), s, control.peer)
                link.onMessage = { type, data ->
                    if (type == BtLink.AUDIO && active) player.play(data)
                    if (type == BtLink.JPEG) showPicture(data, link)
                    if (type == BtLink.PING && data.size == 8) delay = android.os.SystemClock.elapsedRealtime() - java.nio.ByteBuffer.wrap(data).long
                    if (type == BtLink.CLIPS || type == BtLink.CLIP_DATA) replay.message(type, data)
                    if (type == BtLink.H264_CONFIG) hardware.configure(data)
                    if (type == BtLink.H264 && active && hardware.frame(data)) a.runOnUiThread { shownH264() }
                }
                link.onClosed = { if (video === link) failed() }
                pictureAt = System.currentTimeMillis()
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

    fun close() {
        closed = true
        active = false
        root.removeCallbacks(watch)
        root.removeCallbacks(turned)
        root.removeCallbacks(analyse)
        player.release()
        hardware.stop()
        if (wifiLock?.isHeld == true) wifiLock.release()
        video?.onClosed = {}
        video?.close()
        chatSheet.dismiss()
        runCatching { fastWifi?.release() }
        decode.shutdown()
    }
}
