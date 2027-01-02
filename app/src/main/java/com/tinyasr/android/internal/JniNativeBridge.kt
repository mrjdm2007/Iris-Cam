package com.tinyasr.android.internal

/** The names here must match the functions inside libtinyasr.so exactly, so don't rename or move this file. */
class JniNativeBridge {
    external fun nativeLoadModels(asrPath: String, vadPath: String, paraPath: String?, threads: Int): Long
    external fun nativeFreeModels(handle: Long)
    external fun nativeSessionNew(models: Long, lang: String, beam: Int, lowCpu: Boolean, title: String?, description: String?, caption: String?, phrases: Array<String>, boost: Float): Long
    external fun nativeSessionPush(handle: Long, pcm: FloatArray, offset: Int, count: Int): String
    external fun nativeSessionFinish(handle: Long): String
    external fun nativeSessionFree(handle: Long)
}
