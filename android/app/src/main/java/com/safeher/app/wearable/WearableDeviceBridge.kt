package com.safeher.app.wearable

import android.content.Context
import kotlinx.coroutines.flow.StateFlow

/**
 * Common callback interface for receiving validated wearable events.
 */
fun interface WearableEventListener {
    fun onWearableEvent(event: WearableEvent): WearableEventResult
}

/**
 * Common hardware/transport abstraction for optional wearable integration.
 * Enables modular support for Wear OS Data Layer, Bluetooth LE GATT,
 * and Simulated test providers without coupling to specific hardware.
 */
interface WearableDeviceBridge {
    val providerName: String
    val supportedDeviceType: WearableDeviceType

    /** Checks whether the required transport (e.g. Bluetooth, Wear OS API) is supported and permitted. */
    fun isAvailable(context: Context): Boolean

    /** Returns currently known/connected devices for this bridge. */
    fun getConnectedDevices(): List<WearableDeviceInfo>

    /** Initiates connection to a specific wearable device ID. */
    fun connectDevice(deviceId: String): Boolean

    /** Disconnects the specified device. */
    fun disconnectDevice(deviceId: String)

    /** Registers the event listener for incoming raw wearable signals. */
    fun setEventListener(listener: WearableEventListener?)

    /** StateFlow observing connection lifecycle for reactive UI. */
    val connectionStateFlow: StateFlow<WearableConnectionState>
}

