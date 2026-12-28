package com.example.videocam

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.Toast
import kotlin.concurrent.thread

/** Double exposure, and the Match Cut Guide (a faded reference frame). */
class ShotGuides(
    private val act: Activity, private val root: FrameLayout, private val tv: TextureView, private val anchor: View,
    private val cam: CameraController, private val cfg: () -> Config
) {
    companion object {
        const val PICK = 7341
        val BLENDS = listOf(
            "Normal" to android.graphics.BlendMode.SRC_OVER, "Screen" to android.graphics.BlendMode.SCREEN,
            "Multiply" to android.graphics.BlendMode.MULTIPLY, "Overlay" to android.graphics.BlendMode.OVERLAY,
            "Soft light" to android.graphics.BlendMode.SOFT_LIGHT, "Lighten" to android.graphics.BlendMode.LIGHTEN,
            "Darken" to android.graphics.BlendMode.DARKEN, "Add" to android.graphics.BlendMode.PLUS
        )
    }

    private val prefs = act.getSharedPreferences("iris_ui", Activity.MODE_PRIVATE)
    private fun layer() = ImageView(act).apply { scaleType = ImageView.ScaleType.CENTER_CROP; visibility = View.GONE }
    private val guide = layer()
    private val ghost = layer()
    var doubleExposure = false
        private set
    private var first: Uri? = null
    private var wasRecording = false
    private var recordedAt = 0L

    init {
        // just above the preview, below every control; never part of the recording
        var child: View = tv
        while (child.parent !== root) child = child.parent as View
        val at = root.indexOfChild(child) + 1
        root.addView(guide, at, FrameLayout.LayoutParams(1, 1))
        root.addView(ghost, at + 1, FrameLayout.LayoutParams(1, 1))
        prefs.getString("guide_uri", null)?.let { load(Uri.parse(it)) }
    }

    private fun toast(s: String) = Toast.makeText(act, s, Toast.LENGTH_SHORT).show()

    fun tick() {
        val video = cfg().mode == 0
        if (cam.recording && !wasRecording) recordedAt = android.os.SystemClock.elapsedRealtime()
        wasRecording = cam.recording
        val inFirstSeconds = !cam.recording || android.os.SystemClock.elapsedRealtime() - recordedAt < 3000L
        guide.alpha = prefs.getInt("guide_alpha", 35) / 100f
        show(guide, video && guide.drawable != null && inFirstSeconds)
        show(ghost, !video && first != null)
    }

    private fun show(v: ImageView, on: Boolean) {
        v.visibility = if (on) View.VISIBLE else View.GONE
        if (!on) return
        val p = v.layoutParams as ViewGroup.LayoutParams
        if (p.width != tv.width || p.height != tv.height) { p.width = tv.width; p.height = tv.height; v.layoutParams = p }
        val a = IntArray(2); val b = IntArray(2)
        tv.getLocationInWindow(a); root.getLocationInWindow(b)
        v.x = (a[0] - b[0]).toFloat(); v.y = (a[1] - b[1]).toFloat()
    }

    // ----- Match Cut Guide -----
    fun menu(choose: (String, List<String>, (Int) -> Unit) -> Unit): List<Pair<String, () -> Unit>> = listOf(
        "Match Cut Guide: ${if (guide.drawable == null) "Off" else "${prefs.getInt("guide_alpha", 35)}%"}" to {
            choose("Match Cut Guide", listOf("Import reference image", "Opacity", "Turn off")) { i ->
                when (i) {
                    0 -> act.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), PICK)
                    1 -> {
                        val steps = listOf(15, 25, 35, 50, 65)
                        choose("Guide opacity", steps.map { "$it%" }) { prefs.edit().putInt("guide_alpha", steps[it]).apply() }
                    }
                    else -> { prefs.edit().remove("guide_uri").apply(); guide.setImageDrawable(null) }
                }
            }
        },
        "Double exposure: ${if (doubleExposure) "On" else "Off"}" to {
            doubleExposure = !doubleExposure
            first = null
            ghost.setImageDrawable(null)
            toast(if (doubleExposure) "Take the first photo, then frame the second over it" else "Double exposure off")
        }
    )

    fun onPicked(uri: Uri) {
        runCatching { act.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        prefs.edit().putString("guide_uri", uri.toString()).apply()
        load(uri)
    }

    private fun load(uri: Uri) {
        val bmp = runCatching { decode(uri, 2) }.getOrNull()
        if (bmp == null) toast("Couldn't open the reference image") else guide.setImageBitmap(bmp)
    }

    private fun decode(uri: Uri, sample: Int): Bitmap? =
        if (Build.VERSION.SDK_INT >= 28) ImageDecoder.decodeBitmap(ImageDecoder.createSource(act.contentResolver, uri)) { d, _, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.isMutableRequired = true
            d.setTargetSampleSize(sample)
        } else act.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample; inMutable = true })
        }

    // ----- Double exposure -----
    fun onPhotoSaved(uri: Uri) {
        if (!doubleExposure || act.contentResolver.getType(uri) != "image/jpeg") return
        val one = first
        if (one == null) {
            first = uri
            ghost.alpha = prefs.getInt("dx_alpha", 50) / 100f
            runCatching { decode(uri, 4) }.getOrNull()?.let { ghost.setImageBitmap(it) }
            return
        }
        first = null
        ghost.setImageDrawable(null)
        thread {
            // full resolution first; halve only if the phone runs out of memory
            val ok = listOf(1, 2).any { sample ->
                try {
                    val a = decode(one, sample)!!
                    val b = decode(uri, sample)!!
                    Canvas(a).drawBitmap(b, null, android.graphics.Rect(0, 0, a.width, a.height), Paint(Paint.FILTER_BITMAP_FLAG).apply {
                        alpha = prefs.getInt("dx_alpha", 50) * 255 / 100
                        blendMode = BLENDS[prefs.getInt("dx_blend", 0).coerceIn(0, BLENDS.lastIndex)].second
                    })
                    b.recycle()
                    save(a, "IRIS_DOUBLE")
                    a.recycle()
                    true
                } catch (_: Throwable) { false }
            }
            act.runOnUiThread { toast(if (ok) "Double exposure saved" else "Couldn't combine the two photos") }
        }
    }

    private fun save(bmp: Bitmap, prefix: String) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "${prefix}_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Iris Cam")
        }
        val uri = act.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
        act.contentResolver.openOutputStream(uri)!!.use { check(bmp.compress(Bitmap.CompressFormat.JPEG, 97, it)) }
    }
}
