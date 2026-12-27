package com.example.videocam

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.LocationManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** File names you can search: date-place-iriscam-mode-time. */
object SmartName {
    private fun prefs(c: Context) = c.getSharedPreferences("iris_ui", Context.MODE_PRIVATE)
    fun on(c: Context) = prefs(c).getBoolean("smart_names", false)
    fun set(c: Context, on: Boolean) = prefs(c).edit().putBoolean("smart_names", on).apply()

    @Volatile private var checkedAt = 0L

    /** Looks up the place name in the background, at most once a minute. It is remembered for offline shots. */
    fun refreshPlace(c: Context) {
        if (!on(c) || System.currentTimeMillis() - checkedAt < 60_000) return
        if (c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val app = c.applicationContext
        Thread {
            runCatching {
                val lm = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
                val at = lm.getProviders(true).mapNotNull { lm.getLastKnownLocation(it) }.maxByOrNull { it.time } ?: return@runCatching
                @Suppress("DEPRECATION")
                val a = Geocoder(app, Locale.ENGLISH).getFromLocation(at.latitude, at.longitude, 1)?.firstOrNull() ?: return@runCatching
                val name = (a.subLocality ?: a.locality ?: a.subAdminArea ?: a.adminArea)?.filter { it.isLetterOrDigit() }
                if (!name.isNullOrEmpty()) { prefs(app).edit().putString("place", name).apply(); checkedAt = System.currentTimeMillis() }
            }
        }.start()
    }

    fun mode(c: Config): String = when {
        c.mode == 0 -> if (c.portraitVideo) "portrait-video" else "video"
        c.portraitPhotoModeEnabled -> "portrait"
        c.fastMovingObjects -> "fast-subjects"
        c.scene == 1 -> "night"
        c.scene == 2 -> "astro"
        c.scene == 3 -> "hdr"
        else -> "photo"
    }

    fun build(c: Context, mode: String): String {
        refreshPlace(c)
        val now = Date()
        val day = SimpleDateFormat("ddMMyyyy", Locale.US).format(now)
        val time = SimpleDateFormat("HHmmss", Locale.US).format(now)
        return "$day-${prefs(c).getString("place", "UnknownPlace")}-iriscam-$mode-$time"
    }
}
