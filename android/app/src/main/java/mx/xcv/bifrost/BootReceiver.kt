package mx.xcv.bifrost

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Starts the bridge service at boot. With Direct Boot enabled, the
 * restricted (locked) mode starts at LOCKED_BOOT_COMPLETED, before the
 * first unlock; the full start at BOOT_COMPLETED upgrades it afterwards.
 * Without the option, only the full start happens, as before.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_LOCKED_BOOT_COMPLETED -> {
                if (DirectBoot.isEnabled(context)) {
                    BridgeService.startRestricted(context)
                }
            }
            Intent.ACTION_BOOT_COMPLETED -> {
                BridgeService.start(context)
            }
        }
    }
}
