package com.example.videocam

import android.app.Activity
import android.content.Intent
import android.net.Uri

/** Settings > About: privacy policy and credits. */
object AboutPages {
    private const val AUTHOR = "Juan David"
    private const val MAIL = "mrjdm2007@gmail.com"

    private fun open(a: Activity, intent: Intent) {
        runCatching { a.startActivity(intent) }
            .onFailure { android.widget.Toast.makeText(a, "No app can open this", android.widget.Toast.LENGTH_SHORT).show() }
    }

    private fun contact(a: Activity, col: android.widget.LinearLayout) {
        col.addView(FullPage.row(a, "Questions, bugs and performance reports: $MAIL") {
            open(a, Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$MAIL?subject=Iris%20Cam")))
        })
    }

    private fun para(a: Activity, col: android.widget.LinearLayout, title: String, body: String) {
        col.addView(FullPage.text(a, title, 15f, Ui.ACCENT).apply { setPadding(0, FullPage.dp(a, 16), 0, FullPage.dp(a, 4)) })
        col.addView(FullPage.text(a, body, 14f))
    }

    fun privacy(a: Activity) {
        FullPage.show(a, "Privacy policy") { col, _ ->
            para(a, col, "No data is collected", "Iris Cam has no account, ads, analytics or server of its own. It does not send your photos, videos, sound, location or usage to the author.")
            para(a, col, "On your phone", "Camera and microphone are used to take photos and record. Location is written into your files only while Location tag is on. Face, eye and subject detection run on the phone.")
            para(a, col, "Monitoring", "Only when you start it, picture and sound go directly to the devices you connect, over your local network or Bluetooth.")
            para(a, col, "Updates", "Only when you tap Check for updates, the app contacts GitHub to look for and download a new version. GitHub receives your IP address, as with any web request, under its own privacy policy.")
            para(a, col, "Google libraries", "Detection uses Google ML Kit. The component that uploads ML Kit's diagnostic and usage data to Google is removed from this app. Google Play services may download a detection model, under Google's own privacy policy.")
            contact(a, col)
        }
    }

    fun credits(a: Activity) {
        FullPage.show(a, "Credits") { col, _ ->
            para(a, col, "Author", AUTHOR)
            val repo = a.getString(R.string.update_repo)
            if (repo.isNotBlank()) col.addView(FullPage.row(a, "Source code: github.com/$repo") {
                open(a, Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/$repo")))
            })
            contact(a, col)
            para(a, col, "Portrait matting", "MODNet by Zhanghan Ke and others (github.com/ZHKKKe/MODNet, Apache 2.0), LiteRT conversion from litert-community on Hugging Face.")
            para(a, col, "AgX tone mapping", "AgX by Troy Sobotka; shader ported from three.js (MIT License, © three.js authors).")
            para(a, col, "Libraries", "AndroidX, ExifInterface, Material Components and LiteRT (Apache 2.0). Google ML Kit (ML Kit Terms of Service).")
            para(a, col, "Names", "Look names marked “inspired” are this app's own interpretations. Brand names belong to their owners, who do not endorse or sponsor this app.")
        }
    }
}
