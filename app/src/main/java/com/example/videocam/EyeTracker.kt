package com.example.videocam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions

/** Where the tracked eye (or an animal's head area) and its face box are, all 0..1 in the picture. */
data class EyeDetection(
    val eyeX: Float,
    val eyeY: Float,
    val faceCx: Float,
    val faceCy: Float,
    val faceW: Float,
    val faceH: Float,
    val animal: Boolean
)

/** One axis of a constant-velocity Kalman filter: position + velocity. */
private class Kalman1D(private val q: Float, private val r: Float) {
    var p = 0f
    var v = 0f
    private var p00 = 1f
    private var p01 = 0f
    private var p10 = 0f
    private var p11 = 1f

    fun reset(z: Float) {
        p = z
        v = 0f
        p00 = 0.01f
        p01 = 0f
        p10 = 0f
        p11 = 1f
    }

    fun predict(dt: Float) {
        p += v * dt
        val n00 = p00 + dt * (p01 + p10) + dt * dt * p11 + q * dt * dt * dt / 3f
        val n01 = p01 + dt * p11 + q * dt * dt / 2f
        val n10 = p10 + dt * p11 + q * dt * dt / 2f
        val n11 = p11 + q * dt
        p00 = n00
        p01 = n01
        p10 = n10
        p11 = n11
    }

    fun update(z: Float) {
        val s = p00 + r
        val k0 = p00 / s
        val k1 = p10 / s
        val y = z - p
        p += k0 * y
        v += k1 * y
        val n00 = (1f - k0) * p00
        val n01 = (1f - k0) * p01
        val n10 = p10 - k1 * p00
        val n11 = p11 - k1 * p01
        p00 = n00
        p01 = n01
        p10 = n10
        p11 = n11
    }
}

/**
 * Kalman filter for the eye position. Each detection is blended with where the eye was predicted to be, so the box
 * and the AF region glide instead of jumping, and [predict] keeps the box moving between detections.
 */
class EyeKalman {
    private val fx = Kalman1D(q = 1.5f, r = 0.0005f)
    private val fy = Kalman1D(q = 1.5f, r = 0.0005f)
    private var lastMs = 0L
    var active = false
        private set

    fun reset() {
        active = false
        lastMs = 0L
    }

    /** Fold in a new detection and return the filtered position. */
    fun update(x: Float, y: Float, nowMs: Long): Pair<Float, Float> {
        if (!active || nowMs - lastMs > 1500) {
            fx.reset(x)
            fy.reset(y)
            active = true
        } else {
            val dt = ((nowMs - lastMs) / 1000f).coerceIn(0.01f, 0.5f)
            fx.predict(dt)
            fy.predict(dt)
            fx.update(x)
            fy.update(y)
        }
        lastMs = nowMs
        return Pair(fx.p.coerceIn(0f, 1f), fy.p.coerceIn(0f, 1f))
    }

    /** Where the eye probably is now, from its last position and velocity (for up to a third of a second). */
    fun predict(nowMs: Long): Pair<Float, Float>? {
        if (!active) return null
        val dt = ((nowMs - lastMs) / 1000f).coerceIn(0f, 0.33f)
        return Pair((fx.p + fx.v * dt).coerceIn(0f, 1f), (fy.p + fy.v * dt).coerceIn(0f, 1f))
    }

    /** How fast the eye is moving, as a fraction of the picture per second. */
    fun speed(): Float = Math.hypot(fx.v.toDouble(), fy.v.toDouble()).toFloat()
}

/**
 * Eye autofocus helper. On a small picture of the preview it:
 *  1. looks for a person: the eye of the largest face (the eye nearer the camera when the head is turned);
 *  2. if there is no face and animals are enabled, checks whether an animal is in the picture and, if so,
 *     aims at the head area of the main object. ML Kit has no animal-eye model, so for animals this is
 *     the animal's head area, not the exact eye.
 * Positions are 0..1 in the picture.
 */
