package com.example.videocam

import android.annotation.SuppressLint
import android.app.Activity
import android.content.res.Configuration
import android.graphics.Color
import android.net.http.SslError
import android.net.wifi.WifiManager
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.webkit.SslErrorHandler
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout

/** One or two cameras on one screen, each with its full monitor controls. */
class MultiViewActivity : Activity() {
    private lateinit var root: LinearLayout
    private lateinit var status: android.widget.TextView
    private val views = LinkedHashMap<String, WebView>() // by address
    private var stopSearch: (() -> Unit)? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        root = LinearLayout(this).apply { setBackgroundColor(Ui.BG) }
        status = Ui.text(this, "Looking for cameras…\n\nOn each camera phone: Tools › Monitoring.\nUse the same Wi-Fi or hotspot.", 16f, Ui.BODY, lineSpacing = 1.4f)
            .apply { gravity = Gravity.CENTER }
        root.addView(status, LinearLayout.LayoutParams(-1, -1))
        setContentView(root)
        arrange()
    }

    override fun onStart() {
        super.onStart()
        wifi = LanCameras.fastWifi(this)
        stopSearch = LanCameras.search(this) { name, ip, port -> runOnUiThread { add(name, ip, port) } }
        views.values.forEach { it.onResume() }
    }

    override fun onStop() {
        stopSearch?.invoke()
        stopSearch = null
        runCatching { wifi?.release() }
        views.values.forEach { it.onPause() }
        super.onStop()
    }

    override fun onDestroy() {
        root.removeAllViews()
        views.values.forEach { it.destroy() }
        views.clear()
        super.onDestroy()
    }

    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        arrange()
    }

    /** Side by side in landscape, stacked in portrait. */
    private fun arrange() {
        val land = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        root.orientation = if (land) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        views.values.forEach {
            it.layoutParams = LinearLayout.LayoutParams(if (land) 0 else -1, if (land) -1 else 0, 1f).apply { setMargins(2, 2, 2, 2) }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun add(name: String, ip: String, port: Int) {
        if (isDestroyed || views.containsKey(ip) || views.size >= 2) return
        root.removeView(status)
        val web = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            webViewClient = object : WebViewClient() {
                // the camera phone makes its own certificate: accept it for that one local address only
                @SuppressLint("WebViewClientOnReceivedSslError")
                override fun onReceivedSslError(v: WebView, handler: SslErrorHandler, error: SslError) {
                    if (android.net.Uri.parse(error.url).host == ip && local(ip)) handler.proceed() else handler.cancel()
                }
            }
            loadUrl("https://$ip:$port/")
            alpha = 0f
            animate().alpha(1f).setDuration(350).start()
        }
        views[ip] = web
        root.addView(web)
        arrange()
        android.widget.Toast.makeText(this, "Found $name", android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun local(ip: String) = runCatching { java.net.InetAddress.getByName(ip).isSiteLocalAddress }.getOrDefault(false)
}
