package com.example.videocam

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.view.Gravity
import android.widget.*
import org.json.JSONArray
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

/** Monitor phone: copies a finished clip over Wi-Fi and plays it, while the camera carries on. */
class ClipPlayer(private val a: Activity, private val send: (Int, ByteArray) -> Unit) {
    private var dialog: Dialog? = null
    private val status = TextView(a)
    private val list = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
    private val video = VideoView(a)
    private val file = File(a.cacheDir, "replay.mp4")
    private var out: FileOutputStream? = null
    private var wanted = -1L
    private var size = 1L
    private var got = 0L

    fun show(onClose: () -> Unit) {
        val d = Dialog(a, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog = d
        for (v in listOf(status, list, video)) (v.parent as? android.view.ViewGroup)?.removeView(v)
        status.setTextColor(Color.WHITE); status.gravity = Gravity.CENTER
        status.text = "Loading clips…"
        video.setMediaController(MediaController(a).also { it.setAnchorView(video) })
        d.setContentView(LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(Button(a).apply { text = "Close"; setOnClickListener { d.dismiss() } })
            addView(video, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(status)
            addView(ScrollView(a).apply { addView(list) }, LinearLayout.LayoutParams(-1, 0, 1f))
        })
        d.setOnDismissListener {
            cancel()
            video.stopPlayback()
            file.delete()
            dialog = null
            onClose()
        }
        d.show()
        send(BtLink.CLIPS, ByteArray(0))
    }

    @Synchronized
    private fun cancel() {
        if (wanted >= 0) send(BtLink.CLIP_GET, ByteBuffer.allocate(8).putLong(-1).array())
        wanted = -1
        runCatching { out?.close() }
        out = null
    }

    private fun load(id: Long, bytes: Long) {
        cancel()
        video.stopPlayback()
        if (bytes > a.cacheDir.usableSpace - 200_000_000L) { status.text = "Not enough space on this phone for that clip"; return }
        synchronized(this) { wanted = id; size = maxOf(1L, bytes); got = 0; out = FileOutputStream(file) }
        status.text = "Copying 0%"
        send(BtLink.CLIP_GET, ByteBuffer.allocate(8).putLong(id).array())
    }

    /** Called on the link's thread. */
    fun message(type: Int, data: ByteArray) {
        if (type == BtLink.CLIPS) a.runOnUiThread {
            val clips = runCatching { JSONArray(String(data)) }.getOrNull() ?: return@runOnUiThread
            list.removeAllViews()
            status.text = if (clips.length() == 0) "No finished clips yet" else "Tap a clip"
            for (i in 0 until clips.length()) {
                val c = clips.getJSONObject(i)
                list.addView(Button(a).apply {
                    isAllCaps = false
                    text = "${c.getString("name")}  (${c.getLong("size") / 1_000_000} MB)"
                    setOnClickListener { load(c.getLong("id"), c.getLong("size")) }
                })
            }
        }
        if (type == BtLink.CLIP_DATA && data.size >= 8) synchronized(this) {
            if (ByteBuffer.wrap(data).long != wanted) return
            val o = out ?: return
            if (data.size > 8) {
                o.write(data, 8, data.size - 8)
                got += data.size - 8
                val pct = got * 100 / size
                a.runOnUiThread { status.text = "Copying $pct%" }
            } else {
                o.close(); out = null; wanted = -1
                val whole = got >= size
                a.runOnUiThread {
                    if (dialog == null) return@runOnUiThread
                    status.text = if (whole) "Playing" else "Copy was incomplete. Tap the clip again."
                    if (whole) { video.setVideoPath(file.path); video.start() }
                }
            }
        }
    }
}
