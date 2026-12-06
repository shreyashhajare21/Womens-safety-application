package com.safeher.app.wearable

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

class WearableEventProcessorTest {

    private lateinit var processor: WearableEventProcessor
    private lateinit var simulatedBridge: SimulatedWearableBridge

    @Before
    fun setUp() {
        processor = WearableEventProcessor(context = null, debounceWindowMs = 5_000L)
        simulatedBridge = SimulatedWearableBridge()
        simulatedBridge.setEventListener(processor)
        processor.clearCacheForTesting()
    }

    @Test
    fun testValidEmergencyTriggerAccepted() {
        val now = 1_700_000_000_000L
        val event = WearableEvent(
            eventId = "evt-valid-sos-1",
            deviceId = "watch-pixel-001",
            deviceType = WearableDeviceType.WEAR_OS_WATCH,
            eventType = WearableEventType.EMERGENCY_TRIGGER,
            timestampEpochMs = now - 500L,
            triggerDetail = "BUTTON_DOUBLE_PRESS"
        )

        val result = processor.processEvent(event, now)
        assertTrue(result is WearableEventResult.Accepted)
        val accepted = result as WearableEventResult.Accepted
        assertEquals("evt-valid-sos-1", accepted.eventId)
        assertTrue(accepted.actionTaken.contains("Initiated 15-second cancelable SOS countdown"))
    }

    @Test
    fun testFutureTimestampRejectedAsClockDrift() {
        val now = 1_700_000_000_000L
        // 20 seconds into the future (exceeds 15s MAX_FUTURE_SKEW_MS)
        val futureEvent = WearableEvent(
            eventId = "evt-future-1",
            deviceId = "ble-fob-01",
            deviceType = WearableDeviceType.BLE_PANIC_BUTTON,
            eventType = WearableEventType.EMERGENCY_TRIGGER,
            timestampEpochMs = now + 20_000L,
            triggerDetail = "BUTTON_PRESS"
        )

        val result = processor.processEvent(futureEvent, now)
        assertTrue(result is WearableEventResult.Rejected)
        val rejected = result as WearableEventResult.Rejected
        assertTrue(rejected.rejectionReason.contains("invalid clock skew"))
    }

    @Test
    fun testStaleEmergencyEventRejected() {
        val now = 1_700_000_000_000L
        // 130 seconds old (exceeds 120s MAX_STALE_EMERGENCY_MS)
        val staleEvent = WearableEvent(
            eventId = "evt-stale-1",
            deviceId = "ble-ring-02",
            deviceType = WearableDeviceType.BLE_PANIC_BUTTON,
            eventType = WearableEventType.EMERGENCY_TRIGGER,
            timestampEpochMs = now - 130_000L,
            triggerDetail = "TRIPLE_TAP"
        )

        val result = processor.processEvent(staleEvent, now)
        assertTrue(result is WearableEventResult.Rejected)
        val rejected = result as WearableEventResult.Rejected
        assertTrue(rejected.rejectionReason.contains("stale"))
    }

    @Test
    fun testRapidRepeatedEmergencyTriggersDebounced() {
        val now = 1_700_000_000_000L
        val event1 = WearableEvent(
            eventId = "evt-sos-press-1",
            deviceId = "watch-galaxy-01",
            deviceType = WearableDeviceType.WEAR_OS_WATCH,
            eventType = WearableEventType.EMERGENCY_TRIGGER,
            timestampEpochMs = now,
            triggerDetail = "CROWN_PRESS"
        )
        val res1 = processor.processEvent(event1, now)
        assertTrue(res1 is WearableEventResult.Accepted)

        // Rapid second press 1.5 seconds later (within 5s debounce window)
        val event2 = WearableEvent(
            eventId = "evt-sos-press-2",
            deviceId = "watch-galaxy-01",
            deviceType = WearableDeviceType.WEAR_OS_WATCH,
            eventType = WearableEventType.EMERGENCY_TRIGGER,
            timestampEpochMs = now + 1_500L,
            triggerDetail = "CROWN_PRESS"
        )
        val res2 = processor.processEvent(event2, now + 1_500L)
        assertTrue(res2 is WearableEventResult.Debounced)
        val debounced = res2 as WearableEventResult.Debounced
        assertEquals("evt-sos-press-2", debounced.eventId)
        assertEquals(3_500L, debounced.remainingCooldownMs)

        // Third press after debounce window has elapsed (e.g. 6.0 seconds later)
        val event3 = WearableEvent(
            eventId = "evt-sos-press-3",
            deviceId = "watch-galaxy-01",
            deviceType = WearableDeviceType.WEAR_OS_WATCH,
            eventType = WearableEventType.EMERGENCY_TRIGGER,
            timestampEpochMs = now + 6_000L,
            triggerDetail = "CROWN_PRESS"
        )
        val res3 = processor.processEvent(event3, now + 6_000L)
        assertTrue(res3 is WearableEventResult.Accepted)
    }

