package mx.xcv.bifrost

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager

/**
 * Starts the bridge service at boot (after the first unlock, when
 * BOOT_COMPLETED is delivered) when the server was left on.
 *
 * An app update kills the process, service included; when the server
 * was left on, MY_PACKAGE_REPLACED restarts it the same way, so an
 * update never leaves the bridge down waiting for a manual start. An
 * update that lands while the device is still locked waits: the full
 * service needs credential-protected storage, so nothing starts
 * before the first unlock.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                if (!BridgeService.wasOn(context)) return
                val unlocked = context
                    .getSystemService(UserManager::class.java)
                    ?.isUserUnlocked ?: true
                if (unlocked) {
                    BridgeService.start(context)
                }
            }
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                if (!BridgeService.wasOn(context)) return
                val unlocked = context
                    .getSystemService(UserManager::class.java)
                    ?.isUserUnlocked ?: true
                if (unlocked) {
                    BridgeService.start(context)
                }
            }
        }
    }
}
