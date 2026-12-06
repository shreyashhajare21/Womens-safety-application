package com.safeher.app.wearable

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Software-simulated wearable bridge for reproducible testing, development,
 * and demonstration without requiring physical wearable hardware.
 */
class SimulatedWearableBridge(
    override val providerName: String = "Simulated Wearable Provider",
    override val supportedDeviceType: WearableDeviceType = WearableDeviceType.SIMULATED_WEARABLE
) : WearableDeviceBridge {

    private val _connectionStateFlow = MutableStateFlow(WearableConnectionState.DISCONNECTED)
    override val connectionStateFlow: StateFlow<WearableConnectionState> = _connectionStateFlow

    private var eventListener: WearableEventListener? = null
    private val connectedDevices = mutableMapOf<String, WearableDeviceInfo>()

    override fun isAvailable(context: Context): Boolean = true

    override fun getConnectedDevices(): List<WearableDeviceInfo> {
        return connectedDevices.values.toList()
    }

    override fun connectDevice(deviceId: String): Boolean {
        _connectionStateFlow.value = WearableConnectionState.CONNECTED
        val info = WearableDeviceInfo(
            deviceId = deviceId,
            deviceName = "Simulated SafeHer Smartwatch",
            deviceType = supportedDeviceType,
            connectionState = WearableConnectionState.CONNECTED,
            batteryLevelPct = 95,
            signalRssi = -55,
            isPaired = true
        )
        connectedDevices[deviceId] = info
        eventListener?.onWearableEvent(
            WearableEvent(
                deviceId = deviceId,
                deviceType = supportedDeviceType,
                eventType = WearableEventType.CONNECTION_CHANGE,
                triggerDetail = "CONNECTED",
                metadata = mapOf("deviceName" to info.deviceName)
            )
        )
        return true
    }

    override fun disconnectDevice(deviceId: String) {
        connectedDevices.remove(deviceId)
        _connectionStateFlow.value = WearableConnectionState.DISCONNECTED
        eventListener?.onWearableEvent(
            WearableEvent(
                deviceId = deviceId,
                deviceType = supportedDeviceType,
                eventType = WearableEventType.CONNECTION_CHANGE,
                triggerDetail = "DISCONNECTED"
            )
        )
    }

    fun simulateLinkLoss(deviceId: String) {
        val dev = connectedDevices[deviceId]
        if (dev != null) {
            connectedDevices[deviceId] = dev.copy(connectionState = WearableConnectionState.LINK_LOST)
        }
        _connectionStateFlow.value = WearableConnectionState.LINK_LOST
        eventListener?.onWearableEvent(
            WearableEvent(
                deviceId = deviceId,
                deviceType = supportedDeviceType,
                eventType = WearableEventType.CONNECTION_CHANGE,
                triggerDetail = "LINK_LOST"
            )
        )
    }

    override fun setEventListener(listener: WearableEventListener?) {
        this.eventListener = listener
    }

    /**
     * Inject a simulated wearable event for testing.
     */
    fun emitEvent(event: WearableEvent): WearableEventResult? {
        return eventListener?.onWearableEvent(event)
    }
}

