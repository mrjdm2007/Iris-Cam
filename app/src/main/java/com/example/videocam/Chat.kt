package com.example.videocam

import android.app.Activity
import android.app.Dialog
import android.view.Gravity
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/** Crew messages. The camera phone holds the log; monitors receive it with the camera status. */
object ChatLog {
    class Line(val id: Long, val from: String, val text: String, val at: String)
    val lines = CopyOnWriteArrayList<Line>()
    var onNew: ((Line) -> Unit)? = null
    private var next = System.currentTimeMillis()

    fun add(from: String, text: String) {
        val t = text.trim().take(300)
        if (t.isEmpty()) return
        val line = Line(++next, from, t, SimpleDateFormat("HH:mm", Locale.US).format(Date()))
        lines.add(line)
        while (lines.size > 60) lines.removeAt(0)
        onNew?.invoke(line)
    }

    fun json() = JSONArray().also { a -> lines.takeLast(25).forEach { a.put(JSONObject().put("id", it.id).put("from", it.from).put("text", it.text).put("at", it.at)) } }
    fun parse(a: JSONArray) = (0 until a.length()).map { a.getJSONObject(it) }.map { Line(it.getLong("id"), it.getString("from"), it.getString("text"), it.getString("at")) }
}

/** The side screen for messages, used by the camera phone and the monitor phone. */
class ChatSheet(private val a: Activity, private val me: String, private val send: (String) -> Unit) {
    private val list = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
    private val scroll = ScrollView(a).apply { addView(list) }
    private var dialog: Dialog? = null
    private var shownLast = 0L
    private var empty: android.view.View? = null
    val isOpen get() = dialog?.isShowing == true

