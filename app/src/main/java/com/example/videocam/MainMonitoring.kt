package com.example.videocam

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.content.ContentUris
import android.content.Context
import android.content.res.ColorStateList
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Size
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.Executors
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

// Wi-Fi, browser-link and nearby-phone monitoring for MainActivity.

// ---------- Wi-Fi monitor ----------

internal fun MainActivity.localIp(): String? = LanCameras.localAddresses().firstOrNull()

internal fun MainActivity.copyToClipboard(label: String, text: String) {
    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    toast("Copied $label")
}

internal fun MainActivity.addCopyRow(parent: LinearLayout, title: String, value: String) {
    val row = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8), dp(5), dp(4), dp(5))
    }
    row.background = Ui.rounded(this, Ui.CARD, 14f, Ui.STROKE)
    val label = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    label.addView(Ui.text(this, title, 11f, Ui.MUTED))
    label.addView(Ui.text(this, value, 13f, Ui.TEXT).apply { maxLines = 3; setPadding(0, dp(3), dp(8), 0) })
    row.addView(label, LinearLayout.LayoutParams(0, MainActivity.WRAP, 1f))
    val copy = monitorChip("Copy", false) { copyToClipboard(title, value) }
    row.addView(copy, LinearLayout.LayoutParams(MainActivity.WRAP, MainActivity.WRAP))
    parent.addView(row, LinearLayout.LayoutParams(MainActivity.MATCH, MainActivity.WRAP).apply { topMargin = dp(8) })
}

/** A pill button in the app's style: filled with the accent when [primary], a tile otherwise. */
internal fun MainActivity.monitorChip(label: String, primary: Boolean, onClick: () -> Unit): TextView =
    Ui.text(this, label, 13f, if (primary) Ui.ON_ACCENT else Ui.TEXT, bold = primary).apply {
        gravity = Gravity.CENTER
        minHeight = dp(44)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        background = Ui.surface(this@monitorChip, if (primary) Ui.ACCENT else Ui.TILE, 18f)
        isClickable = true
        setOnClickListener { onClick() }
        Ui.pressable(this)
    }

