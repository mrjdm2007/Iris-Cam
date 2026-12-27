package com.example.videocam

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.concurrent.LinkedBlockingQueue

/** One Bluetooth connection to another Iris Cam. Messages are [type][length][bytes]. */
class BtLink(private val source: InputStream, private val sink: OutputStream, private val socket: Closeable, val peer: String) {
    companion object {
        const val ROLE = 1; const val CONFIG = 2; const val FRAME = 3; const val ACK = 4; const val CMD = 5; const val STATE = 6; const val WANT_VIDEO = 7; const val WIFI = 8; const val HELLO = 9; const val AUDIO = 10; const val PAUSE = 11; const val BYE = 12; const val JPEG = 13; const val PING = 14; const val H264_CONFIG = 15; const val H264 = 16; const val CLIPS = 17; const val CLIP_GET = 18; const val CLIP_DATA = 19
        const val STREAM: Byte = 1
        const val MONITOR: Byte = 2
        @Volatile var pendingStream: BtLink? = null
    }

    @Volatile var alive = true
        private set
    @Volatile var onMessage: (Int, ByteArray) -> Unit = { _, _ -> }
    @Volatile var onClosed: () -> Unit = {}
    private val queue = LinkedBlockingQueue<Pair<Int, ByteArray>>()

    @Volatile var saidBye = false
        private set
    fun pending() = queue.size

    /** A deliberate goodbye, so the other side doesn't try to reconnect. */
    fun bye() {
        send(BYE)
        Thread { Thread.sleep(250); close() }.start()
    }

    fun start() {
        Thread {
            try {
                val input = DataInputStream(source.buffered())
                while (alive) {
                    val type = input.readUnsignedByte()
                    val n = input.readInt()
                    if (n < 0 || n > 4_000_000) break
                    val data = ByteArray(n)
                    input.readFully(data)
                    if (type == BYE) { saidBye = true; break }
                    onMessage(type, data)
                }
            } catch (_: Exception) {
            }
            close()
        }.start()
        Thread {
            try {
                val out = DataOutputStream(sink.buffered(16384))
                while (alive) {
                    val (type, data) = queue.poll(500, java.util.concurrent.TimeUnit.MILLISECONDS) ?: continue
                    out.writeByte(type); out.writeInt(data.size); out.write(data); out.flush()
                }
            } catch (_: Exception) {
                close()
            }
        }.start()
    }

    fun send(type: Int, data: ByteArray = ByteArray(0)) { if (alive) queue.offer(type to data) }

    @Synchronized
    fun close() {
        if (!alive) return
        alive = false
        runCatching { socket.close() }
        onClosed()
    }
}
