package mx.xcv.bifrost

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Delivers the approval notification's button taps to the gate. */
class ApprovalReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(EXTRA_ID, -1)
        if (id < 0) return
        when (intent.action) {
            ACTION_APPROVE -> ApprovalGate.decide(id, true)
            ACTION_DENY -> ApprovalGate.decide(id, false)
        }
    }

    companion object {
        const val ACTION_APPROVE = "mx.xcv.bifrost.APPROVE"
        const val ACTION_DENY = "mx.xcv.bifrost.DENY"
        const val EXTRA_ID = "id"
    }
}
