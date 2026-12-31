package com.example.videocam

import android.app.Activity
import android.app.Application
import android.os.Bundle

/** Gives every screen the same press animation, and lets each new screen's content rise into place. */
class IrisApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Themes.load(this)
        // files left behind if the app was closed mid-download or mid-replay; off the main thread so launch isn't held up
        Thread {
            val old = System.currentTimeMillis() - 3_600_000L // a recent one may still be in use
            listOf("update.apk", "replay.mp4").map { java.io.File(cacheDir, it) }.filter { it.lastModified() < old }.forEach { it.delete() }
        }.start()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            private val fresh = HashSet<Activity>()
            override fun onActivityCreated(a: Activity, s: Bundle?) { Themes.apply(a); if (s == null) fresh.add(a) }
            override fun onActivityResumed(a: Activity) {
                val root = a.window.decorView
                root.post {
                    Ui.applyPressFx(root)
                    if (Themes.reopen && a is MainActivity) { Themes.reopen = false; Themes.show(a) }
                    // the camera screen keeps its own layout animations
                    if (fresh.remove(a) && a !is MainActivity) root.findViewById<android.view.View>(android.R.id.content)?.let { Ui.enter(it) }
                }
            }
            override fun onActivityDestroyed(a: Activity) { fresh.remove(a) }
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, s: Bundle) {}
        })
    }
}
