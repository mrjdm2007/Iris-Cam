# Iris Cam — source update notes

This project is an in-progress source update. It is not represented as a device-tested release.

## Changes in this update

- Kept the app ID as `com.iris.cam` and the visible app name as **Iris Cam**.
- Strengthened the Material 3 dark theme (amber accent, surface palette, Material alert dialogs) and updated camera chips/readouts to use a more consistent rounded surface treatment.
- Kept stabilization as one ON/OFF control. When enabled, Camera2 is asked for OIS and EIS together; each request is capability-checked by the camera controller. No custom 4K-to-1080p stabilization render is requested.
- Removed hard-coded camera ID assumptions from camera enumeration. Camera IDs now come from `CameraManager`, logical multi-camera devices are preferred, and labels are derived from lens metadata.
- Added a 60 fps lens compatibility check. When a selected camera cannot provide 60 fps, the app tries a compatible back-facing camera before falling back to 30 fps.
- Added a 480p preview option (alongside 720p and 1080p); recording resolution remains independent.
- Restricted 12.6 MP upscaling to detected auxiliary focal lengths. Main-camera captures are not upscaled.
- Added a selectable 2-frame or 3-frame HDR fusion bracket. The 2-frame path aligns two exposures and blends highlight/shadow regions; the 3-frame path uses the existing three-exposure fusion algorithm.
- Kept native Ultra HDR (`JPEG_R`) as a separate Camera2 capture mode. Multi-frame fusion currently produces a standard JPEG; selecting multi-frame HDR automatically switches to Phone JPEG so bracket frames are not silently discarded.
- Kept **Black and White**, added an independent highlight-selective **Glow filter**, and added a cool **Blue cinematic photo filter**. All are saved-photo filters with persistent toggles; Blue is a colour grade, not depth-based background blur. Glow applies a soft, highlight-oriented bloom to the saved JPEG without changing the live preview or the existing Golden Hour / Dream Glow looks.
- Improved laptop monitor capture to produce up to 1080p (falling back to 720p when the selected preview is smaller) at a 30 fps target, moved bitmap capture/compression off the UI thread, reused the working bitmap, and reduced per-frame copying. Resolution and frame rate are best-effort and depend on the phone and connection.
- While laptop monitoring is active in video mode, the phone requests its flat camera tone curve; the previous flat setting is restored when monitoring stops. LUT application remains on the laptop.
- Laptop monitoring is Wi-Fi-only. The app advertises only a `wlan*` IPv4 address and provides a browser URL plus PIN; USB/ADB reverse monitoring and its in-app instructions have been removed. When a pixel filter is enabled, the app switches from native Ultra HDR JPEG_R to standard JPEG so the filter is rendered rather than silently skipped; native gain-map files remain untouched when filters are off.
- Expanded laptop `.cube` parsing to accept standard 3D LUTs and 1D-only LUTs, and added shader/program error reporting. The laptop applies the LUT locally in WebGL; the phone does not apply it to the monitoring stream.
- Kept the laptop REC/CAPTURE control and the focus, zoom and exposure controls with their A/B marks and timed racks.
- Added a searchable in-app Settings Guide under TOOLS, with grouped explanations of capture, exposure, focus, zoom/racking, image formats, looks, preview overlays, video and utilities.
- Reworked the on-screen exposure readout into AUTO/MANUAL, ISO and shutter values. AUTO shows live values without editing; MANUAL exposes ISO and shutter editing. The three readouts stack vertically in portrait and sit horizontally in landscape.
- Added a small purple dot to identify whether the shared A/B rack currently targets ZOOM or EXPOSURE.
- Made zoom and exposure slider widths adapt to available screen width while retaining density-independent minimum and maximum sizes.
- Photos and videos are published through Android MediaStore under `Pictures/Iris Cam` and `Movies/Iris Cam`, with `IS_PENDING` cleared after writing. This makes the local folders available to media providers such as Google Photos; cloud backup remains controlled by the user's Google Photos settings.
- Removed the obsolete Good Take flagging/renaming/favourite-marking backend.
- Monitoring is stopped from the app when it leaves the foreground. The monitor server now recreates its worker pool on restart, so opening the monitor again after stopping it does not reuse a shut-down executor.