    @Test
    fun testDuplicateEventIdDropped() {
        val now = 1_700_000_000_000L
        val eventId = "fixed-uuid-12345"
        val event = WearableEvent(
            eventId = eventId,
            deviceId = "ble-fob-01",
            deviceType = WearableDeviceType.BLE_PANIC_BUTTON,
            eventType = WearableEventType.EMERGENCY_TRIGGER,
            timestampEpochMs = now
        )

        val first = processor.processEvent(event, now)
        assertTrue(first is WearableEventResult.Accepted)

        // Retransmission with exact same eventId (e.g. BLE link retry)
        val second = processor.processEvent(event, now + 50L)
        assertTrue(second is WearableEventResult.DroppedDuplicate)
        val duplicate = second as WearableEventResult.DroppedDuplicate
        assertEquals(eventId, duplicate.eventId)
    }

    @Test
    fun testCorruptAndOutOfBoundsMotionSampleRejected() {
        val now = 1_700_000_000_000L

        // NaN acceleration
        val nanEvent = WearableEvent(
            eventId = "evt-nan-1",
            deviceId = "band-fit-01",
            deviceType = WearableDeviceType.BLE_SMART_BAND,
            eventType = WearableEventType.MOTION_TELEMETRY,
            timestampEpochMs = now,
            motionSample = WearableMotionSample(
                accelMagnitudeMps2 = Float.NaN,
                timestampEpochMs = now
            )
        )
        val nanResult = processor.processEvent(nanEvent, now)
        assertTrue(nanResult is WearableEventResult.Rejected)
        assertTrue((nanResult as WearableEventResult.Rejected).rejectionReason.contains("Corrupt acceleration"))

        // Unrealistic extreme acceleration (250 m/s^2 > 150 limit)
        val extremeEvent = WearableEvent(
            eventId = "evt-extreme-1",
            deviceId = "band-fit-01",
            deviceType = WearableDeviceType.BLE_SMART_BAND,
            eventType = WearableEventType.MOTION_TELEMETRY,
            timestampEpochMs = now,
            motionSample = WearableMotionSample(
                accelMagnitudeMps2 = 250.0f,
                timestampEpochMs = now
            )
        )
        val extremeResult = processor.processEvent(extremeEvent, now)
        assertTrue(extremeResult is WearableEventResult.Rejected)
        assertTrue((extremeResult as WearableEventResult.Rejected).rejectionReason.contains("exceeds physical limits"))
    }

    @Test
    fun testValidMotionTelemetryAccepted() {
        val now = 1_700_000_000_000L
        val event = WearableEvent(
            eventId = "evt-motion-valid-1",
            deviceId = "band-fit-01",
            deviceType = WearableDeviceType.BLE_SMART_BAND,
            eventType = WearableEventType.MOTION_TELEMETRY,
            timestampEpochMs = now,
            motionSample = WearableMotionSample(
                accelMagnitudeMps2 = 10.2f,
                gyroMagnitudeRadSec = 1.1f,
                stepCadenceHz = 1.8f,
                heartRateBpm = 78,
                timestampEpochMs = now
            )
        )
        val result = processor.processEvent(event, now)
        assertTrue(result is WearableEventResult.Accepted)
    }

    @Test
    fun testConnectionLifecycleAndLinkLossFallback() {
        assertEquals(WearableConnectionState.DISCONNECTED, processor.connectionState.value)
        assertNull(processor.activeWearable.value)

        // 1. Connect simulated device
        simulatedBridge.connectDevice("sim-wearable-99")
        assertEquals(WearableConnectionState.CONNECTED, processor.connectionState.value)
        assertEquals("sim-wearable-99", processor.activeWearable.value?.deviceId)

        // 2. Simulate unexpected link loss (e.g. Bluetooth out of range)
        simulatedBridge.simulateLinkLoss("sim-wearable-99")
        assertEquals(WearableConnectionState.LINK_LOST, processor.connectionState.value)

        // 3. Disconnect completely
        simulatedBridge.disconnectDevice("sim-wearable-99")
        assertEquals(WearableConnectionState.DISCONNECTED, processor.connectionState.value)
    }

    @Test
    fun testSimulatedBridgeEndToEndEmission() {
        val now = System.currentTimeMillis()
        simulatedBridge.connectDevice("sim-pixel-watch")

        val triggerEvent = WearableEvent(
            eventId = "sim-trigger-01",
            deviceId = "sim-pixel-watch",
            deviceType = WearableDeviceType.SIMULATED_WEARABLE,
            eventType = WearableEventType.EMERGENCY_TRIGGER,
            timestampEpochMs = now,
            triggerDetail = "SIMULATED_PANIC_TAP"
        )
        val result = simulatedBridge.emitEvent(triggerEvent)
        assertTrue(result is WearableEventResult.Accepted)
    }
}
