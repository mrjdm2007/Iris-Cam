package com.example.videocam

import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build

/** HEVC gives a clearly better picture per bit, but is only worth it on a hardware codec. */
object Codecs {
    fun hardwareHevc(encoder: Boolean): Boolean = Build.VERSION.SDK_INT >= 29 && runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { c ->
            c.isEncoder == encoder && c.isHardwareAccelerated && c.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) }
        }
    }.getOrDefault(false)
}
