package com.safeher.app.wearable

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

/**
 * Bluetooth Low Energy (BLE) GATT Bridge for optional panic buttons,
 * smart bands, and wearable rings.
 */
class BleWearableAdapter(
    private val context: Context
) : WearableDeviceBridge {

    override val providerName: String = "Bluetooth Low Energy (GATT) Bridge"
    override val supportedDeviceType: WearableDeviceType = WearableDeviceType.BLE_PANIC_BUTTON

    private val _connectionStateFlow = MutableStateFlow(WearableConnectionState.DISCONNECTED)
    override val connectionStateFlow: StateFlow<WearableConnectionState> = _connectionStateFlow

    private var eventListener: WearableEventListener? = null
    private var activeGatt: BluetoothGatt? = null
    private var connectedDeviceInfo: WearableDeviceInfo? = null

    companion object {
        // Standard Bluetooth GATT Services
        val SERVICE_IMMEDIATE_ALERT: UUID = UUID.fromString("00001802-0000-1000-8000-00805f9b34fb")
        val SERVICE_BATTERY: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        val SERVICE_HEART_RATE: UUID = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")

        // SafeHer Custom SOS Panic Service & Characteristic
        val SERVICE_SAFEHER_SOS: UUID = UUID.fromString("0000fea0-0000-1000-8000-00805f9b34fb")
        val CHAR_SOS_TRIGGER: UUID = UUID.fromString("0000fea1-0000-1000-8000-00805f9b34fb")
    }

    override fun isAvailable(context: Context): Boolean {
        // 1. Check feature support
        val hasBle = context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
        if (!hasBle) return false

        // 2. Check permission
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val hasPerm = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasPerm) return false
        }

        // 3. Check adapter enabled
        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        return adapter != null && adapter.isEnabled
    }

    override fun getConnectedDevices(): List<WearableDeviceInfo> {
        return listOfNotNull(connectedDeviceInfo)
    }

    override fun connectDevice(deviceId: String): Boolean {
        if (!isAvailable(context)) {
            _connectionStateFlow.value = WearableConnectionState.DISCONNECTED
            return false
        }

        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter ?: return false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return false
        }

        return try {
            val device = adapter.getRemoteDevice(deviceId)
            _connectionStateFlow.value = WearableConnectionState.CONNECTING
            activeGatt = device.connectGatt(context, false, gattCallback)
            true
        } catch (e: Exception) {
            _connectionStateFlow.value = WearableConnectionState.DISCONNECTED
            false
        }
    }

    override fun disconnectDevice(deviceId: String) {
        try {
            activeGatt?.disconnect()
            activeGatt?.close()
        } catch (_: Exception) {
        } finally {
            activeGatt = null
            connectedDeviceInfo = null
            _connectionStateFlow.value = WearableConnectionState.DISCONNECTED
        }
    }

    override fun setEventListener(listener: WearableEventListener?) {
        this.eventListener = listener
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            val deviceAddress = gatt.device.address
            val deviceName = try {
                gatt.device.name ?: "BLE Panic Wearable"
            } catch (_: SecurityException) {
                "BLE Panic Wearable"
            }

            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    val info = WearableDeviceInfo(
                        deviceId = deviceAddress,
                        deviceName = deviceName,
                        deviceType = WearableDeviceType.BLE_PANIC_BUTTON,
                        connectionState = WearableConnectionState.CONNECTED,
                        isPaired = true
                    )
                    connectedDeviceInfo = info
                    _connectionStateFlow.value = WearableConnectionState.CONNECTED
                    eventListener?.onWearableEvent(
                        WearableEvent(
                            deviceId = deviceAddress,
                            deviceType = WearableDeviceType.BLE_PANIC_BUTTON,
                            eventType = WearableEventType.CONNECTION_CHANGE,
                            triggerDetail = "CONNECTED",
                            metadata = mapOf("deviceName" to deviceName)
                        )
                    )
                    // Discover services to listen for SOS button notifications
                    try {
                        gatt.discoverServices()
                    } catch (_: SecurityException) {}
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    connectedDeviceInfo = null
                    val wasConnected = _connectionStateFlow.value == WearableConnectionState.CONNECTED
                    val state = if (wasConnected) WearableConnectionState.LINK_LOST else WearableConnectionState.DISCONNECTED
                    _connectionStateFlow.value = state
                    eventListener?.onWearableEvent(
                        WearableEvent(
                            deviceId = deviceAddress,
                            deviceType = WearableDeviceType.BLE_PANIC_BUTTON,
                            eventType = WearableEventType.CONNECTION_CHANGE,
                            triggerDetail = if (wasConnected) "LINK_LOST" else "DISCONNECTED"
                        )
                    )
                }
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            val deviceAddress = gatt.device.address
            val uuid = characteristic.uuid
            val data = characteristic.value ?: return

            // Handle SafeHer SOS panic button trigger
            if (uuid == CHAR_SOS_TRIGGER && data.isNotEmpty()) {
                val actionCode = data[0].toInt()
                val triggerName = when (actionCode) {
                    0x01 -> "BUTTON_SINGLE_PRESS"
                    0x02 -> "BUTTON_DOUBLE_PRESS"
                    0x03 -> "BUTTON_LONG_PRESS"
                    else -> "PANIC_TAP"
                }

                eventListener?.onWearableEvent(
                    WearableEvent(
                        deviceId = deviceAddress,
                        deviceType = WearableDeviceType.BLE_PANIC_BUTTON,
                        eventType = WearableEventType.EMERGENCY_TRIGGER,
                        triggerDetail = triggerName
                    )
                )
            }
        }
    }
}

