package mx.xcv.bifrost

import android.content.Context
import kotlin.concurrent.thread

/**
 * The panic command: the bridge destroys itself on receipt.
 *
 * Triggered only by an authenticated command (local POST /panic with the
 * bridge token, or a relay command, encrypted or the one plaintext
 * exception). The result is posted first so the agent gets confirmation;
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
                AdbIdentity.wipe(app)
            } catch (e: Exception) {
                // identity files may be unavailable; ignore
            }
            try {
                Connections.setRelayKey(app, "")
                Connections.regenerateToken(app)
                Connections.setDirectBoot(app, false)
            } catch (e: Exception) {
                // ignore: the service stop below still applies
            }
            BridgeService.stop(app)
        }
    }
}
