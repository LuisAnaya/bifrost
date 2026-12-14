package mx.xcv.bifrost

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager

/**
 * Starts the bridge service at boot. With Direct Boot enabled, the
 * restricted (locked) mode starts at LOCKED_BOOT_COMPLETED, before the
 * first unlock; the full start at BOOT_COMPLETED upgrades it afterwards.
 * Without the option, only the full start happens, as before.
 *
 * An app update kills the process, service included; when the server
 * was left on, MY_PACKAGE_REPLACED restarts it the same way boot does
 * (restricted while the device is still locked, full otherwise), so an
 * update never leaves the bridge down waiting for a manual start.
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
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                if (!BridgeService.wasOn(context)) return
                val unlocked = context
                    .getSystemService(UserManager::class.java)
                    ?.isUserUnlocked ?: true
                if (!unlocked && DirectBoot.isEnabled(context)) {
                    BridgeService.startRestricted(context)
                } else if (unlocked) {
                    BridgeService.start(context)
                }
            }
        }
    }
}
