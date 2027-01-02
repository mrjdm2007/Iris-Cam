package com.example.videocam

import android.app.Activity
import android.content.Context
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout

/** Searchable explanations for the controls exposed by Iris Cam. */
object SettingsGuide {
    internal data class Entry(val section: String, val title: String, val detail: String)

    internal val entries = listOf(
        Entry("Focus", "Face and eye autofocus", "Works while the focus slider sits between about 40% and 90%, and not under focus lock. It locks onto one face first, then narrows to the eye once the eye has been steady for a moment. With more than one face it stays on Face AF."),
        Entry("Focus", "Rack A/B", "Marks two positions (zoom, exposure or focus) and glides between them over the time you choose. The small dot beside ZOOM or EXPOSURE shows which slider the shared A/B controls currently belong to."),
        Entry("Focus", "Focus pull time", "How long an automatic focus pull takes to move from one point to the next. Longer is gentler and looks more cinematic."),
        Entry("Zoom", "Dolly zoom box", "TOOLS > Dolly zoom box adds a small A / B / run box to the video screen. Set zoom A and zoom B, then run the move. Focus stays on autofocus."),
        Entry("Buttons", "HDR button", "Photo mode. Tap switches HDR (2 or 3 frames, set in TOOLS > HDR frames, blended with Mertens fusion) on or off, long press opens the capture mode list. Looks, LUTs, portrait blur and the other photo effects are applied to the fused picture."),
        Entry("Buttons", "PREVIEW button", "Switches to a 1080p preview that shows what will be recorded or saved: the LUT / look, saturation and film grain, and with Portrait on the same person cut-out and background blur (video uses the recorder's own cut-out; photo uses the live cut-out of the preview). Turning it on restarts the camera once."),
        Entry("Buttons", "LUT button", "Tap switches the current look / LUT on or off. Long press: in video it turns the LUT preview on or off, in photo it opens the list of looks and LUTs."),
        Entry("Image", "Image format", "Phone JPEG is the camera's own picture. RAW saves sensor data to develop later. Native Ultra HDR keeps the camera's gain map. 3-frame HDR shoots three close exposures (-1, 0 and +1 EV), aligns them, removes moving objects and blends them with Mertens exposure fusion (a pyramid blend, so there are no halos or harsh patches). Looks, LUTs, portrait and the other photo effects are applied to the fused picture; without effects a matching Ultra HDR gain map is added for HDR screens."),
        Entry("Image", "Why Ultra HDR sometimes saves a normal JPEG", "Ultra HDR is saved untouched, so any look, contrast, RGB trim or portrait effect on that shot makes Iris Cam save a normal JPEG instead. Turn the effect off to keep the HDR file."),
        Entry("Image", "ZSL (zero shutter lag)", "Settings > ZSL. The camera keeps a rolling buffer of recent frames while the preview runs. With ZSL on, pressing the shutter picks a frame from that buffer instead of starting a new exposure, so the photo is taken at the moment you pressed and there is almost no delay. It also helps with moving subjects and handheld sharpness. It only applies to ordinary JPEG photos in automatic exposure with no flash and zoom near 1x, and only on cameras that support it. Manual exposure, flash, bracketed HDR, Night, Astro and RAW always use a normal capture. Turn it off if you want every photo exposed fresh at the shutter press, for example if a shot looks slightly different from the preview, or if the phone feels warm or slow with the buffer running."),
        Entry("Image", "Sensor output", "Saves the camera's picture without Iris Cam's look, contrast or RGB trim."),
        Entry("Image", "Night and Astro", "Both stack many frames to collect light. Night gathers about one second of light, Astro about five minutes. Keep the phone completely still."),
        Entry("Dynamic range", "Getting the most dynamic range", "Shooting flat or log only helps if the sensor actually captured the highlights and shadows. Things to combine with it: 1) Expose for the highlights. Use the histogram and false colour, and keep the bright end just short of the right edge; lift shadows later instead of letting highlights clip, which cannot be repaired. 2) Keep Highlight-weighted metering on so exposure comes down when highlights clip. 3) Use the lowest ISO the light allows. Base ISO has the best range; high ISO only lifts noise. Add light or a tripod rather than ISO. 4) Use Flat profile with contrast at 0% and Sensor output on, so no contrast, look or RGB trim eats range before you grade. 5) Lower the sharpening: Edge enhancement Off in video. 6) For photos use multi-frame HDR (2 or 3 frame fusion). These shoot several exposures and merge them, which beats any single frame. 7) Shoot RAW for photos: more bit depth and no baked-in tone curve. 8) Use Night mode in dim scenes: stacking frames cuts noise so shadows can be lifted cleanly. 9) Use Highlight roll-off (Tools) for a soft shoulder instead of hard clipping. 10) Keep the phone still and use a fixed exposure for video so the picture does not pump. 11) Grade with a good LUT afterwards: your shadows and highlights are still there to recover."),
        Entry("Looks", "LUT button", "Switches your chosen look on or off for photos and video. In video, press and hold it to show or hide the look on the preview only; the recording still follows your look setting."),
        Entry("Looks", "Look intensity", "Scales the colour of the look. For vintage film looks it also scales the grain, vignette, flicker, scratches and dust, so lowering it gives a calmer film effect, not only paler colour."),
        Entry("Looks", "Vintage film looks", "Four old-film styles: faded rose, teal cross-process, sea mist and lavender haze, each with real-looking grain. Selecting one switches video to 1080p (720p also works)."),
        Entry("Looks", "Film grain amount", "Shown when a vintage look is selected. 0% keeps the colours and removes the grain. Applies to preview, photos and video."),
        Entry("Looks", "Infrared looks", "Imitate infrared film: False Colour turns leaves pink and skies cyan; Black and White makes leaves glow and skies go dark. A colour effect on a normal picture, not a real infrared capture."),
        Entry("Looks", "RAW Monochrome", "Builds a black and white photo from the sensor's raw brightness data before colour processing, so tones are cleaner than turning a colour photo grey. Needs a lens that supports RAW."),
        Entry("Buttons", "Fast moving objects", "Photo mode. Tap turns it on or off, long press sets the look-back (0.1 to 0.6 s, one photo for every 0.1 s). The shutter is held at 1/250 s with ISO 400 or higher, and goes faster only when the scene is too bright."),
        Entry("Buttons", "Smart focus pull", "Settings > Focus. Choose faces, subject and landscape, or automatic, then the pull time, pull style and whether the first target is focused by itself."),
        Entry("Looks", "Highlight roll-off", "Tools. Softly compresses the brightest tones (above about 68% luma (56% with Filmic)) before the LUT, so bright skies, lights and skin do not clip hard. Soft knee is a gentle Reinhard-style shoulder; Filmic adds a stronger shoulder and a slight toe in the darkest shadows. Colours keep their hue. Works in preview, video and photos, with LUT looks and with any other look."),
        Entry("Looks", "Skin-tone protection", "Tools. Finds skin-coloured pixels (the skin line in YIQ colour space) and locks their hue angle back toward the original by 20, 30 or 40% after the LUT, while the LUT still sets their brightness and colour strength. In video with portrait blur on it only touches the subject, using the portrait mask. Needs a LUT look to be active."),
        Entry("Looks", "Purkinje shift", "Tools. Imitates how night vision loses red: only in the darkest tones (below 0.15 luma) red is pulled down 5 to 10%, blue and cyan are nudged up 3 to 6% and shadow colour is gently reduced. Brighter tones are untouched. Works in preview, video and photos."),
        Entry("Looks", "Import .cube LUT", "Adds any free 3D LUT to photos and video from the Looks panel."),
        Entry("Looks", "Subtle background desaturation", "With portrait blur on, tones the blurred background down slightly: Subtle is -15% colour and -0.4 EV, Medium -30% and -0.6 EV, Strong -45% and -0.8 EV, plus a touch less contrast and +0.015 lifted blacks. Blurred hair edges then melt into the background instead of showing a hard cut."),
        Entry("Looks", "Background colour shift and Bokeh enhancement", "Photo mode only. Background colour shift changes hue, saturation and warmth of the background without touching the subject. Bokeh enhancement adds soft glowing highlight discs to the blurred background of face photos."),
        Entry("Portrait", "Blur start and roll-in", "When you press Record the blur engine starts after 0.8 s, then the blur rolls in over about 2 s so it never pops. It switches off and frees memory after 2 s without a subject or at 0% blur."),
        Entry("Portrait", "Smart blur (video)", "Blur strength follows how far your subject is on the focus slider: none far away, up to 16% close up (11% on the selfie camera). Manual keeps one amount."),
        Entry("Portrait", "Portrait photo model", "Photo mode only. Basic is the ML Kit cut-out. MODNet (LiteRT, GPU) gives a softer, more accurate edge and needs no face. Video always uses Basic."),
        Entry("Utilities", "App UI", "Settings > App UI lists every button on the main screen with a tick box. Untick the ones you never use and they disappear from the camera screen; tick them again to bring them back."),
        Entry("Photo", "Eye radial blur", "Photo mode only (TOOLS). A subtle blur centred on your eye that grows gently towards the edges of the picture, with no cut-out look."),
        Entry("Photo", "Noise reduction", "Image > Noise reduction: Off, Standard or Heavy. It is the phone ISP's own noise reduction, applied to every photo and to each HDR frame before they are fused. The app adds no denoising of its own."),
        Entry("Portrait", "Edge refinement", "Above about 6% blur, the Basic portrait video uses a sharper cut-out and a hair-aware outline. It switches off below that to save battery."),
        Entry("Portrait", "Eye radial blur", "Tools, video only. A subtle zoom-style blur centred on the eye that fades in once eye autofocus has held the same person for 10 frames in a row. Only active with portrait blur, and it turns off if the phone gets warm."),
        Entry("Utilities", "Phone capabilities (Sensor Probe)", "Settings > Phone capabilities opens a full-screen page and closes the camera while you read it. It scans every camera the phone reports and shows, for each lens, the physical sensor size, megapixels, pixel pitch, aperture, focal length, ISO and shutter range, RAW support, hardware level, closest focus, stabilisation and the biggest video size. At the bottom, a short note per lens explains its weak spots, worked out from those numbers. Works in portrait and landscape; Close returns to the camera."),
        Entry("Utilities", "Performance", "Chooses how many CPU cores Iris Cam may use for its own processing (portrait cut-outs, HDR fusion, edge filters, mask smoothing). Fewer cores means a cooler phone and a smaller edge filter."),
        Entry("Utilities", "Match Cut Guide and Double exposure", "Match Cut Guide shows a picture of your choice faintly over the first 3 seconds of a recording so you can line up a match cut. Double exposure shows a ghost of your first photo over the live view to line up the second."),
        Entry("Utilities", "Anti-banding", "Reduces flicker from artificial lights. Pick 50 Hz or 60 Hz to match your mains frequency if Auto does not work."),
        Entry("Utilities", "Preview quality", "Video preview defaults to 540p and photo preview to 720p. Only what you see on screen changes; recordings and saved photos keep full quality."),
        Entry("Utilities", "Lighting conditions and Screen light", "Turn the phone screen into a light for dark scenes. Screen light is one steady colour. Lighting conditions moves and flickers like a storm, campfire, neon or window light. The wireless monitor page has the same lights."),
        Entry("Utilities", "Wireless monitoring", "Phone and laptop on the same Wi-Fi: open the address shown (your phone's Wi-Fi address with :8080) and enter the PIN. The address never changes, so you can save it."),
        Entry("Utilities", "Edit layout", "Lets you move and resize panels. Portrait and landscape positions are saved separately; Reset restores defaults.")
    )