internal fun MainActivity.showMonitorInfo() {
    val m = monitor ?: return
    val ip = localIp()
    val content = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), dp(4))
    }
    fun gap(top: Int) = LinearLayout.LayoutParams(MainActivity.MATCH, MainActivity.WRAP).apply { topMargin = dp(top) }
    fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(16), dp(16), dp(16), dp(16))
        background = Ui.rounded(this@showMonitorInfo, Ui.CARD, 22f, Ui.STROKE)
    }

    // status: a breathing dot so it is clear the camera is being shared
    val status = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    val dot = View(this).apply { background = Ui.rounded(this@showMonitorInfo, 0xFF4CD964.toInt(), 5f) }
    status.addView(dot, LinearLayout.LayoutParams(dp(10), dp(10)).apply { rightMargin = dp(10) })
    status.addView(Ui.text(this, if (ip != null) "Live on this Wi-Fi" else "Waiting for Wi-Fi", 15f, Ui.TEXT, bold = true))
    if (Themes.speed != 0f) android.animation.ObjectAnimator.ofFloat(dot, View.ALPHA, 1f, 0.25f).apply {
        duration = 800L
        repeatCount = android.animation.ValueAnimator.INFINITE
        repeatMode = android.animation.ValueAnimator.REVERSE
        dot.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { start() }
            override fun onViewDetachedFromWindow(v: View) { cancel() }
        })
    }
    content.addView(status, gap(4))

    // the PIN, large: it is the thing typed on the other device
    val pin = card()
    pin.addView(Ui.text(this, "PIN", 11f, Ui.MUTED, bold = true, spacing = 0.2f))
    val digits = LinearLayout(this).apply { gravity = Gravity.CENTER }
    m.pin.toString().forEach { d ->
        digits.addView(Ui.text(this, d.toString(), 28f, Ui.ACCENT, bold = true).apply {
            gravity = Gravity.CENTER
            background = Ui.rounded(this@showMonitorInfo, Ui.TILE, 14f, Ui.STROKE)
        }, LinearLayout.LayoutParams(dp(48), dp(58)).apply { setMargins(dp(5), dp(10), dp(5), 0) })
    }
    pin.addView(digits)
    content.addView(pin, gap(12))

    if (ip != null) {
        val url = "https://$ip:${m.port}/"
        val scan = card()
        Qr.encode(url)?.let { code ->
            val size = 8
            val img = android.graphics.Bitmap.createBitmap((Qr.SIZE + 4) * size, (Qr.SIZE + 4) * size, android.graphics.Bitmap.Config.RGB_565)
            for (y in 0 until img.height) for (x in 0 until img.width) {
                val on = x >= 2 * size && y >= 2 * size && code.getOrNull(y / size - 2)?.getOrNull(x / size - 2) == true
                img.setPixel(x, y, if (on) Color.BLACK else Color.WHITE)
            }
            scan.addView(ImageView(this).apply {
                setImageBitmap(img)
                adjustViewBounds = true
                setPadding(dp(8), dp(8), dp(8), dp(8))
                background = Ui.rounded(this@showMonitorInfo, Color.WHITE, 18f)
                Fx.pop(this)
            }, LinearLayout.LayoutParams(dp(184), dp(184)))
        }
        scan.addView(Ui.text(this, "Scan with the other device's camera, then enter the PIN", 12f, Ui.MUTED).apply { gravity = Gravity.CENTER; setPadding(0, dp(10), 0, 0) })
        content.addView(scan, gap(10))

        val actions = LinearLayout(this)
        actions.addView(monitorChip("Copy link", false) {
            getSystemService(android.content.ClipboardManager::class.java)
                .setPrimaryClip(android.content.ClipData.newPlainText("Iris Cam monitor", url))
            toast("URL copied")
        }, LinearLayout.LayoutParams(0, MainActivity.WRAP, 1f).apply { rightMargin = dp(8) })
        actions.addView(monitorChip("Send to laptop", true) {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "$url#pin=${m.pin}")
            startActivity(Intent.createChooser(send, "Send to laptop"))
        }, LinearLayout.LayoutParams(0, MainActivity.WRAP, 1f))
        content.addView(actions, gap(10))

        content.addView(Ui.sectionLabel(this, "Other ways to connect"))
        addCopyRow(content, "Type this on a laptop", "$ip:${MonitorServer.SHORT_PORT}")
        addCopyRow(content, "Permanent link", "https://${MdnsName.HOST}:${m.port}/")
        addCopyRow(content, "Backup link (this network)", url)
        content.addView(Ui.text(this, "If the browser warns about the certificate, choose Advanced, then Proceed.", 12f, Ui.MUTED, lineSpacing = 1.15f), gap(12))
    } else {
        content.addView(Ui.text(this, "Wi-Fi address unavailable. Connect both devices to the same network.", 13f, Ui.BODY), gap(12))
    }
    MaterialAlertDialogBuilder(this)
        .setTitle("Laptop camera monitor")
        .setView(android.widget.ScrollView(this).apply { addView(content) })
        .setNegativeButton("Turn off") { _, _ -> stopMonitor() }
        .setNeutralButton("Change PIN") { _, _ -> askMonitorPin { stopMonitor(); localIp()?.let { startMonitorNow(it) } } }
        .setPositiveButton("Done", null)
        .show().also { Ui.sheet(it) }
}

internal fun MainActivity.buzz(view: View, ms: Long, amplitude: Int, fallback: Int) {
    if (!cfg.haptics) return
    val vib = getSystemService(android.os.Vibrator::class.java)
    if (android.os.Build.VERSION.SDK_INT >= 26 && vib != null && vib.hasVibrator())
        vib.vibrate(android.os.VibrationEffect.createOneShot(ms, if (vib.hasAmplitudeControl()) amplitude else android.os.VibrationEffect.DEFAULT_AMPLITUDE))
    else view.performHapticFeedback(fallback)
}

internal fun MainActivity.shutterHaptic(view: View) =
    buzz(view, 14L, 200, HapticFeedbackConstants.CONTEXT_CLICK)

