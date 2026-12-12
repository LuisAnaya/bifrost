package mx.xcv.bifrost

import android.content.Context
import android.content.SharedPreferences

/**
 * Direct Boot support (optional, off by default).
 *
 * When enabled, the bridge starts in a restricted mode after a reboot,
 * before the first unlock: only the cloud relay client runs, and it
 * accepts only payload-free commands (ping and panic). No local server,
 * no ADB identity, no device control until the user unlocks once, at
 * which point the service upgrades to full mode.
 *
 * The settings the restricted mode needs (the flag itself, the relay
 * URL/enabled state and the bridge token) live in device-protected
 * storage, which Android makes available before the first unlock. The
 * token there is encrypted with a Keystore key created in the
 * device-protected context (see Connections). The E2E relay key and the
 * ADB identity deliberately stay in credential-protected storage: they
 * are never needed before unlock and keep the stronger protection.
 */
object DirectBoot {

    private const val DE_PREFS = "bifrost_de"

    fun deContext(context: Context): Context =
        context.createDeviceProtectedStorageContext()

    fun dePrefs(context: Context): SharedPreferences =
        deContext(context).getSharedPreferences(DE_PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean =
        dePrefs(context).getBoolean("direct_boot", false)

    fun setFlag(context: Context, on: Boolean) {
        dePrefs(context).edit().putBoolean("direct_boot", on).apply()
    }

    fun mirrorRelay(context: Context, enabled: Boolean, url: String) {
        dePrefs(context).edit()
            .putBoolean("relay_enabled", enabled)
            .putString("relay_url", url)
            .apply()
    }

    fun mirroredRelayEnabled(context: Context): Boolean =
        dePrefs(context).getBoolean("relay_enabled", false)

    fun mirroredRelayUrl(context: Context): String =
        dePrefs(context).getString("relay_url", "") ?: ""
}
