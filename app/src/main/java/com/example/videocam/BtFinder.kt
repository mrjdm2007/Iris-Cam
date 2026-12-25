package com.example.videocam

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.util.UUID

/** Makes this phone visible to other Iris Cams and finds them. All callbacks arrive on the main thread. */
@SuppressLint("MissingPermission")
class BtFinder(
    private val ctx: Context,
    private val onPeer: (Peer) -> Unit,
    private val onIncoming: (BluetoothSocket) -> Unit,
    private val onError: (String) -> Unit
) {
    class Peer(val device: BluetoothDevice, val psm: Int, val id: String, val name: String)

    companion object {
        private val SERVICE = ParcelUuid(UUID.fromString("7b1e6c52-3f0a-4d8e-9a57-1c4f2e8b9d10"))
        fun myId(ctx: Context): String {
            val p = ctx.getSharedPreferences("bt_link", 0)
            return p.getString("id", null) ?: UUID.randomUUID().toString().take(4).also { p.edit().putString("id", it).apply() }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter
    private var server: BluetoothServerSocket? = null
    var running = false
        private set

    private val advertising = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) = onError("This phone can't be made visible (error $errorCode).")
    }

    private val scanning = object : ScanCallback() {
        override fun onScanResult(type: Int, result: ScanResult) {
            val d = result.scanRecord?.getManufacturerSpecificData(0xFFFF) ?: return
            if (d.size < 6) return
            val psm = ((d[0].toInt() and 255) shl 8) or (d[1].toInt() and 255)
            onPeer(Peer(result.device, psm, String(d, 2, 4), String(d, 6, d.size - 6).ifBlank { "Iris Cam phone" }))
        }

        override fun onScanFailed(errorCode: Int) = onError("Search failed (error $errorCode).")
    }

    fun start(): Boolean {
        if (running) return true
        return try {
            val a = adapter?.takeIf { it.isEnabled } ?: throw IllegalStateException("Bluetooth is off.")
            val advertiser = a.bluetoothLeAdvertiser ?: throw IllegalStateException("This phone can't advertise over Bluetooth LE.")
            val s = a.listenUsingInsecureL2capChannel().also { server = it }
            running = true
            Thread {
                while (true) {
                    val sock = runCatching { s.accept() }.getOrNull() ?: break
                    main.post { onIncoming(sock) }
                }
            }.start()
            var name = Build.MODEL
            while (name.toByteArray().size > 16) name = name.dropLast(1)
            val data = byteArrayOf((s.psm shr 8).toByte(), s.psm.toByte()) + myId(ctx).toByteArray() + name.toByteArray()
            advertiser.startAdvertising(
                AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY).setConnectable(true).setTimeout(0).build(),
                AdvertiseData.Builder().addServiceUuid(SERVICE).build(),
                AdvertiseData.Builder().addManufacturerData(0xFFFF, data).build(), advertising
            )
            a.bluetoothLeScanner.startScan(
                listOf(ScanFilter.Builder().setServiceUuid(SERVICE).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), scanning
            )
            true
        } catch (e: Exception) {
            stop()
            onError(e.message ?: "Couldn't start the search.")
            false
        }
    }

    fun stop() {
        running = false
        runCatching { adapter?.bluetoothLeScanner?.stopScan(scanning) }
        runCatching { adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertising) }
        runCatching { server?.close() }
        server = null
    }

    fun connect(peer: Peer, done: (BluetoothSocket?) -> Unit) {
        Thread {
            var sock: BluetoothSocket? = null
            try {
                sock = peer.device.createInsecureL2capChannel(peer.psm)
                sock.connect()
            } catch (_: Exception) {
                runCatching { sock?.close() }
                sock = null
            }
            val result = sock
            main.post { done(result) }
        }.start()
    }
}