/** One tick per [step] crossed; stronger on a major mark (lens stop, whole EV, end of the focus range). */
internal fun MainActivity.detentHaptic(view: View, step: Int, major: Boolean) {
    val previous = lastDetent.put(view, step)
    if (previous == null || previous == step) return
    val now = SystemClock.elapsedRealtime()
    if (!major && now - lastSliderHapticMs < 35L) return
    lastSliderHapticMs = now
    buzz(view, if (major) 8L else 4L, if (major) 160 else 70, HapticFeedbackConstants.CLOCK_TICK)
}

/** Everything to do with watching a camera from another device, in one place. */
internal fun MainActivity.showMonitoringMenu() {
    Menu.show(this, "Monitoring", listOf(
        Menu.Section("Share this camera", listOf("Nearby phone", "Browser link")),
        Menu.Section("Watch and talk", listOf("Watch cameras", "Chat")),
        Menu.Section("Setup", listOf("Devices", "Video"))
    ), fullScreen = false, searchable = false, closesMenu = { false }) { monitoringItems() }
}

internal fun MainActivity.monitoringItems(): List<Pair<String, () -> Unit>> = listOf(
    "Nearby phone: ${if (btStream != null) "Stop" else "Connect"}" to {
        if (btStream != null) { stopBtStream(true); btPrefs().edit().remove("until").apply() }
        else if (cam.recording) toast("Stop recording first, then connect the monitor")
        else startActivity(Intent(this, BtLinkActivity::class.java))
    },
    "Browser link: ${if (monitor == null) "Start" else "Show"}" to { toggleUrlMonitor() },
    "Watch cameras" to { if (idle()) startActivity(Intent(this, MultiViewActivity::class.java)) },
    "Chat" to { openChat() },
    "Video: ${if (useH264()) "H.264" else "JPEG"}" to {
        choose("Monitor video", listOf("H.264: smoother, uses less Wi-Fi", "JPEG: works everywhere")) { i ->
            getSharedPreferences("iris_ui", Context.MODE_PRIVATE).edit().putBoolean("h264", i == 0).apply()
            toast("Saved. Reload any open browser page")
        }
    },
    "Devices: ${getSharedPreferences("iris_ui", Context.MODE_PRIVATE).getInt("devices", 3)}" to {
        choose("Devices taking part", listOf("2: one camera, one monitor", "3: two monitors, or two cameras and one monitor")) { i ->
            getSharedPreferences("iris_ui", Context.MODE_PRIVATE).edit().putInt("devices", i + 2).apply()
            if (monitor != null) { stopMonitor(); localIp()?.let { startMonitorNow(it, quiet = true) } }
        }
    }
)

internal fun MainActivity.useH264() = getSharedPreferences("iris_ui", Context.MODE_PRIVATE).getBoolean("h264", true)

internal fun MainActivity.btPrefs() = getSharedPreferences("bt_link", Context.MODE_PRIVATE)

/** Picks up a link on which the user chose "Stream" on the Bluetooth screen. */
internal fun MainActivity.startBtStreamIfLinked() {
    val link = BtLink.pendingStream ?: return
    BtLink.pendingStream = null
    stopBtResume()
    if (link.alive) startBtStream(link)
}

internal fun MainActivity.startBtStream(link: BtLink) {
    val feed = PreviewJpeg(tv, ::previewShape)
    btStream = BtStreamer(link,
        snapshot = { hd, quality, done -> // never larger than the camera's preview, so no invented detail
            feed.capture(if (hd) 1920 else 1280, quality, done)
        },
        h264 = { useH264() },
        grade = { cam.grade },
        rotation = { when (tv.display?.rotation) { Surface.ROTATION_90 -> 270; Surface.ROTATION_270 -> 90; Surface.ROTATION_180 -> 180; else -> 0 } },
        clips = { monitorHost.clips() },
        clip = { monitorHost.clip(it) },
        state = { send -> ui.post { if (btStream != null) send(monitorHost.stateJson()) } },
        onCommand = { n, arg -> ui.post { if (n == "chat") ChatLog.add("Monitor", arg) else runRemote(n, arg) } },
        onClosed = {
            ui.post {
                if (btStream != null) {
                    stopBtStream()
                    if (link.saidBye) { btPrefs().edit().remove("until").apply(); toast("Monitor disconnected") }
                    else { toast("Monitor lost, reconnecting"); btPrefs().edit().putLong("until", System.currentTimeMillis() + 600_000).apply(); startBtResume() }
                }
            }
        }
    ).also { it.start() }
    btPrefs().edit().putLong("until", System.currentTimeMillis() + 600_000).apply()
    if (android.os.Build.VERSION.SDK_INT >= 29) btWifi = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
        .createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "iris:stream").also { it.acquire() }
    updateAudioTap()
    refreshUi()
    toast("Streaming to the monitor")
}

