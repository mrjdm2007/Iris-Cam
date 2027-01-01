package com.example.videocam

import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.InetAddress
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Small web server for the Wi-Fi monitor. Serves the monitor page, a live MJPEG picture, live audio (WebSocket)
 * and a few remote-control commands. Everything needs the PIN.
 */
class MonitorServer(private val host: Host, val pin: String, private val tls: javax.net.ssl.SSLContext, private val seats: Int) {
    private val viewers = HashMap<String, Long>()

    @Synchronized
    private fun seat(who: String): Boolean {
        val now = System.currentTimeMillis()
        viewers.values.removeAll { now - it > 6000 }
        if (who !in viewers && viewers.size >= seats) return false
        viewers[who] = now
        return true
    }

    @Volatile var h264: WebH264? = null

    interface Host {
        fun page(): ByteArray
        fun asset(name: String): ByteArray?
        fun stateJson(): String
        fun clips(): ByteArray
        fun clip(id: Long): Pair<Long, InputStream>?
        fun command(name: String, arg: String): String
        fun clientsChanged(video: Int, audio: Int)
    }

    companion object {
        const val PORT = 8080
        const val SHORT_PORT = 8081
    }

    private var ss: ServerSocket? = null
    private var short: ServerSocket? = null
    @Volatile
    private var pool = Executors.newCachedThreadPool()
    private val frameLock = Object()

    @Volatile
    private var frame: ByteArray? = null

    @Volatile
    private var frameId = 0L

    @Volatile
    private var running = false

    private val videoCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val audioClients = CopyOnWriteArrayList<WsClient>()

    val videoClients: Int get() = videoCount.get()
    val audioClientCount: Int get() = audioClients.size
    var port = PORT
        private set

