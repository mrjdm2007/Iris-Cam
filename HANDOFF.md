# v132
- HDR: 5-frame option = -2.8 / -1.8 / -0.8 / 0 / +1 EV. Whole-frame preload budget lowered to 220 MB (5 frames blend in strips).
- Monitoring: monitor.html restyled (theme colours), phone "browser link" dialog rebuilt (live dot, large PIN, QR card, actions).
Compile not run here; no device test.

# v131
- HDR: 3 frames = -1.9 / -0.9 / 0 EV; new 4-frame option = -2 / -1 / 0 / +1 EV (0 EV stays the reference; 2 frames unchanged). Flash HDR fires 4 pulses with 4 frames.
- LOOKS menu freeze: CineLut.has() no longer builds LUTs / parses the .cube under a shared lock on the UI thread; cache is a ConcurrentHashMap; custom .cube is preloaded in the background.
Compile not run here; no device test.

# v130
- Fast moving objects: exposure now aims at 1/2000 s and lowers ISO first (was ISO 800 until the sensor's shortest shutter); buffered stream asks for ZERO_SHUTTER_LAG noise reduction / edge; frame is rotated before the single JPEG encode (quality >= 95). Buffering is still limited to <=16.5 MP.
- Flash brightness: the old <100% path dimmed the TORCH and re-metered, so photos came out equally bright. It now fires the real pulse at the chosen strength with fixed exposure (1/60, ISO 200); the menu says so when the phone has no strength control.
- ScreenScale.kt: one density factor from a 428 x 950 dp reference (0.72..1.12), font scale capped at 1.15.
- LoadMeter: tiles with history graphs. Toggles / photo-video switch: spring motion. Faint outline on tiles, uppercase section labels, bouncier press.
- Portrait blur preview (photo background blur): runs PhotoPortraitBlur.apply with the shot's blur percent on the live frame; green tint optional (tap the label). Eye mode and video preview unchanged.
Compile not run here; no device test.

# v129
- Fixed: shutter/lens switching stuck after the app was backgrounded mid-shot (busy now cleared when the pending shot is dropped); a camera error while recording now stops and saves the clip before retrying (no more deleted clip, `recording` reset); one lost frame in a Night/Astro burst no longer drops the capture; a microphone error or a late audio format no longer costs video (file starts without sound after 1.5 s, mic loss is non-fatal); stop at the 3.9 GB split no longer discards the new segment (file bookkeeping now swaps on the encoder thread and is decided after the encoder stops); Runtime.gc() moved off the main thread; recorder release (encoders/mic) moved off the main thread; HDR frames are decoded once (preload) when they fit in ~260 MB; portrait-video segmentation reuses its frames (MlFramePool); queued photos keep the scene / noise-reduction / sensor-output / gain-map / file-name settings from the shutter press.
- Flash: AUTO now judges darkness from the camera's own flash-required state plus ISO / shutter / ISO x shutter; flash works with HDR, one pulse per bracket frame (2 frames = 2 flashes, 3 = 3), flash-metered middle frame.
- UI: load readout (CPU/GPU/RAM/TEMP) is now a movable panel: landscape left column under the histogram, portrait beside the gear/Fast buttons; focus slider uses the free height; monitor page and phone monitor dialog follow the app theme.
- Not done: moving recorder/renderer SETUP (encoder creation, GL init) off the main thread needs a restructure of configureAndStartInternal and a device test.
Compile not run here (no Kotlin compiler); no device test. Check on device: HDR+flash timing, mic-loss behaviour, split-at-stop.

# v119
Switch/slider/EQ/toggle colours follow the theme (Ui.FILL, SwitchTrack, SeekFill); themed menu icons and cards; one animation per panel, hardware layers, new interpolators. Compile-checked (ML libraries absent), no device test.

# v118
Reverted the v116 HDR frame buffering (capture failed); torch kept. Knobs now drawn and animated in Knobs.kt; switch haptics; menu switches slide. Compile-checked (ML libraries absent), no device test.

# v117
- Fixed the two compile errors (iconText nullable, WhiteBalance card icon). Animated slider/switch knobs and app toggle.
- Checked with kotlinc 2.2.0 against android.jar (no new errors vs v111; ML libraries unavailable) and aapt2 for the new drawables. No Gradle build or device test.

# v116
- Fast moving objects: flash On/Auto now runs a continuous torch (no strobe), and buffering stays on.
- HDR keeps 0 EV frames buffered (when the YUV size equals the photo size); the shutter captures only the other 1 or 2 exposures.
- Check on device: preview smoothness in HDR, and tone match between the buffered frame and the captured ones.
No Gradle build or device test.

# v115
Fixed: 18% now applies to Colour enhance > Shadow lifting (HDR lift back to 30); HDR toggle kept overwriting the chosen lift; failed saves left pending files. Lens search cached; stale update.apk / replay.mp4 removed; more memory freed when hidden; glass chips.
No Gradle build or device test.

# v114
Settings and Tools rows have icon tiles; Sound Studio sliders show name and value separately.
No Gradle build or device test.

# v113
- Fixed: camera gain map lost its settings / could turn black; bursts and sensor output no longer get a gain map; merged HDR encoded once; Autofocus: Fast/Smooth was hidden from both menus; disabled sliders looked active; slider knob clipped; 16-band EQ settings were reset.
- EQ graph redrawn, toggle cleanup, smaller Back button.
No Gradle build or device test.

# v112
- Ultra HDR: gain map now attached by Android's encoder to processed photos (colour enhance, looks, portrait), JPEG and HDR (new GainMaps.kt). Without an HDR bracket only highlights are boosted. Setting stays off by default.
- Sound Studio: EQ crash fix (redraw during touch), 8 bands. Shadow lift default 18% (pref zerodce4).
- Portrait photo/video start on Smart blur. New toggle/slider style (themes.xml), Back/Done buttons, vector icons instead of emoji.
- Screen Light, Lighting conditions, Performance, Phone capabilities, Settings guide moved to Settings; sections reordered.
- Left: build and device test. Custom ZoomSlider/VerticalSlider keep their old look.
No Gradle build or device test.

# v111
Fewer allocations: eye detection reuses two bitmaps (EyeTracker no longer recycles its input); blur-only mode skips the second pass; preview page caches the blur map, integer blend, reuses the detection bitmap.
No full Gradle build or device test.

# v111
Fewer allocations: eye detection reuses two bitmaps (EyeTracker no longer recycles its input); blur-only mode skips the second pass; preview page caches the blur map, integer blend, reuses the detection bitmap.
No full Gradle build or device test.

# v110
Video eye radial blur: own feed (any face, no steadiness gate), 100 ms detection while recording, works at 1080p60, about 2x stronger, smoothed, 1.5 s hold, no segmenter loaded in eye mode. Uniform lookups cached.
No full Gradle build or device test.

# v109
RAM: shadow model and photo GL released 6 s after the last save, then GC. HUD RAM shows java / native / graphics. Not measured on a device.

# v108
Portrait blur preview page redesigned (header, rounded preview with legend, hold to compare, control card, Reset / Done).
No full Gradle build or device test.

# v107
Portrait blur preview is a button opening its own page (BlurPreviewPage.kt), peaking-style green. Live preview memory: buffers and one detector reused; freed on Back.
No full Gradle build or device test.

# v106
Portrait blur dialogs: green mask preview is live at 540p (about 15 fps), with its own eye / subject detection.
No full Gradle build or device test.

# v105
Eye blur: back to the v103 shape, slightly more near the eye. Transition slider + green mask preview for eye, smart and manual blur (prefs eye_transition, bg_transition).
No full Gradle build or device test.

# v104
Eye radial blur starts nearer the eye and eases off at the edges (photo and video). Portrait video: Eye radial blur is its own option, exclusive with Smart/Manual background blur (pref portrait_video_eye).
No full Gradle build or device test.

# v103
Colour enhance: only Off / AI Shadows + Colour, default 100% (ver 30), new Shadow lifting slider (default 30). Eye radial blur: smoother photo gradient (6 levels), portrait video reconnected (was never fed), 12 taps. Sound Studio: DSP checked on desktop; header refresh fixed.
No full Gradle build or device test.

# v102
Fast moving objects: hold shutter or volume key to burst (max 20, queue 20; RAW 4). Default colour enhance strength 70% (config ver 29).
No full Gradle build or device test.

# v101
AI Shadows + Colour is the default (config ver 28 moves saved settings to it at 100%). Eye radial blur intensity slider 0-200% in the Portrait blur dialog (photo and portrait video).
No full Gradle build or device test.

# v100
Switch cover: held frame was drawn with an identity matrix (getImageMatrix before layout), now tracked in code. AI Shadows + Colour: 100% now equals the old 40%.
No full Gradle build or device test.

# v99
Video enhance removed (colour enhance is photo only). Video to photo transition: held frame scales to the photo field of view over a blurred backdrop, on black.
No full Gradle build or device test.

# v98
Mode switch: knob no longer bounces back; held frame comes from the preview renderer (PreviewGrab.latest) instead of getBitmap (black on device); longer fades.
No full Gradle build or device test.

# v97
Exposure: recording no longer auto-locks brightness; only the lock button holds it (double-tap and AE LOCK readout no longer lock). Colour enhance is photo only (Video enhance unchanged). New photo option "AI Shadows + Colour" (Zero-DCE gain map, then 3D LUT + vibrance/skin/toe; Zero-DCE weights: check licence for commercial use). Settings > Lens names and IDs: edit built-in IDs, add/edit/remove named lenses, reset IDs (new LensStore.kt, LensManagerDialog.kt).
No full Gradle build or device test.

# v90
ISO slider numbers no longer overlap. New Colour enhance screen (option cards, strength, Auto fine tune: shadows/contrast/colour/warmth) and Upscale screen.
No full Gradle build or device test.

# v89
Fixed build error (`private set` moved back to `busy`). Upscale is now bicubic with a halo-limited sharpen. Auto Enhance: better white balance sampling, night guard, flat-scene contrast. AI Enhance: eased in highlights.
Maths tested on the JVM; no Gradle build or device test.

# v88
Settings > Colour enhance: Off / Auto Enhance (thumbnail statistics to 33^3 LUT) / AI Enhance (Image-Adaptive-3DLUT classifier run in Kotlin, assets/models/enhance_3dlut.bin), strength 10-100. Applied to saved photos before looks; skipped for LOG, B&W and RAW-only. AI forward pass matched a numpy reference on the JVM. Weights were trained on MIT-Adobe FiveK: check the dataset terms before commercial use.
Not verified: no Gradle build or device test.

# v87
Upscale slider (Off, 16-36 MP). 2-frame HDR picks 0/-0.8 EV (bright) or 0/+0.8 EV (dark). No cooldown between shots; up to 12 JPEG or 4 RAW photos may process while shooting; volume presses are counted. Faster switch animation.
AI colour was requested; not yet added (approach to be chosen).
Not verified: no Gradle build or device test.

# v86
Chat bubbles no longer collapse to the width of the time stamp (words were clipped). Smoother photo/video and lens switch (sharp frame melts to soft, longer zoom and fade). Vignette slider for the four vintage film looks. JPEG/RAW switch in the gear drawer (photo). Volume shutter pressed during capture/processing is queued (one shot). Settings: upscale photos to about 24 MP (off by default).
Not verified: no Gradle build or device test.

# v83
manager.openCamera now runs on cameraExec (shared with the background close, so they stay in order). Callbacks and all state stay on the main thread. Session creation and recorder setup are still on the main thread.
Not verified: no Gradle build or device test.

# v82
Faster lens and photo/video switching: toggle delay 260 -> 130 ms, cover shown at once, reveal fade 240 -> 120 ms. Video file is created when recording starts, not at session setup (GlVideoRecorder.firstOutput is now a function). Switch time is logged ("SWITCH"), and shown as "SW" in the load readout. recover() and stop() hardened around the background camera close.
Not verified: no Gradle build or device test.

# v81
Browser monitor: one-row header, fixed REC bar on phones, side controls on wide screens, histogram/zebras/peaking, A-B moves folded, ISO/shutter shown in Manual only. Camera close on lens/mode change moved off the main thread (open and session setup are still on it). Monitoring code moved to MainMonitoring.kt; private members of MainActivity are now internal for this.
Not verified: no Gradle build or device test. Browser page tested in headless Chromium with mock data.

# v80
Portrait default plan now places toolMore (it never did: cause of the misplaced gear). Eye AF limited to the camera HAL face box, stricter landmark check, front-camera AF coordinates mirrored. Not tested on device.

# v79
Eye AF: one detector pass per frame, 480 px detection, holds through 3 missed frames, works with more than one face, correct eye-box size, correct AF region with crop zoom. Not tested on device.

# v78
Grids: Harmonic armature, Dynamic symmetry, Railman replace Rabatment and Safe area. Check for updates moved to Settings with a new page. Eye AF: an earlier tap no longer disables it; AF rescans when the box moves. Not tested on device.

# v77
Flash 100% uses the real strobe (AE precapture); double-exposure opacity/blend in Settings; themes replaced; eye AF no longer limited by focus distance; eye blur detects the face on the photo; gear position fixed; 3 grids; LOG note; Sound Studio hum removal + compressor; LUT-with-LOG removed.
Not verified: no Gradle build or device test.

# Formats: JPEG / RAW (DNG) / JPEG+RAW. HEIF, JPEG XL and 10-bit photo removed. Not built with Gradle or tested on device.

# Iris Cam v64 (photo formats)
- Formats panel (photo): File type JPEG / JPEG XL / HEIF / RAW, Bit depth 8 / 10, Display P3 (JPEG 8-bit), HDR and Ultra HDR switches. "Capture format" list removed.
- 10-bit: RAW_SENSOR -> RawDeveloper (P3) -> RGBA_F16 effects (GPU passes use ES3 + RGB10_A2) -> HEIC (HeifBox + HEVC Main10) or JXL (RGBA_1010102 input; do not give jxl-coder RGBA_F16).
- RAW now saves DNG + developed JPEG.
- Not verified: no Gradle build, no device test. Test on phone: each type, 10-bit with portrait + a LUT, P3 colours, HEIF/JXL open in gallery, release (minified) build.

# Iris Cam v35 handoff
- v35: app monitor uses HEVC when both phones have hardware codecs, SurfaceView with decoder rotation; H.264 High profile with fallback; higher bitrates. Protocol changed: update both phones.
- v34: camera setup errors no longer rethrow; gallery query off UI thread; faster sheet and mode transitions; single toast; press feedback. Known: CameraController still opens and configures the camera on the main looper.
- v33: review fixes (watchdog ignores covered preview, browser viewer closed with server, encoder gate timeout, single video dial, executor shutdown, browser player memory).
- v32: browser monitor gets hardware H.264 (WebH264.kt, /h264 WebSocket, fMP4 built in monitor.html), JPEG stream as fallback. Muxer box sizes checked in node only.
- v31: back buttons at the bottom; 720p/1080p choice on both monitors (command "monres"); lower-latency tuning.
- Added since v26.3: HDR quad moved into a VBO; nearby monitor (Bt*.kt, PulseView.kt: Bluetooth LE for discovery, controls and audio, Wi-Fi TCP for H.264 video drawn by PreviewRenderer.mirror); ZslBuffer keeps two frames; camera open guard and stall watchdog (CameraController.recover, MainActivity.watchPreview); cross-fade on mode/lens switch; app theme on both monitors.
- Not verified: no full Gradle build and no device test. New standalone files were compile-checked with kotlinc against android-34.
- Open: the preview freeze (lens/orientation change) has a probable fix but no log of it yet. An earlier report of 0.5 fps may be the same problem.