    /** Opens the full-screen guide. */
    fun show(activity: Activity) {
        activity.startActivity(android.content.Intent(activity, SettingsGuideActivity::class.java))
    }
}

/** Full-screen, searchable settings guide in the Sensor Probe style. Tap a card to open or close its explanation. */
class SettingsGuideActivity : Activity() {
    private lateinit var frame: Ui.Frame
    private val open = HashSet<String>()
    private var query = ""

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        frame = Ui.screen(this, "Settings guide", "${SettingsGuide.entries.size} topics") { finish() }
        query = state?.getString("q") ?: ""
        state?.getStringArrayList("open")?.let { open.addAll(it) }
        render()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("q", query)
        out.putStringArrayList("open", ArrayList(open))
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // The search box needs the keyboard, so only re-hide the bars when it is not being typed into.
        if (hasFocus && currentFocus !is EditText) Ui.immersive(this, true)
    }

    private fun render() {
        val c: Context = this
        val content = frame.content
        content.removeAllViews()

        val search = EditText(c).apply {
            hint = "Search settings and features"
            setHintTextColor(Ui.MUTED)
            setTextColor(Ui.TEXT)
            textSize = 15f
            isSingleLine = true
            setText(query)
            setSelection(query.length)
            setPadding(Ui.dp(c, 16), Ui.dp(c, 12), Ui.dp(c, 16), Ui.dp(c, 12))
            background = Ui.rounded(c, Ui.CARD, 14f, Ui.STROKE)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, st: Int, n: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, n: Int) {
                    query = s?.toString() ?: ""
                    renderResults(content, this@apply)
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        content.addView(search, LinearLayout.LayoutParams(Ui.MATCH, Ui.WRAP).apply { bottomMargin = Ui.dp(c, 4) })
        renderResults(content, search)
    }

    /** Rebuilds only the result list, so the search box keeps focus while typing. */
    private fun renderResults(content: LinearLayout, search: View) {
        val c: Context = this
        while (content.childCount > 1) content.removeViewAt(1)
        val q = query.trim().lowercase()
        val matches = SettingsGuide.entries.filter {
            q.isEmpty() || it.title.lowercase().contains(q) || it.section.lowercase().contains(q) || it.detail.lowercase().contains(q)
        }
        if (matches.isEmpty()) {
            content.addView(Ui.text(c, "No matches. Try another setting name or a related word.", 14f, Ui.MUTED, lineSpacing = 1.3f)
                .apply { setPadding(Ui.dp(c, 4), Ui.dp(c, 24), Ui.dp(c, 4), 0) })
            return
        }
        val cols = Ui.columns(c)
        matches.groupBy { it.section }.forEach { (section, list) ->
            content.addView(Ui.sectionLabel(c, section))
            Ui.grid(c, content, list.map { card(it) }, cols, 10, equalHeight = false)
        }
    }

    private fun card(e: SettingsGuide.Entry): View {
        val c: Context = this
        val key = e.section + "/" + e.title
        val card = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(c, 16), Ui.dp(c, 14), Ui.dp(c, 16), Ui.dp(c, 14))
            background = Ui.surface(c, Ui.CARD, 16f, Ui.STROKE)
            isClickable = true
            isFocusable = true
        }
        val head = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(Ui.text(c, e.title, 15f, Ui.TEXT, bold = true, lineSpacing = 1.15f), LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        val chevron = Ui.text(c, if (key in open) "−" else "+", 18f, Ui.ACCENT, bold = true).apply { setPadding(Ui.dp(c, 12), 0, 0, 0) }
        head.addView(chevron)
        card.addView(head)
        val detail = Ui.text(c, e.detail, 13.5f, Ui.BODY, lineSpacing = 1.4f).apply {
            setPadding(0, Ui.dp(c, 10), 0, 0)
            visibility = if (key in open) View.VISIBLE else View.GONE
        }
        card.addView(detail)
        card.setOnClickListener {
            if (key in open) open.remove(key) else open.add(key)
            val on = key in open
            detail.visibility = if (on) View.VISIBLE else View.GONE
            chevron.text = if (on) "−" else "+"
        }
        return card
    }
}
