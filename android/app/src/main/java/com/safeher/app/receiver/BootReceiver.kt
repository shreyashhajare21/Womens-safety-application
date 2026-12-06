package com.safeher.app.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.safeher.app.data.GuardianState
import com.safeher.app.service.LocationTrackingService
import com.safeher.app.service.SensorMonitorService
import com.safeher.app.service.VoiceTriggerService

/**
 * Protection must not depend on the user remembering to open the app.
 * Restarts both foreground guard services as soon as the phone finishes
 * booting, so monitoring resumes automatically after a restart/crash.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            context.startForegroundService(Intent(context, LocationTrackingService::class.java))
            context.startForegroundService(Intent(context, SensorMonitorService::class.java))
            if (GuardianState.voiceDistressEnabled.value) {
                context.startForegroundService(Intent(context, VoiceTriggerService::class.java))
            }
        }
    }
}
