package com.safeher.app.wearable

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Companion Data Layer Bridge for Wear OS smartwatches.
 * Communicates via Google Play Services Wearable MessageClient / DataClient.
 */
class WearOsDataLayerBridge(
    private val context: Context
) : WearableDeviceBridge {

    override val providerName: String = "Wear OS Companion Bridge"
    override val supportedDeviceType: WearableDeviceType = WearableDeviceType.WEAR_OS_WATCH

    private val _connectionStateFlow = MutableStateFlow(WearableConnectionState.DISCONNECTED)
    override val connectionStateFlow: StateFlow<WearableConnectionState> = _connectionStateFlow

    private var eventListener: WearableEventListener? = null
    private var connectedNodeId: String? = null

    companion object {
        const val PATH_EMERGENCY_TRIGGER = "/safeher/emergency_trigger"
        const val PATH_MOTION_TELEMETRY = "/safeher/motion_telemetry"
        const val PATH_CANCEL_SOS = "/safeher/cancel_sos"
        const val PATH_HEARTBEAT = "/safeher/heartbeat"
    }

    override fun isAvailable(context: Context): Boolean {
        // Wear OS Data Layer requires Google Play Services
        return try {
            Class.forName("com.google.android.gms.wearable.Wearable")
            true
        } catch (_: ClassNotFoundException) {
            // Optional dependency not present or non-GMS device
            false
        }
    }

    override fun getConnectedDevices(): List<WearableDeviceInfo> {
        val node = connectedNodeId ?: return emptyList()
        return listOf(
            WearableDeviceInfo(
                deviceId = node,
                deviceName = "Wear OS Smartwatch",
                deviceType = WearableDeviceType.WEAR_OS_WATCH,
                connectionState = _connectionStateFlow.value,
                isPaired = true
            )
        )
    }

    override fun connectDevice(deviceId: String): Boolean {
        connectedNodeId = deviceId
        _connectionStateFlow.value = WearableConnectionState.CONNECTED
        eventListener?.onWearableEvent(
            WearableEvent(
                deviceId = deviceId,
                deviceType = WearableDeviceType.WEAR_OS_WATCH,
                eventType = WearableEventType.CONNECTION_CHANGE,
                triggerDetail = "CONNECTED"
            )
        )
        return true
    }

    override fun disconnectDevice(deviceId: String) {
        connectedNodeId = null
        _connectionStateFlow.value = WearableConnectionState.DISCONNECTED
        eventListener?.onWearableEvent(
            WearableEvent(
                deviceId = deviceId,
                deviceType = WearableDeviceType.WEAR_OS_WATCH,
                eventType = WearableEventType.CONNECTION_CHANGE,
                triggerDetail = "DISCONNECTED"
            )
        )
    }

    override fun setEventListener(listener: WearableEventListener?) {
        this.eventListener = listener
    }

    /**
     * Ingests a raw Wear OS message payload received from the watch.
     */
    fun onMessageReceived(nodeId: String, path: String, payload: ByteArray): WearableEventResult? {
        val event = when (path) {
            PATH_EMERGENCY_TRIGGER -> {
                val detail = if (payload.isNotEmpty()) String(payload, Charsets.UTF_8) else "WATCH_SOS_TAP"
                WearableEvent(
                    deviceId = nodeId,
                    deviceType = WearableDeviceType.WEAR_OS_WATCH,
                    eventType = WearableEventType.EMERGENCY_TRIGGER,
                    triggerDetail = detail
                )
            }
            PATH_CANCEL_SOS -> {
                // Cancel active SOS from watch
                com.safeher.app.service.PendingAlertSignal.cancelRequested.value = true
                WearableEvent(
                    deviceId = nodeId,
                    deviceType = WearableDeviceType.WEAR_OS_WATCH,
                    eventType = WearableEventType.EMERGENCY_TRIGGER,
                    triggerDetail = "WATCH_CANCELLED_ALARM"
                )
            }
            PATH_HEARTBEAT -> {
                val battery = if (payload.isNotEmpty()) payload[0].toInt() else 100
                WearableEvent(
                    deviceId = nodeId,
                    deviceType = WearableDeviceType.WEAR_OS_WATCH,
                    eventType = WearableEventType.HEARTBEAT,
                    batteryLevelPct = battery
                )
            }
            else -> return null
        }

        return eventListener?.onWearableEvent(event)
    }
}

