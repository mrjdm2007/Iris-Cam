package com.example.videocam

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlin.math.roundToInt

/**
 * Iris Cam design language, taken from the Sensor Probe page and shared by every screen:
 * deep violet-black surfaces, rounded cards on a 4/8/12/16 dp spacing scale, small spaced-out
 * section labels, one lilac accent. Spacing and sizes live here so screens never drift apart.
 */
object Ui {
    const val BG = 0xFF0F0D13.toInt()
    const val BAR = 0xFF15131A.toInt()
    const val CARD = 0xFF1C1A22.toInt()
    const val TILE = 0xFF26232C.toInt()
    const val STROKE = 0xFF2F2C36.toInt()
    const val ACCENT = 0xFFD0BCFF.toInt()
    const val ON_ACCENT = 0xFF381E72.toInt()
    const val TEXT = 0xFFE6E0E9.toInt()
    const val BODY = 0xFFCFC9D6.toInt()
    const val MUTED = 0xFF9A94A3.toInt()
    const val GOOD = 0xFF7BD88F.toInt()
    const val WARN = 0xFFF2B866.toInt()

    const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).roundToInt()

    fun rounded(c: Context, fill: Int, radiusDp: Float, stroke: Int? = null) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = radiusDp * c.resources.displayMetrics.density
        if (stroke != null) setStroke(dp(c, 1), stroke)
    }

    /** A rounded surface with a touch ripple. */
    fun surface(c: Context, fill: Int, radiusDp: Float, stroke: Int? = null) =
        RippleDrawable(ColorStateList.valueOf(0x33D0BCFF), rounded(c, fill, radiusDp, stroke), null)

    fun text(
        c: Context, t: String, sp: Float, color: Int,
        bold: Boolean = false, spacing: Float = 0f, lineSpacing: Float = 1f
    ) = TextView(c).apply {
        text = t
        textSize = sp
        setTextColor(color)
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        if (spacing != 0f) letterSpacing = spacing
        if (lineSpacing != 1f) setLineSpacing(0f, lineSpacing)
        includeFontPadding = false
    }

    fun sectionLabel(c: Context, t: String) =
        text(c, t.uppercase(), 11f, ACCENT, bold = true, spacing = 0.16f).apply {
            setPadding(dp(c, 4), dp(c, 20), dp(c, 4), dp(c, 10))
        }

    /** Number of card columns for the current window: 1 in portrait, 2 in landscape, 3 on very wide screens. */
    fun columns(c: Context): Int {
        val widthDp = c.resources.displayMetrics.widthPixels / c.resources.displayMetrics.density
        return when {
            widthDp >= 1000f -> 3
            widthDp >= 640f -> 2
            else -> 1
        }
    }

    /** Lays views out in rows of [cols] equal columns. [equalHeight] stretches each row's cards to the same height. */
    fun grid(c: Context, parent: LinearLayout, views: List<View>, cols: Int, gapDp: Int = 12, equalHeight: Boolean = true) {
        val gap = dp(c, gapDp)
        var i = 0
        while (i < views.size) {
            val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
            for (k in 0 until cols) {
                val v = views.getOrNull(i + k)
                val lp = LinearLayout.LayoutParams(0, if (equalHeight) MATCH else WRAP, 1f).apply {
                    if (k < cols - 1) rightMargin = gap
                }
                if (v != null) row.addView(v, lp) else row.addView(View(c), lp)
            }
            parent.addView(row, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = gap })
            i += cols
        }
    }

    // ---------- full-screen pages ----------

    class Frame(val root: FrameLayout, val subtitle: TextView, val content: LinearLayout, val scroll: ScrollView)

    /**
     * Standard full-screen page: top bar (title, subtitle, Close), a divider and a scrolling body,
     * kept clear of the notch and system bars in portrait and landscape.
     */
    fun screen(activity: Activity, title: String, subtitle: String, onClose: () -> Unit): Frame {
        val c: Context = activity
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        if (android.os.Build.VERSION.SDK_INT >= 28) activity.window.attributes = activity.window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        val root = FrameLayout(c).apply { setBackgroundColor(BG) }
        val column = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }

        val bar = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(c, 20), dp(c, 12), dp(c, 12), dp(c, 12))
            setBackgroundColor(BAR)
        }
        val titles = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(text(c, title.uppercase(), 17f, TEXT, bold = true, spacing = 0.12f))
        val sub = text(c, subtitle, 12f, MUTED).apply { setPadding(0, dp(c, 2), 0, 0) }
        titles.addView(sub)
        bar.addView(titles, LinearLayout.LayoutParams(0, WRAP, 1f))
        bar.addView(
            text(c, "Close", 14f, ON_ACCENT, bold = true).apply {
                gravity = Gravity.CENTER
                setPadding(dp(c, 20), dp(c, 10), dp(c, 20), dp(c, 10))
                background = rounded(c, ACCENT, 20f)
                isClickable = true
                setOnClickListener { onClose() }
            }
        )
        column.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP))
        column.addView(View(c).apply { setBackgroundColor(STROKE) }, LinearLayout.LayoutParams(MATCH, 1))

        val content = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(c, 16), dp(c, 16), dp(c, 16), dp(c, 32))
        }
        val scroll = ScrollView(c).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            isFillViewport = true
            addView(content, FrameLayout.LayoutParams(MATCH, WRAP))
        }
        column.addView(scroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        root.addView(column, FrameLayout.LayoutParams(MATCH, MATCH))

        @Suppress("DEPRECATION")
        root.setOnApplyWindowInsetsListener { v, insets ->
            v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            insets
        }
        activity.setContentView(root)
        root.requestApplyInsets()
        return Frame(root, sub, content, scroll)
    }

    /** Hides the system bars again whenever the page regains focus (call from onWindowFocusChanged). */
    fun immersive(activity: Activity, hasFocus: Boolean) {
        @Suppress("DEPRECATION")
        if (hasFocus) activity.window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }

    // ---------- press feedback ----------

    /**
     * Subtle press animation: the control sinks to 94% while a finger is on it and springs back with a tiny overshoot.
     * Uses a state-list animator, so it never touches the control's own click / long-press / drag handling.
     */
    fun pressFx(v: View, depth: Float = 0.94f) {
        fun anim(scale: Float, ms: Long, ip: android.view.animation.Interpolator) = android.animation.AnimatorSet().apply {
            playTogether(
                android.animation.ObjectAnimator.ofFloat(v, View.SCALE_X, scale),
                android.animation.ObjectAnimator.ofFloat(v, View.SCALE_Y, scale)
            )
            duration = ms
            interpolator = ip
        }
        val sla = android.animation.StateListAnimator()
        sla.addState(intArrayOf(android.R.attr.state_pressed), anim(depth, 90, android.view.animation.DecelerateInterpolator()))
        sla.addState(intArrayOf(), anim(1f, 170, android.view.animation.OvershootInterpolator(2.2f)))
        v.stateListAnimator = sla
    }

    /** Gives every tappable control under [root] the press animation (sliders, drag frames and scrollers are left alone). */
    fun applyPressFx(root: View) {
        if (root !is ViewGroup) return
        for (i in 0 until root.childCount) {
            val c = root.getChildAt(i)
            val skip = c is android.widget.SeekBar || c is ZoomSlider || c is VerticalSlider || c is DragFrame ||
                c is android.widget.HorizontalScrollView || c is android.widget.ScrollView || c is android.view.TextureView
            if (!skip && c.isClickable && c.stateListAnimator == null) pressFx(c)
            if (c is ViewGroup) applyPressFx(c)
        }
    }

    // ---------- dialogs ----------

    /** Panels and pages on screen now; anything opened on top of one gets a BACK button. */
    var openPanels = 0
        private set
    const val BACK_BLUE = 0xFF8AB4F8.toInt()

    /** Counts [dialog] as open until its window goes away. Call once, after show(). */
    fun track(dialog: android.app.Dialog) {
        openPanels++
        dialog.window?.decorView?.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                v.removeOnAttachStateChangeListener(this)
                openPanels = (openPanels - 1).coerceAtLeast(0)
            }
        })
    }

    /** Shrinks a control slightly while it is held, so a tap is felt at once. Clicks still work as before. */
    fun pressable(v: View) {
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> view.animate().scaleX(0.95f).scaleY(0.95f).setDuration(60).start()
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> view.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
            }
            false
        }
    }

    fun backButton(c: android.content.Context, dialog: android.app.Dialog): android.widget.TextView =
        text(c, "< BACK", 14f, BACK_BLUE, bold = true).apply {
            gravity = Gravity.END // bottom right, raised clear of the screen edge
            setPadding(dp(c, 24), dp(c, 14), dp(c, 24), dp(c, 36))
            isClickable = true
            isFocusable = true
            setOnClickListener { dialog.dismiss() }
        }

    /** Places a shown dialog as a side sheet (landscape) or bottom sheet (portrait); a tap outside closes it. */
    fun sheet(dialog: android.app.Dialog) {
        val w = dialog.window ?: return
        val c = dialog.context
        val m = c.resources.displayMetrics
        val landscape = m.widthPixels > m.heightPixels
        w.setBackgroundDrawable(rounded(c, BG, 24f, STROKE))
        // lift the Done buttons off the bottom edge; with BACK below them it already provides the space
        w.decorView.setPadding(0, 0, 0, if (openPanels > 0) 0 else dp(c, 32))
        w.setGravity(if (landscape) Gravity.END else Gravity.BOTTOM)
        w.setLayout(if (landscape) minOf(dp(c, 380), m.widthPixels / 2) else MATCH, if (landscape) MATCH else (m.heightPixels * 0.7f).toInt())
        w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        w.setDimAmount(0.35f)
        dialog.setCanceledOnTouchOutside(true)
        w.setWindowAnimations(if (landscape) R.style.SheetSide else R.style.SheetBottom)
        if (openPanels > 0) {
            // opened from a panel: put BACK below the dialog's own content
            val content = w.findViewById<android.view.ViewGroup>(android.R.id.content)
            val body = content?.getChildAt(0)
            if (content != null && body != null) {
                content.removeView(body)
                val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
                col.addView(body, LinearLayout.LayoutParams(MATCH, 0, 1f))
                col.addView(backButton(c, dialog), LinearLayout.LayoutParams(MATCH, WRAP))
                content.addView(col, android.view.ViewGroup.LayoutParams(MATCH, MATCH))
            }
        }
        track(dialog)
    }

    /** A pick-one list in the app's style: one rounded row per choice. Replaces the plain system list dialog. */
    fun listSheet(activity: Activity, title: String, labels: List<String>, onPick: (Int) -> Unit) {
        val c: Context = activity
        val col = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(c, 20), dp(c, 4), dp(c, 20), dp(c, 16))
        }
        var dlg: android.app.Dialog? = null
        val card = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; background = rounded(c, CARD, 18f); clipToOutline = true }
        labels.forEachIndexed { i, label ->
            val picked = label.startsWith("✓ ")
            if (i > 0) card.addView(View(c).apply { setBackgroundColor(STROKE) }, LinearLayout.LayoutParams(MATCH, 1).apply { leftMargin = dp(c, 16) })
            val row = LinearLayout(c).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(c, 50)
                setPadding(dp(c, 16), dp(c, 10), dp(c, 16), dp(c, 10))
                background = surface(c, 0, 0f)
                isClickable = true
                isFocusable = true
                setOnClickListener { dlg?.dismiss(); onPick(i) }
            }
            row.addView(text(c, label.removePrefix("✓ "), 15f, if (picked) ACCENT else TEXT, lineSpacing = 1.15f), LinearLayout.LayoutParams(0, WRAP, 1f))
            if (picked) row.addView(text(c, "✓", 16f, ACCENT, bold = true))
            card.addView(row)
        }
        col.addView(card)
        dlg = MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setView(ScrollView(c).apply { addView(col) })
            .show()
        sheet(dlg!!)
    }
}
