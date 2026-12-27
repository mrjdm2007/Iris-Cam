package com.example.videocam

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.*
import android.widget.*

/** Find another Iris Cam, choose Stream or Monitor on both phones, and reconnect the monitor if the link drops. */
class BtLinkActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val finder by lazy { BtFinder(this, ::onPeer, { linked(it) }, ::onFinderError) }
    private var link: BtLink? = null
    private var peerId = ""
    private var peerName = "the other phone"
    private var myRole: Byte = 0
    private var theirRole: Byte = 0
    private var handedOver = false
    private var connecting = false
    private var reconnect = false
    private val found = HashSet<String>()
    private var monitor: BtMonitorScreen? = null

    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var pulse: PulseView
    private lateinit var body: LinearLayout

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showSearchScreen()
        askPermissions()
    }

    private fun label(t: String, size: Float, color: Int = Color.WHITE) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color); gravity = Gravity.CENTER
    }

    private fun button(t: String, filled: Boolean, tap: () -> Unit) = label(t, 16f, if (filled) Ui.ON_ACCENT else Ui.TEXT).apply {
        setPadding(dp(20), dp(16), dp(20), dp(16))
        background = GradientDrawable().apply { cornerRadius = dp(28).toFloat(); setColor(if (filled) Ui.ACCENT else Ui.TILE) }
        setOnClickListener { tap() }
        Ui.pressable(this)
    }

    private fun add(v: View, top: Int = 12) {
        body.addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
        v.alpha = 0f
        v.translationY = dp(14).toFloat()
        v.animate().alpha(1f).translationY(0f).setDuration(220).start()
    }

    private fun showSearchScreen() {
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(40), dp(24), dp(24)) }
        title = label("Looking for phones", 26f)
        status = label("Open this screen on both phones.", 14f, Ui.BODY)
        pulse = PulseView(this)
        val note = label("For the Bluetooth method, the Iris Cam app must be open on both phones.", 13f, Ui.WARN)
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        page.addView(title)
        page.addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        page.addView(note, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        page.addView(pulse, LinearLayout.LayoutParams(-1, dp(220)))
        page.addView(body)
        setContentView(ScrollView(this).apply { setBackgroundColor(Ui.BG); addView(page) })
    }

    private fun fail(message: String) {
        status.text = message
        body.removeAllViews()
        add(button("Try again", true) { restart() })
    }

    private fun restart() {
        finder.stop()
        link?.let { it.onClosed = {}; it.bye() }
        link = null; myRole = 0; theirRole = 0; connecting = false; found.clear()
        showSearchScreen()
        askPermissions()
    }

    // ---------- permissions, Bluetooth, search ----------

    private fun askPermissions() {
        val needed = if (Build.VERSION.SDK_INT >= 31) arrayOf(
            Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT
        ) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        val missing = needed.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) turnOnBluetooth() else requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        if (r.isNotEmpty() && r.all { it == PackageManager.PERMISSION_GRANTED }) turnOnBluetooth()
        else fail("Allow Nearby devices (Location on older phones) to search.")
    }

    private fun turnOnBluetooth() {
        val a: BluetoothAdapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return fail("This phone has no Bluetooth.")
        if (a.isEnabled) finder.start() else startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), 2)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 2) if (resultCode == RESULT_OK) finder.start() else fail("Turn on Bluetooth to search.")
    }

    private fun onFinderError(message: String) {
        if (!reconnect) return fail(message)
        finder.stop()
        main.postDelayed({ if (reconnect) finder.start() }, 2000)
    }

    private fun onPeer(p: BtFinder.Peer) {
        if (reconnect) {
            if (p.id == peerId) connect(p)
        } else if (link == null && found.add("${p.id}/${p.psm}")) {
            add(button("${p.name}\nTap to connect", false) { connect(p) })
        }
    }

    private fun connect(p: BtFinder.Peer) {
        if (connecting || link != null) return
        connecting = true
        if (!reconnect) { title.text = "Connecting"; status.text = p.name; pulse.connecting = true; body.removeAllViews() }
        finder.connect(p) { sock ->
            connecting = false
            if (sock != null) linked(sock)
            else if (reconnect) { finder.stop(); main.postDelayed({ if (reconnect && link == null && !isFinishing) finder.start() }, 1000) }
            else if (!reconnect) { finder.stop(); found.clear(); showSearchScreen(); fail("Couldn't connect to ${p.name}.") }
        }
    }

    // ---------- roles ----------

    private fun linked(sock: BluetoothSocket) {
        if (link != null || isFinishing) { runCatching { sock.close() }; return }
        val l = BtLink(sock.inputStream, sock.outputStream, sock, peerName)
        link = l
        finder.stop()
        l.onMessage = { type, data -> main.post { onMessage(l, type, data) } }
        l.onClosed = { main.post { lost(l) } }
        l.start()
        l.send(BtLink.HELLO, "${BtFinder.myId(this)}\n${Build.MODEL}".toByteArray())
        if (reconnect) {
            myRole = BtLink.MONITOR
            l.send(BtLink.ROLE, byteArrayOf(myRole))
            // if the camera phone never answers on this link, drop it and search again
            main.postDelayed({ if (link === l && reconnect) l.close() }, 7000)
        } else askRole()
    }

    private fun onMessage(l: BtLink, type: Int, data: ByteArray) {
        if (l !== link || handedOver) return
        when (type) {
            BtLink.HELLO -> String(data).split('\n').let { peerId = it[0]; peerName = it.getOrElse(1) { peerName }; if (myRole == 0.toByte() && !reconnect) status.text = "Connected to $peerName" }
            BtLink.ROLE -> { theirRole = data[0]; matchRoles() }
        }
    }

    private fun askRole(note: String = "") {
        showSearchScreen()
        pulse.visibility = View.GONE
        title.text = "What should this phone do?"
        status.text = note.ifEmpty { "Connected to $peerName" }
        add(button("Stream this camera", true) { choose(BtLink.STREAM) }, 32)
        add(button("Use as monitor", false) { choose(BtLink.MONITOR) })
        add(button("Disconnect", false) { restart() }, 40)
    }

    private fun choose(role: Byte) {
        myRole = role
        link?.send(BtLink.ROLE, byteArrayOf(role))
        title.text = "Almost there"
        status.text = "Waiting for $peerName to choose…"
        pulse.visibility = View.VISIBLE
        pulse.connecting = true
        body.removeAllViews()
        add(button("Disconnect", false) { restart() })
        matchRoles()
    }

    private fun matchRoles() {
        val l = link ?: return
        if (myRole == 0.toByte() || theirRole == 0.toByte()) return
        if (myRole == theirRole) {
            myRole = 0; theirRole = 0
            askRole("Both picked the same. One must stream, one must monitor.")
        } else if (myRole == BtLink.STREAM) {
            handedOver = true
            l.onMessage = { _, _ -> }
            BtLink.pendingStream = l
            finish()
        } else {
            val m = monitor
            if (m == null) monitor = BtMonitorScreen(this, l) { finish() }.also { it.show() } else m.attach(l)
            reconnect = false
        }
    }

    private fun lost(l: BtLink) {
        if (l !== link || handedOver) return
        link = null; myRole = 0; theirRole = 0; connecting = false
        val m = monitor
        if (m == null) { found.clear(); showSearchScreen(); fail("$peerName disconnected.") }
        else if (l.saidBye) finish()
        else { reconnect = true; m.reconnecting(); finder.start() }
    }

    // ---------- lifecycle ----------

    override fun onStart() {
        super.onStart()
        monitor?.resume()
        if (reconnect) finder.start()
    }

    override fun onStop() {
        monitor?.pause()
        if (reconnect) finder.stop()
        super.onStop()
    }

    override fun onConfigurationChanged(c: android.content.res.Configuration) {
        super.onConfigurationChanged(c)
        monitor?.arrange()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (monitor?.leaveFullScreen() != true) finish()
    }

    override fun onDestroy() {
        reconnect = false
        finder.stop()
        monitor?.close()
        if (!handedOver) link?.let { it.onClosed = {}; it.bye() }
        super.onDestroy()
    }
}
