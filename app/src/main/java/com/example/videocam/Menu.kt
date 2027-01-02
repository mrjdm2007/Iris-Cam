package com.example.videocam

import android.app.Activity
import android.app.Dialog
import android.graphics.drawable.ColorDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

/**
 * The Image, Tools and Settings menus: titled groups of plain rows, name on the left, current value or a
 * switch on the right. Rows come in as "Name: value" pairs with the action to run.
 */
object Menu {
    /** Told when a menu opens (with its title) and closes (null). */
    var onVisible: (String?) -> Unit = {}

    /** [prefixes] pick the rows of a group by how their label starts; anything left over goes under "More". */
    class Section(val title: String, val prefixes: List<String>)

    /** Icon by the start of a row's name; anything else gets the "tune" icon. */
    private val ICONS = listOf(
        Pair(listOf("JPEG", "Photo preview", "Ultra HDR", "Upscale", "HDR", "Colour enhance"), R.drawable.ic_ui_photo),
        Pair(listOf("Video preview", "Super steady", "Dolly", "Monitoring"), R.drawable.ic_ui_play),
        Pair(listOf("Autofocus", "Anti-flicker", "Highlight-weighted", "ZSL", "Gentle"), R.drawable.ic_ui_target),
        Pair(listOf("Lens", "2x", "1.4x", "Portrait"), R.drawable.ic_ui_frame),
        Pair(listOf("Flash", "Performance"), R.drawable.ic_ui_bolt),
        Pair(listOf("Screen Light", "Lighting"), R.drawable.ic_ui_bulb),
        Pair(listOf("Sound"), R.drawable.ic_ui_mic),
        Pair(listOf("Phone capabilities"), R.drawable.ic_ui_phone),
        Pair(listOf("Location"), R.drawable.ic_ui_pin),
        Pair(listOf("Settings guide", "Privacy", "Credits", "Check for"), R.drawable.ic_ui_info),
        Pair(listOf("Appearance", "App UI", "Edit layout", "Smart file"), R.drawable.ic_ui_edit),
        Pair(listOf("Grid", "Histogram", "Load"), R.drawable.ic_ui_grid),
        Pair(listOf("Reset"), R.drawable.ic_ui_repeat)
    )

