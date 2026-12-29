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