internal fun MainActivity.stopBtStream(sayBye: Boolean = false) {
    stopBtResume()
    btStream?.stop(sayBye)
    btStream = null
    if (btWifi?.isHeld == true) btWifi?.release()
    btWifi = null
    updateAudioTap()
    refreshUi()
}

/** Waits, without any screen, for the monitor to come back (for up to 10 minutes after the last session). */
internal fun MainActivity.startBtResume() {
    if (btStream != null || btFinder != null || System.currentTimeMillis() > btPrefs().getLong("until", 0)) return
    btFinder = BtFinder(this, {}, { sock ->
        val link = BtLink(sock.inputStream, sock.outputStream, sock, "monitor")
        link.onMessage = { type, data ->
            if (type == BtLink.ROLE && data[0] == BtLink.MONITOR) {
                link.onMessage = { _, _ -> }
                ui.post { stopBtResume(); if (btStream == null) startBtStream(link) else link.close() }
            }
        }
        link.start()
        link.send(BtLink.HELLO, "${BtFinder.myId(this)}\n${android.os.Build.MODEL}".toByteArray())
        link.send(BtLink.ROLE, byteArrayOf(BtLink.STREAM))
    }, {
        stopBtResume()
        ui.postDelayed({ if (inFront) startBtResume() }, 3000)
    }).also { if (!it.start()) btFinder = null }
}

internal fun MainActivity.resumeUrlMonitor() {
    val ip = urlWasOn ?: return
    urlWasOn = null
    // only on the same network as before: it has no PIN
    if (monitor == null && localIp() == ip) startMonitorNow(ip, quiet = true)
}

internal fun MainActivity.stopBtResume() {
    btFinder?.stop()
    btFinder = null
}

internal fun MainActivity.toggleUrlMonitor() {
    if (monitor != null) {
        showMonitorInfo()
        return
    }
    val wifiIp = localIp()
    if (wifiIp == null) {
        toast("Turn on your hotspot, or connect to Wi-Fi, then try again")
        return
    }
    MaterialAlertDialogBuilder(this)
        .setTitle("Start browser monitor")
        .setMessage("Devices on your hotspot or Wi-Fi can open the link and watch or control the camera after entering the PIN.")
        .setPositiveButton("Turn on") { _, _ -> startMonitorNow(wifiIp) }
        .setNegativeButton("Cancel", null)
        .show().also { Ui.sheet(it) }
}

internal fun MainActivity.startBle(m: MonitorServer) {
    if (android.os.Build.VERSION.SDK_INT >= 31) {
        val need = arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
            .filter { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) { requestPermissions(need.toTypedArray(), 3); return } // starts when the app resumes
    }
    ble?.stop()
    ble = BleRemote(this, m::admit) { n, a -> monitorHost.command(n, a) }.also { if (!it.start()) ble = null }
}
internal fun MainActivity.monitorPin() = getSharedPreferences("iris_ui", Context.MODE_PRIVATE).getString("monitor_pin", null)