class EyeTracker {
    private val faceDetector: FaceDetector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .setMinFaceSize(0.08f)
            .build()
    )

    // The animal models are only created when animals are switched on.
    private val labeler by lazy {
        ImageLabeling.getClient(ImageLabelerOptions.Builder().setConfidenceThreshold(0.6f).build())
    }
    private val objects by lazy {
        ObjectDetection.getClient(
            ObjectDetectorOptions.Builder()
                .setDetectorMode(ObjectDetectorOptions.SINGLE_IMAGE_MODE)
                .enableMultipleObjects()
                .build()
        )
    }

    @Volatile
    var isBusy = false
        private set

    private var lastAnimalMs = 0L

    private val animalWords = setOf(
        "dog", "cat", "bird", "horse", "rabbit", "puppy", "kitten", "pet", "mammal", "animal", "fur", "snout",
        "whiskers", "carnivore", "dog breed", "cat breed", "livestock", "cow", "sheep", "goat", "hamster",
        "parrot", "duck", "chicken", "pony", "squirrel", "deer", "fox", "wildlife"
    )

    /** The eye of [face] to aim at: the nearer one when the head is turned, else the one closest to [centerX]. */
    private fun eyeOf(face: com.google.mlkit.vision.face.Face, centerX: Float): android.graphics.PointF? {
        val a = face.getLandmark(FaceLandmark.LEFT_EYE)?.position
        val b = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position
        return when {
            a != null && b != null -> {
                val leftInImage = if (a.x <= b.x) a else b
                val rightInImage = if (a.x <= b.x) b else a
                val yaw = face.headEulerAngleY
                when {
                    // head turned toward the right of the picture: the left-hand eye is nearer
                    yaw > 12f -> leftInImage
                    yaw < -12f -> rightInImage
                    else -> if (Math.abs(leftInImage.x - centerX) <= Math.abs(rightInImage.x - centerX)) leftInImage else rightInImage
                }
            }
            a != null -> a
            else -> b
        }
    }

    /**
     * Takes ownership of [bitmap]. [onResult] runs on the main thread with the target or null.
     * [refine], when given, supplies a bigger copy of the same picture: the face box found on the small picture is
     * cut out of it and searched again, so the eye is located on a picture where the face is large.
     */
    fun detect(
        bitmap: Bitmap,
        animals: Boolean,
        refine: (() -> Bitmap?)? = null,
        onError: (String) -> Unit = {},
        onResult: (EyeDetection?) -> Unit
    ) {
        if (isBusy) {
            bitmap.recycle()
            return
        }
        isBusy = true
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
        fun finish(result: EyeDetection?) {
            bitmap.recycle()
            isBusy = false
            onResult(result)
        }
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            faceDetector.process(image)
                .addOnSuccessListener { faces ->
                    val face = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
                    var result: EyeDetection? = null
                    if (face != null) {
                        val eye = eyeOf(face, w / 2f)
                        val bb = face.boundingBox
                        if (eye != null) {
                            result = EyeDetection(
                                (eye.x / w).coerceIn(0f, 1f), (eye.y / h).coerceIn(0f, 1f),
                                (bb.exactCenterX() / w).coerceIn(0f, 1f), (bb.exactCenterY() / h).coerceIn(0f, 1f),
                                (bb.width() / w).coerceIn(0f, 1f), (bb.height() / h).coerceIn(0f, 1f), false
                            )
                        }
                        // Stage 2: look for the eye again inside the face box, on a bigger picture
                        if (result != null && refine != null && bb.width() / w < 0.35f) {
                            val big = try { refine() } catch (_: Throwable) { null }
                            if (big != null) {
                                val sx = big.width / w
                                val sy = big.height / h
                                val mx = bb.width() * 0.25f
                                val my = bb.height() * 0.25f
                                val x0 = ((bb.left - mx) * sx).toInt().coerceIn(0, big.width - 2)
                                val y0 = ((bb.top - my) * sy).toInt().coerceIn(0, big.height - 2)
                                val x1 = ((bb.right + mx) * sx).toInt().coerceIn(x0 + 1, big.width)
                                val y1 = ((bb.bottom + my) * sy).toInt().coerceIn(y0 + 1, big.height)
                                val crop = try {
                                    Bitmap.createBitmap(big, x0, y0, x1 - x0, y1 - y0)
                                } catch (_: Throwable) {
                                    null
                                }
                                if (crop == null) {
                                    big.recycle()
                                    finish(result)
                                    return@addOnSuccessListener
                                }
                                val first = result
                                faceDetector.process(InputImage.fromBitmap(crop, 0))
                                    .addOnSuccessListener { faces2 ->
                                        val f2 = faces2.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
                                        val e2 = if (f2 != null) eyeOf(f2, crop.width / 2f) else null
                                        if (e2 != null) {
                                            finish(
                                                first.copy(
                                                    eyeX = ((x0 + e2.x) / big.width).coerceIn(0f, 1f),
                                                    eyeY = ((y0 + e2.y) / big.height).coerceIn(0f, 1f)
                                                )
                                            )
                                        } else {
                                            finish(first)
                                        }
                                    }
                                    .addOnFailureListener { finish(first) }
                                    .addOnCompleteListener {
                                        crop.recycle()
                                        big.recycle()
                                    }
                                return@addOnSuccessListener
                            }
                        }
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (result != null || !animals || now - lastAnimalMs < 600) {
                        finish(result)
                    } else {
                        // no person: is there an animal? (checked about twice a second to stay light)
                        lastAnimalMs = now
                        findAnimal(image, w, h, ::finish, onError)
                    }
                }
                .addOnFailureListener {
                    onError(it.message ?: "face detection failed")
                    finish(null)
                }
        } catch (_: Throwable) {
            finish(null)
        }
    }

    private fun findAnimal(
        image: InputImage,
        w: Float,
        h: Float,
        finish: (EyeDetection?) -> Unit,
        onError: (String) -> Unit
    ) {
        labeler.process(image)
            .addOnSuccessListener { labels ->
                val isAnimal = labels.any { it.text.lowercase() in animalWords }
                if (!isAnimal) {
                    finish(null)
                    return@addOnSuccessListener
                }
                objects.process(image)
                    .addOnSuccessListener { found ->
                        // the biggest object that doesn't fill the whole picture
                        val main = found
                            .filter { it.boundingBox.width() < w * 0.98f || it.boundingBox.height() < h * 0.98f }
                            .maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
                        if (main == null) {
                            finish(null)
                        } else {
                            val box = main.boundingBox
                            // head area: horizontally centred, in the upper part of the animal
                            finish(
                                EyeDetection(
                                    (box.exactCenterX() / w).coerceIn(0f, 1f),
                                    ((box.top + box.height() * 0.30f) / h).coerceIn(0f, 1f),
                                    (box.exactCenterX() / w).coerceIn(0f, 1f),
                                    (box.exactCenterY() / h).coerceIn(0f, 1f),
                                    (box.width() / w).coerceIn(0f, 1f),
                                    (box.height() / h).coerceIn(0f, 1f),
                                    true
                                )
                            )
                        }
                    }
                    .addOnFailureListener {
                        onError(it.message ?: "object detection failed")
                        finish(null)
                    }
            }
            .addOnFailureListener {
                onError(it.message ?: "animal detection failed")
                finish(null)
            }
    }

    fun close() {
        try {
            faceDetector.close()
        } catch (_: Throwable) {
        }
    }
}

/** Small green box on the tracked eye. It glides to each new position and ignores touches. */
class EyeBoxView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xFF39E75F.toInt()
        strokeWidth = 2.5f * resources.displayMetrics.density
    }
    private val rect = RectF()
    private var tx = 0.5f
    private var ty = 0.5f
    private var cx = 0.5f
    private var cy = 0.5f
    private var shown = false

    init {
        isClickable = false
        isFocusable = false
    }

    fun show(x: Float, y: Float) {
        tx = x
        ty = y
        if (!shown) {
            cx = x
            cy = y
        }
        shown = true
        postInvalidateOnAnimation()
    }

    fun hide() {
        if (shown) {
            shown = false
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (!shown || width == 0 || height == 0) return
        // glide toward the newest position
        cx += (tx - cx) * 0.35f
        cy += (ty - cy) * 0.35f
        val half = minOf(width, height) * 0.035f
        rect.set(cx * width - half, cy * height - half, cx * width + half, cy * height + half)
        canvas.drawRoundRect(rect, half * 0.25f, half * 0.25f, paint)
        if (Math.abs(tx - cx) > 0.002f || Math.abs(ty - cy) > 0.002f) postInvalidateOnAnimation()
    }
}
