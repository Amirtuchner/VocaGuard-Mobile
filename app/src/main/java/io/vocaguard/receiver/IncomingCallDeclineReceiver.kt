package io.vocaguard.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.vocaguard.ui.IncomingCallActivity

/** The incoming-call notification's Decline button (no ring screen needed). */
class IncomingCallDeclineReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val channel = intent.getStringExtra(IncomingCallActivity.EXTRA_CHANNEL) ?: return
        val caller = intent.getStringExtra(IncomingCallActivity.EXTRA_CALLER_NUMBER) ?: ""
        IncomingCallActivity.declineCall(context, channel, caller)
    }
}