internal fun MainActivity.askMonitorPin(then: () -> Unit) {
    val input = android.widget.EditText(this).apply {
        hint = "4 digits"
        setTextColor(Ui.TEXT)
        setHintTextColor(Ui.MUTED)
        background = Ui.rounded(this@askMonitorPin, Ui.TILE, 14f, Ui.STROKE)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
        filters = arrayOf(android.text.InputFilter.LengthFilter(4))
    }
    MaterialAlertDialogBuilder(this).setTitle("Set a monitor PIN")
        .setMessage("Browsers must enter this to watch or control the camera.")
        .setView(input)
        .setPositiveButton("Save") { _, _ ->
            val p = input.text.toString()
            if (p.length == 4 && p.all { it.isDigit() }) {
                getSharedPreferences("iris_ui", Context.MODE_PRIVATE).edit().putString("monitor_pin", p).apply()
                then()
            } else toast("The PIN must be 4 digits")
        }
        .setNegativeButton("Cancel", null).show().also { Ui.sheet(it) }
}

internal fun MainActivity.startMonitorNow(wifiIp: String, quiet: Boolean = false) {
    val pin = monitorPin()
    if (pin == null) { if (!quiet) askMonitorPin { startMonitorNow(wifiIp) }; return }
    val tls = runCatching { TlsKeys.context() }.getOrNull()
    if (tls == null) { toast("This phone couldn't create its https certificate"); return }
    val m = MonitorServer(monitorHost, pin, tls, getSharedPreferences("iris_ui", Context.MODE_PRIVATE).getInt("devices", 3) - 1)
    m.h264 = WebH264({ cam.grade }, {
        when (tv.display?.rotation) { Surface.ROTATION_90 -> 270; Surface.ROTATION_270 -> 90; Surface.ROTATION_180 -> 180; else -> 0 }
    }, { if (monitorHd) 1080 else 720 }, { btStream != null || !useH264() })
    if (!m.start(InetAddress.getByName(wifiIp))) {
        toast("Couldn't start the Wi-Fi monitor")
        return
    }
    monitor = m
    unannounce = LanCameras.announce(this, m.port)
    fastWifi = LanCameras.fastWifi(this)
    startBle(m)
    mdns = MdnsName(this, InetAddress.getByName(wifiIp)).also { it.start() }
    // The monitor shows the same picture as the phone preview (looks, tone and all), and the camera keeps
    // recording exactly as it would without the monitor: nothing is changed in the camera settings.
    ui.post(monitorTick)
    updateAudioTap()
    if (!quiet) showMonitorInfo()
    refreshUi()
}

internal fun MainActivity.stopMonitor() {
    ui.removeCallbacks(monitorTick)
    monitor?.stop()
    monitor = null
    mdns?.stop()
    mdns = null
    ble?.stop()
    ble = null
    unannounce?.invoke()
    unannounce = null
    runCatching { fastWifi?.release() }
    updateAudioTap()
    refreshUi()
}

internal fun MainActivity.previewShape(): Pair<Int, Int> =
    if (cam.grade.srcW > 0) cam.grade.srcW to cam.grade.srcH else prevW to prevH

/** A monitoring picture for the URL page: never stretched, turned to match how the phone is held. */
internal fun MainActivity.grabMonitorFrame(m: MonitorServer) {
    if (!monitorFrameBusy.compareAndSet(false, true)) return
    if (!monitorExec.isShutdown) monitorExec.execute {
        try {
            urlFeed.capture(if (monitorHd) 1920 else 1280, 80) { if (it != null) m.pushFrame(it) }
        } catch (_: Throwable) {
        } finally {
            monitorFrameBusy.set(false)
        }
    }
}

