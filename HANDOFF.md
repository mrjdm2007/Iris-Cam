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
