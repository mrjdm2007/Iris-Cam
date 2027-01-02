package com.example.videocam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import com.tinyasr.android.internal.JniNativeBridge
import org.json.JSONArray
import java.io.File
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream

/** On-device English speech recognition (TinyASR): voice commands, live subtitles and an .srt file per recording. */
object Speech {
    enum class Command { RECORD, STOP, PHOTO }

    private const val BASE = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/0b8ad96c026b90e3d47e20fa2b3d7b0c87a68239/models/"
    private class Asset(val name: String, val size: Long, val sha: String)
    private val VAD = Asset("silero_vad.onnx", 2_204_103L, "f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31")
    private var packs: Map<String, Asset> = emptyMap()

    /** Language code to model file, from the list shipped with the app. */
    private fun packs(c: Context): Map<String, Asset> {
        if (packs.isEmpty()) packs = c.assets.open("tinyasr_packs.tsv").bufferedReader().readLines().filter { it.isNotBlank() }.flatMap { line ->
            val (file, size, sha, languages) = line.split('\t')
            val asset = Asset(file, size.toLong(), sha)
            languages.split(',').map { it to asset }
        }.toMap()
        return packs
    }

    fun languageName(code: String): String = Locale.forLanguageTag(code).getDisplayName(Locale.US).ifBlank { code }

    /** Code and name of every language, by name. */
    fun languages(c: Context) = packs(c).keys.map { it to languageName(it) }.sortedBy { it.second }

    /** Size of one language's download, in MB. */
    fun downloadMb(c: Context, code: String) = (((packs(c)[code]?.size ?: 0L) + VAD.size) / 1_000_000L).toInt()

    /** Language for subtitles; voice commands are English and work while this is "en". */
    @Volatile var language = "en"
    @Volatile var burnIn = false

    /** The line now on screen and when it last changed, read by the video renderer. */
    @Volatile var line = ""
    @Volatile var lineAt = 0L

    private class Word(val text: String, val start: Float, val end: Float, val join: Boolean)

    var commands = false
    var subtitles = false
    var onCommand: (Command) -> Unit = {}
    var onText: (String) -> Unit = {}
    var onError: (String) -> Unit = {}
    /** True while a voice is being picked up by the idle microphone. */
    var onVoice: (Boolean) -> Unit = {}

    private const val CHUNK = 5120 // 0.32 s at 16 kHz, the engine's own step: fewer wake-ups than tiny pieces
    private var held = FloatArray(CHUNK) // recorder audio waiting to fill a chunk (audio thread)
    @Volatile private var heldCount = 0

    private val main = Handler(Looper.getMainLooper())
    private val worker by lazy { Handler(HandlerThread("speech").apply { start() }.looper) }
    private val backlog = AtomicInteger()
    @Volatile private var running = false
    @Volatile private var recording = false
    @Volatile private var tapAt = 0L
    @Volatile private var mic: Thread? = null

    // everything below is touched on the worker thread only
    private val bridge by lazy { System.loadLibrary("tinyasr"); JniNativeBridge() }
    private var models = 0L
    private var loaded = "" // model file in memory
    private var lang = "en"
    private var posted = ""
    private var session = 0L
    private val groups = ArrayList<List<Word>>()
    private var partial = emptyList<Word>()
    private var used = 0 // words already acted on as a command
    private var commandAt = 0L
    private var timed = false // this session's clock started with the recording

    private fun dir(c: Context) = File(c.filesDir, "models/tinyasr")

    private fun assets(c: Context, code: String) = listOfNotNull(packs(c)[code], VAD)

    fun ready(c: Context, code: String = language) = assets(c, code).let { list -> list.size == 2 && list.all { File(dir(c), it.name).length() == it.size } }

