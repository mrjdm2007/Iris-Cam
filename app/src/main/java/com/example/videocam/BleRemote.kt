package com.example.videocam

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.ParcelUuid
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Camera controls from the browser over Bluetooth LE. The browser writes "pin\n1234" once,
 * then one "command\nvalue" per action. Picture and sound stay on Wi-Fi.
 */
@SuppressLint("MissingPermission")
class BleRemote(private val context: Context, private val admit: (String) -> Int, private val command: (String, String) -> Unit) {
    private var server: BluetoothGattServer? = null
    private val allowed = ConcurrentHashMap.newKeySet<String>()
    private val advertising = object : AdvertiseCallback() {}

    fun start(): Boolean = runCatching {
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = manager.adapter ?: return false
        if (!adapter.isEnabled) return false
        val s = manager.openGattServer(context, object : BluetoothGattServerCallback() {
            override fun onConnectionStateChange(device: BluetoothDevice, status: Int, state: Int) {
                if (state == BluetoothProfile.STATE_DISCONNECTED) allowed.remove(device.address)
            }

            override fun onCharacteristicWriteRequest(device: BluetoothDevice, id: Int, c: BluetoothGattCharacteristic,
                                                      prepared: Boolean, reply: Boolean, offset: Int, value: ByteArray?) {
                var ok = false
                if (!prepared && offset == 0 && value != null) {
                    val parts = String(value).split('\n', limit = 2)
                    val name = parts[0]
                    val arg = parts.getOrElse(1) { "" }
                    if (name == "pin") {
                        ok = admit(arg) == 200
                        if (ok) allowed.add(device.address)
                    } else if (device.address in allowed) {
                        ok = true
                        command(name, arg)
                    }
                }
                if (reply) server?.sendResponse(device, id, if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_FAILURE, 0, null)
            }
        }) ?: return false
        server = s
        val service = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        service.addCharacteristic(BluetoothGattCharacteristic(CONTROL,
            BluetoothGattCharacteristic.PROPERTY_WRITE, BluetoothGattCharacteristic.PERMISSION_WRITE))
        s.addService(service)
        adapter.bluetoothLeAdvertiser?.startAdvertising(
            AdvertiseSettings.Builder().setConnectable(true).setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY).build(),
            AdvertiseData.Builder().addServiceUuid(ParcelUuid(SERVICE)).build(),
            AdvertiseData.Builder().setIncludeDeviceName(true).build(), advertising)
        true
    }.getOrDefault(false)

    fun stop() {
        runCatching { (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertising) }
        runCatching { server?.close() }
        server = null
        allowed.clear()
    }

    companion object {
        val SERVICE: UUID = UUID.fromString("7a1e0001-52c4-4f0b-9a57-1c15ca300001")
        val CONTROL: UUID = UUID.fromString("7a1e0002-52c4-4f0b-9a57-1c15ca300001")
    }
}
