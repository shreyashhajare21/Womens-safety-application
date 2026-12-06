package com.safeher.app.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.safeher.app.service.EscalationManager

/**
 * Fired by the "I'm safe — cancel" action on the countdown notification
 * (see EscalationManager.raiseCountdown). This is the false-alarm
 * escape hatch: a single unusual reading never silently escalates without
 * giving the user a window to call it off.
 */
class CancelSosReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        EscalationManager.cancelCountdown(context)
    }
}
