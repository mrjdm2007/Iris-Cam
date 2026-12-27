package com.example.videocam

import android.content.Context
import android.net.wifi.WifiManager
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface

/** Answers "iriscam.local" on the local network, so the monitor link stays the same when the IP changes. */
class MdnsName(context: Context, private val ip: InetAddress) {
    private val lock = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).createMulticastLock("iriscam")
    @Volatile private var socket: MulticastSocket? = null
    // the name "iriscam.local" as it appears on the wire
    private val name = byteArrayOf(7) + "iriscam".toByteArray() + byteArrayOf(5) + "local".toByteArray() + byteArrayOf(0)

    fun start() {
        Thread {
            runCatching {
                lock.acquire()
                val group = InetAddress.getByName("224.0.0.251")
                val s = MulticastSocket(null as java.net.SocketAddress?)
                s.reuseAddress = true
                s.bind(InetSocketAddress(5353))
                NetworkInterface.getByInetAddress(ip)?.let { s.networkInterface = it; s.joinGroup(InetSocketAddress(group, 5353), it) }
                socket = s
                val answer = answer()
                s.send(DatagramPacket(answer, answer.size, group, 5353))
                val buf = ByteArray(1500)
                while (!s.isClosed) {
                    val p = DatagramPacket(buf, buf.size)
                    s.receive(p)
                    // only questions (not other devices' answers) that mention our name
                    if (p.length > 12 && buf[2].toInt() and 0x80 == 0 && asksForUs(buf, p.length)) s.send(DatagramPacket(answer, answer.size, group, 5353))
                }
            }
        }.start()
    }

    private fun asksForUs(b: ByteArray, n: Int) = (12..n - name.size).any { at ->
        name.indices.all { b[at + it].toInt().toChar().lowercaseChar() == name[it].toInt().toChar() }
    }

    private fun answer() = byteArrayOf(0, 0, 0x84.toByte(), 0, 0, 0, 0, 1, 0, 0, 0, 0) + name +
        byteArrayOf(0, 1, 0x80.toByte(), 1, 0, 0, 0, 120, 0, 4) + ip.address

    fun stop() {
        runCatching { socket?.close() }
        runCatching { if (lock.isHeld) lock.release() }
    }

    companion object { const val HOST = "iriscam.local" }
}