    /** Downloads one language's model once and checks it before use. */
    fun download(c: Context, code: String, progress: (Int) -> Unit, done: (String?) -> Unit) {
        val app = c.applicationContext
        val files = assets(app, code)
        Thread {
            val error = runCatching {
                val folder = dir(app).apply { mkdirs() }
                val total = files.sumOf { it.size }
                var got = 0L
                var shown = -1
                for (asset in files) {
                    val out = File(folder, asset.name)
                    if (out.length() == asset.size) { got += asset.size; continue }
                    val part = File(folder, "${asset.name}.part")
                    val digest = MessageDigest.getInstance("SHA-256")
                    val conn = URL("$BASE${asset.name}.gz").openConnection().apply { connectTimeout = 15_000; readTimeout = 30_000 }
                    GZIPInputStream(conn.getInputStream().buffered()).use { input ->
                        part.outputStream().use { file ->
                            val buf = ByteArray(1 shl 16)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                file.write(buf, 0, n)
                                digest.update(buf, 0, n)
                                got += n
                                val pct = (got * 100 / total).toInt()
                                if (pct != shown) { shown = pct; main.post { progress(pct) } }
                            }
                        }
                    }
                    check(digest.digest().joinToString("") { "%02x".format(it) } == asset.sha) { "The download was damaged, try again" }
                    check(part.renameTo(out)) { "Could not save the model" }
                }
            }.exceptionOrNull()
            main.post { done(error?.let { it.message ?: "Download failed" }) }
        }.start()
    }

    /** Call often from the screen: keeps the microphone and the recording state in step. */
    fun sync(c: Context, isRecording: Boolean) {
        if (!(commands || subtitles) || !ready(c)) { stop(c); return }
        val app = c.applicationContext
        main.removeCallbacks(unload)
        if (!running) {
            running = true
            worker.post { open(app) }
        }
        if (recording && !isRecording) worker.post { endRecording(app) }
        recording = isRecording
        // While recording, the recorder hands over its own audio. Otherwise (or with recording audio off) listen here.
        val fromRecorder = isRecording && SystemClock.elapsedRealtime() - tapAt < 1500L
        val saving = !isRecording && (app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).isPowerSaveMode
        if (fromRecorder || saving) mic = null else if (mic == null) startMic()
        if (saving) onVoice(false)
    }

    fun stop(c: Context) {
        if (!running) return
        running = false
        mic = null
        val app = c.applicationContext
        val wasRecording = recording
        recording = false
        line = ""
        worker.post {
            if (wasRecording) endRecording(app)
            if (session != 0L) bridge.nativeSessionFree(session)
            session = 0L
        }
        onText("")
        onVoice(false)
    }

    private val unload = Runnable { worker.post { free() } }

    private fun free() {
        if (models == 0L) return
        if (session != 0L) bridge.nativeSessionFree(session)
        session = 0L
        bridge.nativeFreeModels(models)
        models = 0L
    }

    /** Stops listening and gives the model's memory back, now or after [delayMs] without use. */
    fun release(c: Context, delayMs: Long = 0L) {
        stop(c)
        main.removeCallbacks(unload)
        main.postDelayed(unload, delayMs)
    }

    fun storedMb(c: Context) = ((dir(c).listFiles()?.sumOf { it.length() } ?: 0L) / 1_000_000L).toInt()

    fun delete(c: Context) {
        release(c)
        val folder = dir(c)
        worker.post { folder.listFiles()?.forEach { it.delete() } }
    }

    /** From the recorder's audio thread: 48 kHz, interleaved. */
    fun fromRecorder(pcm: ShortArray, count: Int, channels: Int) {
        if (!running) return
        tapAt = SystemClock.elapsedRealtime()
        mic = null
        worker.post { if (!timed) { newSession(); timed = true } }
        for (i in 0 until count / channels / 3) {
            var sum = 0
            for (k in 0 until 3) sum += pcm[(i * 3 + k) * channels]
            held[heldCount++] = sum / (3f * 32768f)
            if (heldCount == CHUNK) {
                feed(held)
                held = FloatArray(CHUNK)
                heldCount = 0
            }
        }
    }

    @SuppressLint("MissingPermission") // checked by the screen before speech is switched on
    private fun startMic() {
        val t = object : Thread("speech-mic") {
            override fun run() {
                val min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val rec = runCatching {
                    AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 12800))
                }.getOrNull() ?: return
                try {
                    rec.startRecording()
                    val buf = ShortArray(CHUNK)
                    var noise = 0.01f
                    var quiet = Int.MAX_VALUE // chunks since a voice was heard
                    var before: FloatArray? = null // kept so the first syllable isn't cut off
                    while (mic === this) {
                        val n = rec.read(buf, 0, buf.size)
                        if (n <= 0) break
                        var energy = 0f
                        val samples = FloatArray(n) { val v = buf[it] / 32768f; energy += v * v; v }
                        val level = kotlin.math.sqrt(energy / n)
                        noise = minOf(level, noise * 1.03f + 0.0002f) // follows the room's background level
                        val voice = level > maxOf(0.008f, noise * 2.5f)
                        val wasOpen = quiet < 5
                        quiet = if (voice) 0 else if (quiet == Int.MAX_VALUE) quiet else quiet + 1
                        val open = quiet < 5 // about 1.6 s after the last word, so the engine can finish it
                        if (open) {
                            if (!wasOpen) before?.let { feed(it) }
                            feed(samples)
                        }
                        if (open != wasOpen) main.post { onVoice(open) }
                        before = samples
                    }
                } catch (_: RuntimeException) {
                } finally {
                    rec.release()
                }
            }
        }
        heldCount = 0
        mic = t
        t.start()
    }

    private fun feed(samples: FloatArray) {
        if (backlog.get() > 30) return // a slow phone drops audio instead of falling further behind
        backlog.incrementAndGet()
        worker.post {
            backlog.decrementAndGet()
            if (session == 0L) return@post
            runCatching { read(bridge.nativeSessionPush(session, samples, 0, samples.size)) }
        }
    }

    private fun open(c: Context) {
        runCatching {
            lang = language
            val pack = packs(c).getValue(lang)
            if (models != 0L && loaded != pack.name) { // another language: swap the model
                if (session != 0L) bridge.nativeSessionFree(session)
                session = 0L
                bridge.nativeFreeModels(models)
                models = 0L
            }
            if (models == 0L) models = bridge.nativeLoadModels(File(dir(c), pack.name).path, File(dir(c), VAD.name).path, null, 1) // one core is enough for live speech and is kindest to the battery
            check(models != 0L)
            loaded = pack.name
            newSession()
        }.onFailure {
            main.post { commands = false; subtitles = false; onError("Speech recognition could not start on this phone") }
        }
    }

    private fun show(text: String) {
        if (text == posted) return // most chunks change nothing: skip the redraw
        posted = text
        line = text
        lineAt = SystemClock.elapsedRealtime()
        main.post { if (running && subtitles) onText(text) }
    }

    private fun newSession() {
        if (models == 0L) return
        if (session != 0L) bridge.nativeSessionFree(session)
        session = bridge.nativeSessionNew(models, lang, 1, true, null, null, null, emptyArray(), 1f)
        groups.clear()
        partial = emptyList()
        used = 0
        posted = ""
        line = ""
    }

    private fun words(a: JSONArray?) = List(a?.length() ?: 0) {
        val o = a!!.getJSONObject(it)
        Word(o.getString("text"), o.optDouble("start", 0.0).toFloat(), o.optDouble("end", 0.0).toFloat(), o.optBoolean("join"))
    }

    private fun read(json: String) {
        val events = JSONArray(json)
        if (events.length() == 0) return
        for (i in 0 until events.length()) {
            val e = events.getJSONObject(i)
            when (e.optString("type")) {
                "commit" -> { groups.add(words(e.optJSONArray("words"))); partial = emptyList() }
                "replace" -> { if (groups.isNotEmpty()) groups.removeAt(groups.size - 1); groups.add(words(e.optJSONArray("words"))) }
                "partial" -> partial = words(e.optJSONArray("open")) + words(e.optJSONArray("tail"))
            }
        }
        if (!timed) while (groups.size > 20) used = maxOf(0, used - groups.removeAt(0).size) // listening for hours must not pile up
        val all = groups.flatten() + partial
        if (commands && lang == "en") listenFor(all)
        if (subtitles) show(join(all.takeLast(14)))
    }

    private fun join(list: List<Word>) = buildString { list.forEach { if (isNotEmpty() && !it.join) append(' '); append(it.text) } }

    private fun listenFor(all: List<Word>) {
        used = minOf(used, all.size)
        val heard = join(all.drop(used).takeLast(5)).lowercase(Locale.US).replace(Regex("[^a-z ]"), "")
        val command = when {
            Regex("\\bstop (the )?(recording|video)\\b").containsMatchIn(heard) -> Command.STOP
            Regex("\\b(record (a )?video|start (the )?recording)\\b").containsMatchIn(heard) -> Command.RECORD
            Regex("\\btake (a |the )?(photo|picture)\\b").containsMatchIn(heard) -> Command.PHOTO
            else -> return
        }
        used = all.size
        val now = SystemClock.elapsedRealtime()
        if (now - commandAt < 2500L) return
        commandAt = now
        main.post { if (running) onCommand(command) }
    }

    private fun endRecording(c: Context) {
        val rest = heldCount
        if (rest > 0 && session != 0L) runCatching { read(bridge.nativeSessionPush(session, held, 0, rest)) }
        heldCount = 0
        if (session != 0L) runCatching { read(bridge.nativeSessionFinish(session)) }
        if (subtitles) runCatching { save(c, groups.flatten()) }.onFailure { main.post { onError("Subtitle file could not be saved") } }
        timed = false
        newSession()
    }

    /** Short cues: a new one after 7 words, 3 seconds or a pause. */
    private fun save(c: Context, words: List<Word>) {
        if (words.isEmpty()) return
        val cues = ArrayList<MutableList<Word>>()
        for (w in words) {
            val cue = cues.lastOrNull()
            if (cue == null || !w.join && (cue.size >= 7 || w.end - cue.first().start > 3f || w.start - cue.last().end > 0.8f)) cues.add(mutableListOf(w))
            else cue.add(w)
        }
        fun stamp(s: Float): String {
            val ms = (s * 1000).toLong().coerceAtLeast(0L)
            return String.format(Locale.US, "%02d:%02d:%02d,%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)
        }
        val text = cues.mapIndexed { i, q -> "${i + 1}\n${stamp(q.first().start)} --> ${stamp(q.last().end)}\n${join(q)}\n" }.joinToString("\n")
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "IrisCam_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}.srt")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/x-subrip")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/IrisCam")
        }
        val uri = c.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("no file")
        c.contentResolver.openOutputStream(uri)!!.use { it.write(text.toByteArray()) }
        main.post { onError("Subtitles saved to Downloads/IrisCam") }
    }
}