internal fun MainActivity.newMonitorHost(): MonitorServer.Host = object : MonitorServer.Host {
    override fun page(): ByteArray {
        var html = assets.open("monitor.html").use { String(it.readBytes(), Charsets.UTF_8) }
        // The page was drawn with the default dark palette: give it the colours of the theme chosen in the app.
        fun hex(c: Int) = "#%06X".format(c and 0xFFFFFF)
        val swaps = listOf(
            "#0B0B0C" to Ui.BG, "#111112" to Ui.BAR, "#161618" to Ui.CARD, "#222225" to Ui.TILE,
            "#2C2C2F" to Ui.STROKE, "#F2B445" to Ui.ACCENT, "#1B1300" to Ui.ON_ACCENT, "#929296" to Ui.MUTED
        )
        for ((from, to) in swaps) html = html.replace(Regex(Regex.escape(from), RegexOption.IGNORE_CASE), hex(to))
        return html.toByteArray(Charsets.UTF_8)
    }

    override fun asset(name: String): ByteArray? = try {
        if (name.startsWith("lighting/lt") && name.endsWith(".jpg") && !name.contains("..")) assets.open(name).use { it.readBytes() } else null
    } catch (_: Exception) {
        null
    }

    @Volatile private var lastState = "{}"

    override fun stateJson(): String {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return buildState()
        val task = java.util.concurrent.FutureTask { buildState() }
        ui.post(task)
        return runCatching { task.get(1, java.util.concurrent.TimeUnit.SECONDS).also { lastState = it } }.getOrDefault(lastState)
    }

    private fun buildState(): String {
        val manual = manualExposureActive()
        val o = JSONObject()
        o.put("rec", cam.recording)
        o.put("chat", ChatLog.json())
        val s = if (cam.recording) (SystemClock.elapsedRealtime() - recStart) / 1000 else 0L
        o.put("tc", "%02d:%02d:%02d".format(s / 3600, s % 3600 / 60, s % 60))
        o.put("mode", if (cfg.mode == 1) "photo" else "video")
        o.put("zoom", cam.zoom.toDouble())
        o.put("manual", manual)
        o.put("iso", if (manual) cfg.iso else cam.liveIso)
        o.put("shutter", if (manual) cfg.shownShutterDenom() else cam.liveShutterDenom)
        o.put("fps", cfg.fps)
        o.put("res", resLabel())
        o.put("manualFocus", cam.manualFocus)
        val ff = if (cam.manualFocus) cam.focusFraction
        else if (cam.minFocusDiopters > 0f && cam.liveFocus >= 0f) (cam.liveFocus / cam.focusRangeDiopters) else 0f
        o.put("focus", ff.coerceIn(0f, 1f).toDouble())
        o.put("focusSupported", cam.minFocusDiopters > 0f)
        o.put("smartOn", cfg.smartFocus != SmartFocus.OFF)
        o.put("targets", smartFocus.remote())
        o.put("zoomMin", cam.zoomRange.lower.toDouble())
        o.put("zoomMax", cam.zoomHi().toDouble())
        o.put("expManual", manual)
        o.put("expValue", expSlider.zoom.toDouble())
        o.put("expMin", if (manual) cam.isoRange.lower.toDouble() else -2.0)
        o.put("expMax", if (manual) cam.isoRange.upper.toDouble() else 2.0)
        o.put("expUnit", if (manual) "ISO" else "EV")
        o.put("expText", if (manual) "ISO ${cfg.iso}" else "EV ${"%+.1f".format(cfg.ev * cam.evStepEv)}")
        o.put("focusA", slider.markA?.toDouble() ?: JSONObject.NULL)
        o.put("focusB", slider.markB?.toDouble() ?: JSONObject.NULL)
        o.put("zoomA", zoomSlider.markA?.toDouble() ?: JSONObject.NULL)
        o.put("zoomB", zoomSlider.markB?.toDouble() ?: JSONObject.NULL)
        o.put("expA", expSlider.markA?.toDouble() ?: JSONObject.NULL)
        o.put("expB", expSlider.markB?.toDouble() ?: JSONObject.NULL)
        o.put("focusSeconds", rackSeconds)
        o.put("zoomSeconds", zoomSeconds)
        o.put("expSeconds", expSeconds)
        o.put("focusToB", rackToB)
        o.put("zoomToB", zoomToB)
        o.put("expToB", expToB)
        o.put("squeeze", 1.0)
        o.put("battery", batteryPct)
        o.put("silent", silentMic)
        return o.toString()
    }

    override fun clips(): ByteArray {
        val list = org.json.JSONArray()
        contentResolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, arrayOf("_id", "_display_name", "_size"),
            "relative_path = ?", arrayOf("DCIM/Iris Cam/"), "date_added DESC")?.use { c ->
            while (c.moveToNext() && list.length() < 50) list.put(JSONObject().put("id", c.getLong(0)).put("name", c.getString(1)).put("size", c.getLong(2)))
        }
        return list.toString().toByteArray()
    }

    override fun clip(id: Long): Pair<Long, java.io.InputStream>? = runCatching {
        val uri = android.content.ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
        val inApp = contentResolver.query(uri, arrayOf("relative_path"), null, null, null)?.use { it.moveToFirst() && it.getString(0) == "DCIM/Iris Cam/" } == true
        val f = if (inApp) contentResolver.openAssetFileDescriptor(uri, "r") else null
        f?.let { it.length to (it.createInputStream() as java.io.InputStream) }
    }.getOrNull()

    override fun command(name: String, arg: String): String {
        ui.post { if (name == "chat") ChatLog.add("Browser", arg) else runRemote(name, arg) }
        return "ok"
    }

    override fun clientsChanged(video: Int, audio: Int) {
        ui.post { updateAudioTap() }
    }
}

