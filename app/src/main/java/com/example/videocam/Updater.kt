package com.example.videocam

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Checks the latest GitHub release and installs its APK over this app. Settings and photos are kept. */
object Updater {
    private const val DONE = "com.iris.cam.INSTALL_STATUS"
    private var busy = false
    private var receiver: BroadcastReceiver? = null

    private class Release(val code: Long, val name: String, val url: String, val size: Long)

    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000
        readTimeout = 20_000
        setRequestProperty("User-Agent", "IrisCam")
    }

    private fun alive(a: Activity) = !a.isFinishing && !a.isDestroyed
    private fun toast(a: Context, t: String) = Toast.makeText(a, t, Toast.LENGTH_LONG).show()
    private fun message(a: Activity, title: String, text: String) {
        if (alive(a)) MaterialAlertDialogBuilder(a).setTitle(title).setMessage(text)
            .setPositiveButton("OK", null).show().also { Ui.sheet(it) }
    }

    fun check(a: Activity) {
        val repo = a.getString(R.string.update_repo)
        if (repo.isEmpty()) return message(a, "Updates not set up", "This build doesn't know its GitHub repository. Install a build made by GitHub Actions.")
        if (busy) return toast(a, "Already checking or downloading")
        busy = true
        toast(a, "Checking for updates…")
        Thread {
            val result = runCatching { latest(repo) }
            a.runOnUiThread {
                busy = false
                if (!alive(a)) return@runOnUiThread
                val info = a.packageManager.getPackageInfo(a.packageName, 0)
                val r = result.getOrNull()
                when {
                    result.isFailure -> message(a, "Couldn't check", "Check your internet connection and try again.\n(${result.exceptionOrNull()?.message})")
                    r == null || r.code <= info.longVersionCode -> message(a, "All up to date", "You have version ${info.versionName}.")
                    else -> MaterialAlertDialogBuilder(a)
                        .setTitle("Update available")
                        .setMessage("${r.name} (${r.size / 1_000_000} MB). You have ${info.versionName}.")
                        .setPositiveButton("Update") { _, _ -> download(a, r) }
                        .setNegativeButton("Later", null)
                        .show().also { Ui.sheet(it) }
                }
            }
        }.start()
    }

    /** Null when the repository has no release with an APK yet. */
    private fun latest(repo: String): Release? {
        val c = open("https://api.github.com/repos/$repo/releases/latest")
        try {
            if (c.responseCode == 404) return null
            check(c.responseCode == 200) { "GitHub answered ${c.responseCode}" }
            val j = JSONObject(c.inputStream.bufferedReader().readText())
            val code = j.getString("tag_name").removePrefix("v").toLongOrNull() ?: return null
            val assets = j.getJSONArray("assets")
            for (i in 0 until assets.length()) {
                val f = assets.getJSONObject(i)
                if (f.getString("name").endsWith(".apk")) return Release(code, j.optString("name", "v$code"), f.getString("browser_download_url"), f.getLong("size"))
            }
            return null
        } finally {
            c.disconnect()
        }
    }

    private fun download(a: Activity, r: Release) {
        if (!a.packageManager.canRequestPackageInstalls()) {
            toast(a, "Allow Iris Cam to install updates, then check for updates again")
            runCatching { a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${a.packageName}"))) }
            return
        }
        busy = true
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val dialog = MaterialAlertDialogBuilder(a).setTitle("Downloading update").setMessage("0%").setCancelable(false)
            .setNegativeButton("Cancel") { _, _ -> cancelled.set(true) }.show()
        val app = a.applicationContext
        Thread {
            val file = File(app.cacheDir, "update.apk")
            val result = runCatching {
                val c = open(r.url)
                try {
                    c.inputStream.use { input ->
                        file.outputStream().use { out ->
                            val buf = ByteArray(65536)
                            var got = 0L
                            var shown = -1L
                            while (!cancelled.get()) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                got += n
                                val pct = got * 100 / r.size.coerceAtLeast(1)
                                if (pct != shown) { shown = pct; a.runOnUiThread { dialog.setMessage("$pct%") } }
                            }
                        }
                    }
                } finally {
                    c.disconnect()
                }
                if (cancelled.get()) return@runCatching
                check(file.length() == r.size) { "The download was incomplete" }
                val apk = app.packageManager.getPackageArchiveInfo(file.path, 0)
                check(apk?.packageName == app.packageName) { "That file isn't an update for this app" }
                install(app, a, file)
            }
            file.delete() // the installer holds its own copy
            a.runOnUiThread {
                busy = false
                if (alive(a)) {
                    dialog.dismiss()
                    result.exceptionOrNull()?.let { message(a, "Update failed", it.message ?: "Please try again.") }
                }
            }
        }.start()
    }

    private fun install(app: Context, a: Activity, file: File) {
        receiver?.let { runCatching { app.unregisterReceiver(it) } }
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                        @Suppress("DEPRECATION")
                        val ask = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                        runCatching { a.startActivity(ask) }
                    }
                    PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> {}
                    PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                        message(a, "Update failed", "Android refused this APK. If it was signed with a different key, back up your settings, uninstall once and install the new build.")
                    else -> message(a, "Update failed", i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Please try again.")
                }
            }
        }
        receiver = r
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(r, IntentFilter(DONE), Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(r, IntentFilter(DONE))

        val installer = app.packageManager.packageInstaller
        val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
        try {
            installer.openSession(id).use { s ->
                s.openWrite("iris.apk", 0, file.length()).use { out ->
                    file.inputStream().use { it.copyTo(out) }
                    s.fsync(out)
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                s.commit(PendingIntent.getBroadcast(app, id, Intent(DONE).setPackage(app.packageName), flags).intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }
}