    private fun dp(v: Int) = Ui.dp(a, v)
    private fun pill(t: String, fill: Int, color: Int, tap: () -> Unit) = Ui.text(a, t, 14f, color, bold = true).apply {
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(11), dp(14), dp(11))
        background = Ui.surface(a, fill, 22f)
        setOnClickListener { tap() }
        Ui.pressFx(this)
    }

    fun show(lines: List<ChatLog.Line>) {
        if (isOpen || a.isFinishing) return
        (scroll.parent as? android.view.ViewGroup)?.removeView(scroll)
        val page = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(12)) }
        val head = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), dp(12), dp(8), dp(12)); background = Fx.gradient(a, (Ui.ACCENT and 0x55FFFFFF), Ui.TILE, 20f) }
        val titles = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(Ui.text(a, "Crew chat", 18f, Ui.TEXT, bold = true))
        titles.addView(Ui.text(a, "● You are $me", 12f, Ui.GOOD).apply { setPadding(0, dp(4), 0, 0) })
        head.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(pill("", 0x33000000, Ui.TEXT) { dialog?.dismiss() }.apply { text = Ui.iconText(a, R.drawable.ic_ui_close, colour = Ui.TEXT); contentDescription = "Close" })
        page.addView(head)
        empty = Ui.text(a, "No messages yet\nTap a quick reply to start", 14f, Ui.MUTED, lineSpacing = 1.4f).apply {
            gravity = Gravity.CENTER
            setCompoundDrawablesWithIntrinsicBounds(0, R.drawable.ic_ui_chat, 0, 0)
            compoundDrawableTintList = android.content.res.ColorStateList.valueOf(Ui.MUTED)
            compoundDrawablePadding = dp(10)
        }
        val middle = android.widget.FrameLayout(a)
        middle.addView(scroll, android.widget.FrameLayout.LayoutParams(-1, -1))
        middle.addView(empty, android.widget.FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        page.addView(middle, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })
        val quick = LinearLayout(a)
        listOf(Triple(R.drawable.ic_ui_pause, "Stand by", "Stand by"), Triple(R.drawable.ic_ui_clap, "Action", "Action"),
            Triple(R.drawable.ic_ui_cut, "Cut", "Cut"), Triple(R.drawable.ic_ui_repeat, "One more", "One more"),
            Triple(R.drawable.ic_ui_target, "Check focus", "Check focus"), Triple(R.drawable.ic_ui_frame, "Check frame", "Check frame"),
            Triple(R.drawable.ic_ui_check, "OK", "OK")).forEach { (icon, label, q) ->
            quick.addView(pill(label, Ui.TILE, Ui.ACCENT) { send(q) }.apply { text = Ui.iconText(a, icon, label, 16, Ui.ACCENT) },
                LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        }
        page.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(quick) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        val row = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL }
        val input = EditText(a).apply {
            hint = "Message the crew"; setTextColor(Ui.TEXT); setHintTextColor(Ui.MUTED); textSize = 15f
            maxLines = 3; imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = Ui.rounded(a, Ui.TILE, 24f)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val submit = { if (input.text.isNotBlank()) { send(input.text.toString().replace('\n', ' ')); input.setText("") } }
        input.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_SEND) { submit(); true } else false }
        row.addView(input, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(pill("", Ui.ACCENT, Ui.ON_ACCENT) { submit() }.apply { text = Ui.iconText(a, R.drawable.ic_ui_send, colour = Ui.ON_ACCENT); contentDescription = "Send" }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(8) })
        page.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        Fx.stagger(page, 45)

        val d = Dialog(a)
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        d.setContentView(page)
        d.window?.apply {
            setBackgroundDrawable(Ui.rounded(a, Ui.BG, 22f, Ui.STROKE))
            setGravity(Gravity.END)
            val m = a.resources.displayMetrics
            setLayout(minOf(dp(360), m.widthPixels * 85 / 100), -1)
            setDimAmount(0.25f)
            setWindowAnimations(R.style.SheetSide)
            @Suppress("DEPRECATION")
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        dialog = d
        list.removeAllViews()
        shownLast = 0
        d.show()
        update(lines)
    }

    /** Adds the messages not yet on screen, sliding each in. */
    fun update(lines: List<ChatLog.Line>) {
        if (!isOpen) return
        empty?.visibility = if (lines.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
        lines.filter { it.id > shownLast }.forEach { line ->
            shownLast = line.id
            val mine = line.from == me
            val tint = when (line.from) { "Camera" -> 0xFFFFB86B.toInt(); "Monitor" -> 0xFF7BD8C8.toInt(); else -> Ui.ACCENT }
            val bubble = LinearLayout(a).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(9), dp(14), dp(9))
                background = (if (mine) Fx.gradient(a, 0xFF6750A4.toInt(), (Ui.ACCENT and 0x55FFFFFF), 18f) else Ui.rounded(a, Ui.TILE, 18f)).apply {
                    val r = dp(18).toFloat()
                    val t = dp(4).toFloat() // the pointed corner shows who is speaking
                    cornerRadii = if (mine) floatArrayOf(r, r, r, r, t, t, r, r) else floatArrayOf(r, r, r, r, r, r, t, t)
                }
            }
            if (!mine) bubble.addView(Ui.text(a, line.from, 12f, tint, bold = true).apply { setPadding(0, 0, 0, dp(3)) }, LinearLayout.LayoutParams(-2, -2))
            bubble.addView(Ui.text(a, line.text, 15f, Ui.TEXT, lineSpacing = 1.15f).apply { maxWidth = dp(250) }, LinearLayout.LayoutParams(-2, -2))
            bubble.addView(Ui.text(a, line.at, 10f, if (mine) 0xFFD9CCF5.toInt() else Ui.MUTED).apply { setPadding(0, dp(3), 0, 0) }, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.END })
            list.addView(bubble, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8); gravity = if (mine) Gravity.END else Gravity.START })
            bubble.alpha = 0f
            bubble.translationX = dp(if (mine) 40 else -40).toFloat()
            bubble.animate().alpha(1f).translationX(0f).setDuration(280).setInterpolator(android.view.animation.DecelerateInterpolator(2f)).start()
        }
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    fun dismiss() { runCatching { dialog?.dismiss() } }
}