internal fun MainActivity.runRemote(name: String, arg: String) {
    when (name) {
        "monres" -> monitorHd = arg == "1080"
        "rec" -> if (cfg.mode == 0) {
            if (cam.recording) cam.stopRecording() else cam.startRecording()
        } else {
            fire()
        }
        "af" -> {
            cam.cancelRack()
            cam.setAutoFocus()
            refreshUi()
        }
        "smart" -> {
            cfg.smartFocus = if (cfg.smartFocus == SmartFocus.OFF) SmartFocus.AUTO else SmartFocus.OFF
            refreshUi()
        }
        "smartPick" -> arg.toIntOrNull()?.let { smartFocus.pick(it) }
        "focus" -> arg.toFloatOrNull()?.let {
            if (cam.minFocusDiopters > 0f) {
                cam.cancelRack()
                cam.setFocus(it.coerceIn(0f, 1f))
                slider.setFraction(it.coerceIn(0f, 1f))
                refreshUi()
            }
        }
        "focusA" -> if (cam.minFocusDiopters > 0f) { slider.markA = cam.focusFraction; slider.invalidate(); refreshUi() }
        "focusB" -> if (cam.minFocusDiopters > 0f) { slider.markB = cam.focusFraction; slider.invalidate(); refreshUi() }
        "focusRack" -> doRack()
        "focusTime" -> arg.toIntOrNull()?.let { rackSeconds = it.coerceIn(1, 12) }
        "zoomA" -> { zoomSlider.markA = cam.zoom; zoomSlider.invalidate(); refreshUi() }
        "zoomB" -> { zoomSlider.markB = cam.zoom; zoomSlider.invalidate(); refreshUi() }
        "zoomPull" -> doZoomPull()
        "zoomTime" -> arg.toIntOrNull()?.let { zoomSeconds = it.coerceIn(1, 12) }
        "exposure" -> arg.toFloatOrNull()?.let { applyExposureValue(it); expSlider.setZoomSilently(it) }
        "expA" -> { expSlider.markA = expSlider.zoom; expSlider.invalidate(); refreshUi() }
        "expB" -> { expSlider.markB = expSlider.zoom; expSlider.invalidate(); refreshUi() }
        "expPull" -> doExpPull()
        "expTime" -> arg.toIntOrNull()?.let { expSeconds = it.coerceIn(1, 12) }
        "zoom" -> arg.toFloatOrNull()?.let { cam.setZoom(it) }
        "manual" -> {
            cfg.manualExposure = !cfg.manualExposure
            cam.clearAeLock()
            applyLive()
        }
        "iso" -> if (cfg.manualExposure) arg.toIntOrNull()?.let {
            cfg.iso = it.coerceIn(cam.isoRange.lower, cam.isoRange.upper)
            cfgDirty = true
            cam.updateRepeating()
        }
        "shutter" -> if (cfg.manualExposure) arg.toIntOrNull()?.let {
            if (it > 0) {
                cfg.shutterDenom = it
                cfgDirty = true
                cam.updateRepeating()
            }
        }
    }
}