    @Synchronized
    fun start(bindAddress: InetAddress): Boolean {
        if (running) return true
        // stop() shuts the executor down; recreate it so the monitor can be started again
        // after the user leaves and re-enters the monitor panel.
        if (pool.isShutdown || pool.isTerminated) pool = Executors.newCachedThreadPool()
        val executor = pool
        // Always port 8080 so the link never changes. A just-closed socket can linger for a moment, so allow address
        // reuse and retry a few times before giving up.
        for (attempt in 0 until 4) {
            try {
                val sock = tls.serverSocketFactory.createServerSocket() as javax.net.ssl.SSLServerSocket
                sock.enabledProtocols = arrayOf("TLSv1.2") // the keystore key is reliable with this on all phones
                sock.reuseAddress = true
                sock.bind(java.net.InetSocketAddress(bindAddress, PORT), 50)
                ss = sock
                port = PORT
                break
            } catch (_: Exception) {
                if (attempt < 3) try {
                    Thread.sleep(150)
                } catch (_: InterruptedException) {
                }
            }
        }
        val s = ss ?: return false
        running = true
        // plain-HTTP helper: typing "ip:8081" on a laptop lands on the secure page
        runCatching {
            val plain = ServerSocket()
            plain.reuseAddress = true
            plain.bind(java.net.InetSocketAddress(bindAddress, SHORT_PORT), 8)
            short = plain
            Thread {
                while (running) runCatching {
                    plain.accept().use { c ->
                        c.soTimeout = 2000
                        val input = c.getInputStream().bufferedReader()
                        input.readLine()
                        var host = ""
                        while (true) {
                            val line = input.readLine() ?: break
                            if (line.isEmpty()) break
                            if (line.startsWith("Host:", true)) host = line.substring(5).trim().substringBefore(':')
                        }
                        if (host.isEmpty()) host = c.localAddress.hostAddress ?: ""
                        c.getOutputStream().write("HTTP/1.1 302 Found\r\nLocation: https://$host:$port/\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    }
                }
            }.start()
        }
        executor.execute {
            while (running) {
                try {
                    val c = s.accept()
                    executor.execute { handle(c) }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }
        return true
    }

    @Synchronized
    fun stop() {
        running = false
        h264?.close()
        try {
            ss?.close()
            runCatching { short?.close() }
        } catch (_: Exception) {
        }
        ss = null
        synchronized(frameLock) { frameLock.notifyAll() }
        audioClients.forEach { it.close() }
        audioClients.clear()
        pool.shutdownNow()
    }

    fun pushFrame(jpeg: ByteArray) {
        frame = jpeg
        synchronized(frameLock) {
            frameId++
            frameLock.notifyAll()
        }
    }

    fun pushAudio(buf: ByteArray, n: Int) {
        if (audioClients.isEmpty()) return
        val data = Adpcm.encode(buf, n) // 24 kHz, a quarter of a byte per sample
        for (c in audioClients) c.send(data)
    }

    // ---------------- request handling ----------------

    private class Request(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>)

    private fun readRequest(input: InputStream): Request? {
        val sb = StringBuilder()
        var count = 0
        while (count < 8192) {
            val b = input.read()
            if (b < 0) return null
            sb.append(b.toChar())
            count++
            val n = sb.length
            if (n >= 4 && sb[n - 1] == '\n' && sb[n - 2] == '\r' && sb[n - 3] == '\n' && sb[n - 4] == '\r') break
        }
        val lines = sb.toString().split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val parts = lines[0].split(" ")
        if (parts.size < 2) return null
        val full = parts[1]
        val qi = full.indexOf('?')
        val path = if (qi >= 0) full.substring(0, qi) else full
        val query = HashMap<String, String>()
        if (qi >= 0) {
            for (kv in full.substring(qi + 1).split("&")) {
                val e = kv.indexOf('=')
                if (e > 0) query[kv.substring(0, e)] = try {
                    URLDecoder.decode(kv.substring(e + 1), "UTF-8")
                } catch (_: Exception) {
                    kv.substring(e + 1)
                }
            }
        }
        val headers = HashMap<String, String>()
        for (l in lines.drop(1)) {
            val i = l.indexOf(':')
            if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        return Request(parts[0], path, query, headers)
    }

    private fun respond(out: OutputStream, code: Int, type: String, body: ByteArray, keep: Boolean = false, gzip: Boolean = false) {
        val head = "HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\nContent-Type: $type\r\n" +
            "Content-Length: ${body.size}\r\nCache-Control: no-store\r\n${if (gzip) "Content-Encoding: gzip\r\n" else ""}Connection: ${if (keep) "keep-alive" else "close"}\r\n\r\n"
        out.write(head.toByteArray())
        out.write(body)
        out.flush()
    }

    private class Guesses { var wrong = 0; var last = ""; var lockedUntil = 0L }
    private val guesses = HashMap<String, Guesses>()

    /** 200 to let in, 401 for a wrong PIN, 429 after five wrong guesses from the same device. */
    @Synchronized
    fun admit(given: String, who: String = ""): Int {
        val now = System.currentTimeMillis()
        val g = guesses.getOrPut(who) { Guesses() }
        if (now < g.lockedUntil) return 429
        if (given == pin) { g.wrong = 0; return 200 }
        if (given.isNotEmpty() && given != g.last) {
            g.last = given
            if (++g.wrong >= 5) { g.wrong = 0; g.lockedUntil = now + 60_000; return 429 }
        }
        return 401
    }

    @Volatile private var lastZip: Pair<ByteArray, ByteArray>? = null // page and its compressed form

    private fun zipped(page: ByteArray): ByteArray {
        lastZip?.let { if (it.first.contentEquals(page)) return it.second }
        val out = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(out).use { it.write(page) }
        return out.toByteArray().also { lastZip = page to it }
    }

    private fun handle(sock: Socket) {
        try {
            sock.tcpNoDelay = true
            sock.soTimeout = 15000
            val input = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()
            var req = readRequest(input) ?: return
            // status and commands share one connection, so an action costs no new https handshake
            while (req.path == "/state" || req.path == "/cmd") {
                val code = admit(req.query["pin"] ?: "", sock.inetAddress.hostAddress ?: "")
                if (code != 200) { respond(out, code, "text/plain", "PIN needed".toByteArray()); return }
                if (!seat(sock.inetAddress.hostAddress ?: "")) { respond(out, 403, "text/plain", "Monitor seats are full".toByteArray()); return }
                if (req.path == "/state") respond(out, 200, "application/json", host.stateJson().toByteArray(), keep = true)
                else respond(out, 200, "text/plain", host.command(req.query["c"] ?: "", req.query["a"] ?: "").toByteArray(), keep = true)
                req = readRequest(input) ?: return
            }
            if (req.path != "/" && req.path != "/index.html" && req.path != "/lighting") {
                val code = admit(req.query["pin"] ?: "", sock.inetAddress.hostAddress ?: "")
                if (code != 200) { respond(out, code, "text/plain", "PIN needed".toByteArray()); return }
                if (!seat(sock.inetAddress.hostAddress ?: "")) { respond(out, 403, "text/plain", "Monitor seats are full".toByteArray()); return }
            }
            when (req.path) {
                "/", "/index.html" -> {
                    val zip = req.headers["accept-encoding"]?.contains("gzip") == true
                    val page = Themes.web(host.page())
                    val body = if (!zip) page else zipped(page)
                    respond(out, 200, "text/html; charset=utf-8", body, gzip = zip)
                }
                "/lighting" -> {
                    val name = "lighting/" + (req.query["f"] ?: "")
                    val data = host.asset(name)
                    if (data != null) respond(out, 200, "image/jpeg", data) else respond(out, 404, "text/plain", "Not found".toByteArray())
                }
                "/state" -> respond(out, 200, "application/json", host.stateJson().toByteArray())
                "/cmd" -> {
                    val r = host.command(req.query["c"] ?: "", req.query["a"] ?: "")
                    respond(out, 200, "text/plain", r.toByteArray())
                }
                "/stream" -> {
                    sock.soTimeout = 0
                    sock.sendBufferSize = 128 * 1024 // a small send queue keeps the picture current
                    streamVideo(out)
                }
                "/h264" -> {
                    sock.soTimeout = 0
                    req.headers["sec-websocket-key"]?.let { h264?.serve(sock, it, out) }
                }
                "/clips" -> respond(out, 200, "application/json", host.clips())
                "/clip" -> {
                    sock.soTimeout = 0
                    sendClip(req, out)
                }
                "/events" -> {
                    sock.soTimeout = 0
                    req.headers["sec-websocket-key"]?.let { events(sock, it, out) }
                }
                "/ws" -> {
                    sock.soTimeout = 0
                    websocket(sock, req, out)
                }
                else -> respond(out, 404, "text/plain", "Not found".toByteArray())
            }
        } catch (_: Exception) {
        } finally {
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun streamVideo(out: OutputStream) {
        videoCount.incrementAndGet()
        host.clientsChanged(videoCount.get(), audioClients.size)
        try {
            out.write(
                ("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=frm\r\n" +
                    "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray()
            )
            var last = -1L
            while (running) {
                var f: ByteArray? = null
                synchronized(frameLock) {
                    if (frameId == last) frameLock.wait(1000)
                    if (frameId != last) {
                        f = frame
                        last = frameId
                    }
                }
                val data = f ?: continue
                out.write(("--frm\r\nContent-Type: image/jpeg\r\nContent-Length: ${data.size}\r\n\r\n").toByteArray())
                out.write(data)
                out.write("\r\n".toByteArray())
                out.flush()
            }
        } catch (_: Exception) {
        } finally {
            videoCount.decrementAndGet()
            host.clientsChanged(videoCount.get(), audioClients.size)
        }
    }

    private class WsClient(val sock: Socket, val out: OutputStream) {
        @Volatile
        var alive = true
        private val q = java.util.concurrent.LinkedBlockingQueue<ByteArray>(40)

        fun send(d: ByteArray) {
            if (!alive) return
            if (!q.offer(d)) {
                q.poll()
                q.offer(d)
            }
        }

        fun pump() {
            try {
                while (alive) {
                    val d = q.poll(1, java.util.concurrent.TimeUnit.SECONDS) ?: continue
                    val head = if (d.size < 126) byteArrayOf(0x82.toByte(), d.size.toByte())
                    else byteArrayOf(0x82.toByte(), 126, (d.size shr 8).toByte(), (d.size and 0xFF).toByte())
                    out.write(head)
                    out.write(d)
                    out.flush()
                }
            } catch (_: Exception) {
            }
            alive = false
        }

        fun close() {
            alive = false
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }
    }

    /** Sends a clip, or the part of it the video player asks for. */
    private fun sendClip(req: Request, out: OutputStream) {
        val (size, input) = req.query["id"]?.toLongOrNull()?.let { host.clip(it) } ?: return respond(out, 404, "text/plain", "Not found".toByteArray())
        input.use {
            val range = req.headers["range"]?.removePrefix("bytes=")?.split('-')
            val start = (range?.getOrNull(0)?.toLongOrNull() ?: 0L).coerceIn(0L, maxOf(0L, size - 1))
            val end = (range?.getOrNull(1)?.toLongOrNull() ?: (size - 1)).coerceIn(start, maxOf(start, size - 1))
            var skip = start
            while (skip > 0) { val n = it.skip(skip); if (n <= 0) return; skip -= n }
            val status = if (range == null) "200 OK" else "206 Partial Content\r\nContent-Range: bytes $start-$end/$size"
            out.write("HTTP/1.1 $status\r\nContent-Type: video/mp4\r\nAccept-Ranges: bytes\r\nContent-Length: ${end - start + 1}\r\nConnection: close\r\n\r\n".toByteArray())
            var left = end - start + 1
            val buf = ByteArray(64 * 1024)
            while (left > 0 && running) {
                val n = it.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                if (n < 0) break
                out.write(buf, 0, n)
                left -= n
            }
            out.flush()
        }
    }

    /** Pushes the camera state to one browser, so it doesn't have to keep asking. */
    private fun events(sock: Socket, key: String, out: OutputStream) {
        val acc = android.util.Base64.encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()), android.util.Base64.NO_WRAP)
        out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $acc\r\n\r\n".toByteArray())
        val data = java.io.DataOutputStream(out.buffered())
        while (running && seat(sock.inetAddress.hostAddress ?: "")) {
            val body = host.stateJson().toByteArray()
            data.write(0x81)
            if (body.size < 126) data.write(body.size)
            else if (body.size < 65536) { data.write(126); data.writeShort(body.size) }
            else { data.write(127); data.writeLong(body.size.toLong()) }
            data.write(body)
            data.flush()
            Thread.sleep(350)
        }
    }

    private fun websocket(sock: Socket, req: Request, out: OutputStream) {
        val key = req.headers["sec-websocket-key"] ?: return
        val sha = MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
        val acc = android.util.Base64.encodeToString(sha, android.util.Base64.NO_WRAP)
        out.write(
            ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $acc\r\n\r\n").toByteArray()
        )
        out.flush()
        val c = WsClient(sock, out)
        audioClients.add(c)
        host.clientsChanged(videoCount.get(), audioClients.size)
        try {
            c.pump()
        } finally {
            audioClients.remove(c)
            host.clientsChanged(videoCount.get(), audioClients.size)
        }
    }
}