## Important limitations still requiring implementation or device validation

- The monitor transport is still MJPEG, not the planned hardware H.264/WebCodecs pipeline. Up to 1080p/30 is a target, not a guaranteed measured rate; it falls back to 720p when the chosen preview is smaller. Monitoring is intentionally Wi-Fi-only.
- Native JPEG_R files preserve the camera-generated Ultra HDR gain map. The app now opens still photos in an in-app full-screen viewer using Android ImageDecoder and reports when a JPEG_R gain map is present; actual HDR highlight rendering still depends on Android version, HWUI, display capability, and system HDR settings.
- Multi-frame HDR fusion outputs standard JPEG, not a newly-authored Ultra HDR gain-map JPEG. The two-frame fusion is an exposure-fusion implementation, not a full GCam HDR+ pipeline.
- A true depth-aware portrait blur, video VHS/Glow effects, and a dedicated H.264/WebCodecs monitor transport remain outstanding. The in-app photo viewer now uses ImageDecoder and detects native JPEG_R gain maps. A lifecycle pass now adds terminal CameraController release, shuts down Activity worker executors on destruction, and unregisters the thermal listener; broader crash and device testing remains outstanding. The Blue cinematic filter is a colour grade only and does not simulate portrait depth. The new Glow toggle is a saved-photo filter, not a live video effect. Golden Hour and Dream Glow are already available as photo looks; they are not depth-aware portrait effects. The linked zoom/focus A/B rack for Dolly Zoom is already implemented.
- Camera mode/orientation crash fixes, physical lens switching, the 0.5x–7x zoom endpoints, runtime camera recovery, and the new adaptive 1080p monitor path require physical testing across the target phone and other devices. GitHub Actions has successfully compiled the Android debug APK for the previous lifecycle update. Physical camera and media-provider behaviour still requires testing on the Edge 50 Neo and another Android device.

## Build

The GitHub Actions workflow builds `:app:assembleDebug` using JDK 17 and Gradle 8.7. The latest lifecycle, audio-teardown and Good Take cleanup changes compile successfully in run #75. The project still requires physical-device validation on the Edge 50 Neo and another Android device.

## Additions (latest changes)

- **Layout defaults**: `defaultTargets()` in `MainActivity` positions every panel from the reference portrait and
  landscape screenshots (layout schema 4 resets saved layouts once). Panels you move yourself are saved and win.
- **1.4x button** replaces the 2x chip (TOOLS > "1.4x button" turns it off, which brings the 2x chip back). Tap: 1.4x
  crop and, in photo mode, Portrait 80% + Bokeh enhancement 60%; tap again restores the previous values.
- **Looks**: Sony S-Cinetone / Panasonic / Nikon are unchanged. Added "Cinema LUT" Natural / Rich / Soft (ids 33-35,
  generated 3D LUTs in `CineLut.kt`) and an imported .cube option (id 32, LOOKS > Import .cube LUT).
- **Image menu**: "Edge enhancement" (Off / Standard / High; video default Off as before, photo default Standard) and
  "Sensor output (no processing)": no looks, contrast, RGB trim, flat profile, noise reduction, edge enhancement, EIS
  or chromatic-aberration correction, sRGB tone curve; Portrait and Bokeh enhancement stay on.
- **Red chroma cut removed** everywhere (looks, recorder shader, preview).
- **Natural is untouched**: config v16 drops the hidden 10% default video/photo contrast that forced the GL renderer.
- **GPU preview** (`PreviewRenderer.kt`): look, Sobel focus peaking and false colour in the shader; falls back to the
  old CPU paths for >60 fps sessions or if EGL setup fails.
- Not compiled in the authoring environment: build with the GitHub Actions workflow and fix any small errors.

## Latest additions

- **Portrait video** (Image > Portrait video): ML Kit Selfie Segmentation (`PortraitVideoSegmenter.kt`) looks at a
  256x256 picture of the recorded framing about 8 times a second; the recorder shader (`CropRenderer`) blurs the
  background lightly using a smoothed person mask. 1080p and below, 30 fps or less; applied to the recording only.