    private fun iconTile(a: Activity, name: String): View {
        val match = ICONS.firstOrNull { e -> e.first.any { name.startsWith(it) } }
        return android.widget.ImageView(a).apply {
            setImageResource(match?.second ?: R.drawable.ic_ui_tune)
            imageTintList = android.content.res.ColorStateList.valueOf(Ui.ACCENT)
            background = Ui.rounded(a, Ui.TILE, 10f)
            val p = Ui.dp(a, 6)
            setPadding(p, p, p, p)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
    }

    fun show(
        a: Activity,
        title: String,
        sections: List<Section>,
        fullScreen: Boolean,
        searchable: Boolean,
        closesMenu: (String) -> Boolean,
        items: () -> List<Pair<String, () -> Unit>>
    ) {
        fun dp(v: Int) = Ui.dp(a, v)
        val dlg = Dialog(a, android.R.style.Theme_Material_NoActionBar)
        val landscape = a.resources.displayMetrics.widthPixels > a.resources.displayMetrics.heightPixels
        val list = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), dp(24)) }
        val scroll = ScrollView(a).apply { isVerticalScrollBarEnabled = false; addView(list) }
        var query = ""
        val iconed = title == "Settings" || title == "Tools"

        var pending: Runnable? = null
        fun row(label: String, action: () -> Unit, render: () -> Unit): View {
            val name = label.substringBefore(": ").removeSuffix("…")
            val value = if (label.contains(": ")) label.substringAfter(": ").removeSuffix("…") else ""
            val line = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(52)
                setPadding(dp(16), dp(8), dp(14), dp(8))
                background = Ui.surface(a, 0, 0f)
                isClickable = true
            }
            if (iconed) line.addView(iconTile(a, name), LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(14) })
            line.addView(Ui.text(a, name, 15f, Ui.TEXT, lineSpacing = 1.15f), LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
            var toggle: Switch? = null
            fun run() {
                toggle?.let { it.isChecked = !it.isChecked; Haptics.tick(line) }
                val apply = Runnable {
                    if (closesMenu(label)) dlg.dismiss()
                    action()
                    // one pending rebuild only, so quick taps never cut a sliding switch short
                    pending?.let { list.removeCallbacks(it) }
                    if (dlg.isShowing) Runnable { if (dlg.isShowing) render() }.also {
                        pending = it
                        list.postDelayed(it, if (toggle != null) 260L else 0L)
                    }
                }
                // the switch starts moving first; the setting's own work follows on the next frame
                if (toggle != null) line.postOnAnimation(apply) else apply.run()
            }
            // these open a list of choices, so "Off" is shown as a value rather than a switch
            val isList = listOf("Shutter angle", "Zebra", "Focus peaking", "Noise reduction", "Highlight roll-off", "Purkinje",
                "Skin-tone", "Super steady", "Shadow lift", "Smart focus", "Portrait photo mode", "Colours").any { name.startsWith(it) } &&
                !name.startsWith("Super steady direction")
            if (!isList && (value == "On" || value == "Off")) {
                toggle = Switch(a).apply {
                    isChecked = value == "On"
                    isClickable = false // the whole row is the switch
                }
                line.addView(toggle)
            } else {
                line.addView(Ui.text(a, if (value.isEmpty()) "›" else value, if (value.isEmpty()) 20f else 13f, if (value.isEmpty()) Ui.MUTED else Ui.ACCENT).apply {
                    gravity = Gravity.END
                    setPadding(dp(12), 0, dp(2), 0)
                    maxWidth = dp(170)
                })
            }
            line.setOnClickListener { run() }
            return line
        }

        fun render() {
            val y = scroll.scrollY
            list.removeAllViews()
            val left = items().filter { query.isBlank() || it.first.contains(query.trim(), ignoreCase = true) }.toMutableList()
            val groups = sections.map { s ->
                val mine = s.prefixes.mapNotNull { p -> left.firstOrNull { it.first.startsWith(p) }?.also { left.remove(it) } }
                s.title to mine
            } + ("More" to left)
            for ((heading, rows) in groups) {
                if (rows.isEmpty()) continue
                list.addView(Ui.text(a, heading, 13f, Ui.ACCENT, bold = true).apply { setPadding(dp(16), dp(22), 0, dp(8)) })
                val card = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; background = Ui.surface(a, Ui.CARD, 20f, Ui.STROKE); clipToOutline = true }
                rows.forEachIndexed { i, r ->
                    if (i > 0) card.addView(View(a).apply { setBackgroundColor(Ui.STROKE) },
                        LinearLayout.LayoutParams(Ui.MATCH, 1).apply { leftMargin = dp(if (iconed) 60 else 16) })
                    card.addView(row(r.first, r.second) { render() })
                }
                list.addView(card)
            }
            if (groups.all { it.second.isEmpty() }) list.addView(Ui.text(a, "Nothing matches “${query.trim()}”", 14f, Ui.MUTED).apply { setPadding(dp(16), dp(24), 0, 0) })
            scroll.post { scroll.scrollTo(0, y) }
        }

        val page = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            background = if (fullScreen) ColorDrawable(Ui.BG) else Ui.rounded(a, Ui.BG, 24f, Ui.STROKE)
            fitsSystemWindows = fullScreen
        }
        val nested = Ui.openPanels > 0 && !peek
        val peeking = peek
        val head = LinearLayout(a).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(24), dp(14), dp(12), dp(4)) }
        head.addView(Ui.text(a, title, 22f, Ui.TEXT, bold = true), LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        head.addView(Ui.text(a, "", 18f, Ui.MUTED).apply {
            text = Ui.iconText(a, R.drawable.ic_ui_close, sizeDp = 22, colour = Ui.MUTED)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            contentDescription = "Close"
            setOnClickListener { dlg.dismiss() }
        })
        page.addView(head)
        if (searchable) page.addView(EditText(a).apply {
            hint = "Search settings"
            textSize = 15f
            setTextColor(Ui.TEXT)
            setHintTextColor(Ui.MUTED)
            setSingleLine()
            imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            background = Ui.rounded(a, Ui.TILE, 24f)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) { query = s?.toString() ?: ""; render() }
            })
        }, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { setMargins(dp(16), dp(8), dp(16), 0) })
        page.addView(scroll, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))
        if (nested) page.addView(Ui.backButton(a, dlg), LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP))

        dlg.setContentView(page)
        dlg.window?.apply {
            setBackgroundDrawable(ColorDrawable(if (fullScreen) Ui.BG else 0))
            if (!fullScreen) {
                // a side sheet in landscape, a bottom sheet in portrait, so the picture stays visible
                val m = a.resources.displayMetrics
                if (landscape) { setLayout(minOf(dp(380), m.widthPixels / 2), ViewGroup.LayoutParams.MATCH_PARENT); setGravity(Gravity.END) }
                else { setLayout(ViewGroup.LayoutParams.MATCH_PARENT, (m.heightPixels * 0.7f).toInt()); setGravity(Gravity.BOTTOM) }
                setDimAmount(0.35f)
                addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            }
        }
        dlg.setCanceledOnTouchOutside(true)
        dlg.window?.setWindowAnimations(if (fullScreen) R.style.SheetPage else if (landscape) R.style.SheetSide else R.style.SheetBottom)
        dlg.setOnDismissListener { onVisible(null) }
        swipeable(dlg, title)
        dlg.show()
        onVisible(title)
        Ui.track(dlg)
        render()
        dlg.window?.decorView?.post { dlg.window?.decorView?.let { Ui.applyPressFx(it) }; if (!peeking) Ui.stagger(list) }
        // a choice list opened from a row changes a value: redraw when this menu is in front again
        dlg.window?.decorView?.viewTreeObserver?.addOnWindowFocusChangeListener(
            ViewTreeObserver.OnWindowFocusChangeListener { focused -> if (focused) render() })
    }

    /** Opens the neighbouring panel: (title, +1 next or -1 previous). Returns false if this panel has none. */
    var onSwipe: ((String, Int) -> (() -> Unit)?)? = null
    // side-by-side paging: the neighbouring panel is opened under the finger and both move together
    private var peek = false
    private var peekFrom = 0f
    private var newest: android.app.Dialog? = null

    private fun pageOf(d: android.app.Dialog?) = d?.findViewById<android.view.ViewGroup>(android.R.id.content)?.getChildAt(0)

    private fun swipeable(d: android.app.Dialog, title: String) {
        val w = d.window ?: return
        val page = pageOf(d) ?: return
        val res = d.context.resources
        val none = res.getIdentifier("NoAnim", "style", d.context.packageName)
        val density = res.displayMetrics.density
        newest = d
        if (peek) {
            w.setWindowAnimations(none)
            w.setDimAmount(0f)
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) // until it has arrived
            page.translationX = peekFrom
        }
        val old = w.callback
        var x = 0f
        var y = 0f
        var downAt = 0L
        var next: android.app.Dialog? = null
        var dir = 0
        var settling = false
        fun drop() { next?.dismiss(); next = null; dir = 0 }
        w.callback = object : android.view.Window.Callback by old {
            override fun dispatchTouchEvent(e: android.view.MotionEvent): Boolean {
                if (settling) return true
                val dx = e.rawX - x
                val width = maxOf(1, page.width).toFloat()
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN -> { x = e.rawX; y = e.rawY; downAt = e.eventTime }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val started = next != null
                        if (started || (kotlin.math.abs(dx) > 14 * density && kotlin.math.abs(dx) > 1.5f * kotlin.math.abs(e.rawY - y))) {
                            val want = if (dx < 0) 1 else -1
                            if (want != dir) {
                                val open = onSwipe?.invoke(title, want)
                                if (open != null) {
                                    if (!started) {
                                        val cancel = android.view.MotionEvent.obtain(e).apply { action = android.view.MotionEvent.ACTION_CANCEL }
                                        old.dispatchTouchEvent(cancel)
                                        cancel.recycle()
                                    }
                                    drop()
                                    dir = want
                                    peek = true
                                    peekFrom = want * width
                                    open()
                                    peek = false
                                    next = newest
                                }
                            }
                            if (next != null) {
                                page.translationX = dx
                                pageOf(next)?.translationX = dx + dir * width
                                return true
                            }
                        }
                    }
                    android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                        val other = next
                        if (other != null) {
                            val flick = kotlin.math.abs(dx) > 40 * density && e.eventTime - downAt < 300
                            val go = e.actionMasked == android.view.MotionEvent.ACTION_UP && (flick || kotlin.math.abs(dx) > width * 0.3f)
                            val time = (320 * Themes.speed).toLong()
                            val ease = android.view.animation.DecelerateInterpolator(2.2f)
                            settling = true
                            pageOf(other)?.animate()?.translationX(if (go) 0f else dir * width)?.setDuration(time)?.setInterpolator(ease)?.withLayer()?.start()
                            page.animate().translationX(if (go) -dir * width else 0f).withLayer().setDuration(time).setInterpolator(ease).withEndAction {
                                if (go) {
                                    w.setWindowAnimations(none)
                                    other.window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
                                    other.window?.setDimAmount(0.35f)
                                    d.dismiss()
                                } else {
                                    drop()
                                    settling = false
                                }
                            }.start()
                            return true
                        }
                    }
                }
                return old.dispatchTouchEvent(e)
            }
        }
    }
}
