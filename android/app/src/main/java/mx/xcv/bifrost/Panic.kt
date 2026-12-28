package mx.xcv.bifrost

import android.content.Context
import kotlin.concurrent.thread

/**
 * The panic command: the bridge destroys itself on receipt.
 *
 * Triggered only by an authenticated command (local POST /panic with the
 * bridge token, or a relay command that passed E2E decryption). The result is posted first so the agent gets confirmation;
 * then the app disables the relay, disconnects both devices, wipes its
 * ADB identity (the pairings become useless without the app's key),
 * clears the E2E key, rotates the bridge token (the old one dies, which
 * also invalidates the relay's stored hash), and stops the service.
 * Re-setting up the bridge from scratch is the only way back, by design.
 */
object Panic {

    @Volatile
    private var fired = false

    fun execute(context: Context) {
        if (fired) return
        fired = true
        val app = context.applicationContext
        thread(name = "bifrost-panic") {
            Notifier.security(app, "Panic executed")
            try {
                RelayClient.setEnabled(app, false)
                RelayClient.stop()
            } catch (e: Exception) {
                // best effort: continue with the wipe regardless
            }
            try {
                Connections.disconnectPhone(app)
                Connections.disconnectTv(app)
            } catch (e: Exception) {
                // connections may not be initialized pre-unlock; ignore
            }
            try {
                // The TV remote pairing is a live credential too:
                // drop the session and wipe both pairing stores, or
                // the pairing silently survives the panic.
                RemoteTransport.disconnect()
                app.getSharedPreferences(
                    "bifrost_remote", Context.MODE_PRIVATE
                ).edit().clear().apply()
                app.getSharedPreferences(
                    "bifrost_remote_spike", Context.MODE_PRIVATE
                ).edit().clear().apply()
            } catch (e: Exception) {
                // best effort: continue with the wipe regardless
            }
            try {
                AdbIdentity.wipe(app)
            } catch (e: Exception) {
                // identity files may be unavailable; ignore
            }
            CommandRecordStore.clear(app)
            Audit.clear(app)
            try {
                Connections.setRelayKey(app, "")
                val prefs = app.getSharedPreferences("bifrost", Context.MODE_PRIVATE)
                val editor = prefs.edit()
                for (name in prefs.all.keys) {
                    if (name == "camera_password" || name == "sec_camera_password" ||
                        name.startsWith("link_wpa_") || name.startsWith("sec_link_wpa_")
                    ) {
                        editor.remove(name)
                    }
                }
                check(editor.commit()) {
                    "could not synchronously wipe stored camera/WPA secrets"
                }
                Connections.regenerateToken(app)
            } catch (e: Exception) {
                // ignore: the service stop below still applies
            }
            BridgeService.stop(app)
        }
    }
}