- **Resolutions**: 1080p is the minimum; 4K, 3K (3072x1728), 1440p and 1080p are offered. A size the camera does not
  list is rendered by the GPU from the next larger camera size (`Config.outH`, `CameraController.outSize()`).
- **Photo size** list also offers 2.07 MP (1920x1080) next to the 6 MP+ sizes.
- **Sensor output** is a tick-box panel (Image > Sensor output): stabilization and noise reduction are kept unless ticked.
- **Stabilization** has an "OIS only" option (value 3).
- **Portrait photo blur** runs to 200% (radius keeps growing past 100%); the 1.4x button sets Portrait 100% / Bokeh 60%.
- **Exposure** defaults to Auto (config v17 resets a saved Smart once); the flash chip shows N/A outside Auto.
- **Long menus** (Looks) open as a scrollable list.
- The GPU preview now draws into an upright-shaped buffer (width/height swapped) so the TextureView transform is right,
  and the look is re-applied whenever the preview switches between the GPU renderer and the plain preview (prevents the
  look being applied twice after a resolution change).

## Portrait video update

- Segmentation rate is 6 masks per second, analysed by a pool of two workers (`PortraitVideoSegmenter`). People mode =
  Selfie Segmentation (fast); "Also detect objects and pets" = Subject Segmentation (heavier). Default blur 15%.
- The blur is computed once per frame in a half-resolution pre-pass (6 / 8 / 12 taps by blur amount) and the main pass
  does a single lookup.
- Turning portrait video on switches to 1080p 30 fps and records without a look; the preview shows no look either.
- GPU preview draws into the surface's current size every frame (the TextureView resizes it on layout).
- Fixed: saved look ids 32-35 (imported LUT and Cinema LUT looks) were reset to Sony at app start.
- Sensor output and Portrait video dialogs use custom views (a dialog message hides list items); the Looks dialog scrolls.

## Eye autofocus, portrait video peaking, fixes (latest)

- **Build fix**: `PreviewGrade.setLut()` clashed with the generated setter of `var lut` (JVM signature clash); the method is
  now `useLut()`. Mask helpers are `publishMask()`/`clearMask()` for the same reason.
- **Eye autofocus** replaces face-box autofocus (TOOLS > Eye autofocus): `EyeTracker.kt` runs ML Kit Face Detection (bundled model, works offline) on a
  small copy of the preview (about 5 times a second), picks the eye nearer the camera, draws a small green box
  (`EyeBoxView`) and points AF at it (`CameraController.setEyeFocus()`). The focus slider follows the live AF distance
  as before. Paused while focus is manual or tapped.
- **Portrait video**: segmentation runs only while recording, or in standby only when PEAK is on (peaking preview). With PEAK on,
  the preview shows sharp edges only where the picture stays unblurred plus a yellow line along the cut-out edge. The mask is
  stored in upright camera-frame coordinates (`vUp`), shared by the recorder and the preview. Up to 1440p at 30 fps, or 1080p at
  60 fps with stabilization and noise reduction off. Turning it on switches looks off and restores the previous look afterwards.
- **Looks**: default Natural; the last look is saved immediately and remembered (the saved id was previously clamped to 31).
- **Sensor output**: tapping the item toggles it; "Sensor output settings" has the two tick boxes.
- Readouts panel is scaled to 68% so it stays clear of the AF button.
- GPU preview puts its surface back to the camera-frame size when the TextureView resizes it.

## Eye autofocus for animals, menus

- `EyeTracker`: people first (face landmarks -> nearer eye). With no face and "Eye autofocus for animals" on (TOOLS), ML Kit
  Image Labeling (about twice a second) checks for an animal and ML Kit Object Detection finds the main object; AF aims at the
  upper part of it (head area). ML Kit has no animal-eye model, so this is approximate. A real animal-eye TFLite model could
  replace `findAnimal()`.
- No face or animal for about 0.6 s -> the AF region is cleared and normal continuous AF resumes.
- The green box glides to each new position (`EyeBoxView`).
- Menus with more than 8 items (Image, Tools, Looks list) open as scrollable dialogs; the IMAGE chip lights up when Sensor
  output or Portrait video is on.

- Portrait video is allowed up to 4K at 30 fps (and 1080p at 60 fps). Above 1440p, or at 60 fps, stabilization and noise
  reduction are forced off and looks are off (`CameraController.portraitLean()`). 4K is the heaviest case for the GPU/encoder.

## Portrait cut-out quality

- Segmentation alternates between the whole frame (every 3rd pass) and a zoomed square crop around the subject, so the person
  fills the model's 256x256 input. Results are merged (`CropRenderer.composite()`) into one 512x512 mask in upright-frame
  coordinates, smoothed over time (EMA 0.4/0.6), and the crop for the next passes is derived from the mask's bounding box
  (25% margin). Edge transition in the shader is a little crisper (0.36-0.64).
- `PortraitVideoSegmenter` now returns raw masks plus the crop used (tag); smoothing moved to the compositor.
- Next step if more quality is wanted: a dedicated video-matting TFLite model (for example RVM) instead of Selfie Segmentation.

## 1.4x mode, eye AF Kalman, highlight metering, frame-drop warning

- **1.4x mode** (`MainActivity.toggleQuick14()`): photo = 1.4x + Portrait 100% + Bokeh 60%. Video = 1.4x + Portrait video 10% blur at
  1440p 30 fps with looks off (stabilization stays on at 1440p30; it is forced off only above 1440p or at 60 fps). Panel positions are
  saved per orientation and separately for 1.4x mode (`layoutPrefs()` adds `_14`); TOOLS > Edit layout while 1.4x is on edits the 1.4x
  layout. Tapping the button again restores zoom, settings and the normal layout. 1.4x mode ends when the app restarts.
- **Eye AF**: `EyeKalman` (constant-velocity Kalman filter) smooths the eye position and predicts it between detections. Two stages:
  face box as the AF target first, then a small box on the eye once the eye has settled (3 steady detections); the AF region only
  moves when the target moves by half a box (`CameraController.setEyeFocus(nx, ny, sizeFrac)`).
- **Highlight-weighted metering** (Image menu): `PreviewRenderer.clipStats()` measures the share of white pixels on a 64x36 copy of the
  camera frame (`PreviewGrade.clipFraction`); `CameraController.adjustHighlights()` lowers AE compensation (up to 9 steps) when more
  than 2% clips and relaxes it slowly. Needs the GPU preview (not available above 60 fps).
- **Frame drops**: the GPU recorder compares frame timestamps (`CropRenderer`), otherwise the camera's sensor timestamps are used;
  `Callbacks.onFrameDrop()` shows a red "FRAMES DROPPED" label for 4 s and a count when the clip ends.
- The portrait cut-out analysis now also runs in standby when PEAK is on in portrait video (before, the renderer returned early).

## Portrait video optimisation, face-gated ramp, saturation

- Portrait video only starts when a face is present (Camera2 face statistics) and eases in over 3 s (eases out over 1.5 s once the face
  is gone for 1 s): `CameraController.tickPortraitRamp()` -> `CropRenderer.portraitStrength`. The cut-out analysis stops without a face.
- Objects/pets are no longer part of portrait video (selfie model only).
- Optimisation: the 256x256 read-back is deferred one frame (no GPU stall); the 512x512 mask merge runs as four parallel bands with
  precomputed sampling tables and rotating buffers; three segmenter workers; mask upload buffers reused; blur pre-pass and analysis
  skipped at strength 0; clip statistics measured only when highlight metering is on; preview look cache.
- Eye AF: stage 2 cuts the face box out of a 640 px copy and searches it again (accurate mode = recording or photo; relaxed 700 ms in video standby).
- 1.4x in video is a zoom button only (the 1.4x layout still switches); photo keeps portrait 100% / bokeh 60%.
- Video saturation (Image menu, video): 100% = untouched; other values go through the GPU renderer and also show in the preview.
