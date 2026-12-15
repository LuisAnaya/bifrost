package mx.xcv.bifrost

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import org.json.JSONObject

/**
 * Agent-first layer 10 (presence): the bridge knows whether the owner
 * is home, derived on-device from the Wi-Fi network the owner marked
 * as home. No GPS: the Wi-Fi association is the signal, which makes
 * arrival detection fast and costs no extra battery. The marked
 * network's identity never leaves the phone; the describe block and
 * the presence.changed event carry only the state (home, away or
 * unknown) and how long it has held. Leaving is debounced: a brief
 * roam onto another network does not declare the owner away.
 */
object Presence {

    private const val PREFS = "bifrost_presence"
    private const val AWAY_DEBOUNCE_MS = 120_000L

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun homeSet(context: Context): Boolean =
        prefs(context).getString("home_bssid", null) != null ||
            prefs(context).getString("home_ssid", null) != null

    fun homeLabel(context: Context): String? =
        prefs(context).getString("home_ssid", null)
            ?: prefs(context).getString("home_bssid", null)

    fun state(context: Context): String =
        prefs(context).getString("state", "unknown") ?: "unknown"

    fun locationGranted(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * The current Wi-Fi association as (ssid, bssid); either is null
     * when unreadable (not on Wi-Fi, or the location permission the
     * system requires for these fields has not been granted).
     */
    fun currentWifi(context: Context): Pair<String?, String?> {
        return try {
            val wm = context.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return null to null
            @Suppress("DEPRECATION")
            val info = wm.connectionInfo ?: return null to null
            var ssid = info.ssid?.trim()?.removeSurrounding("\"")
            if (ssid.isNullOrBlank() || ssid == "<unknown ssid>") ssid = null
            var bssid = info.bssid
            if (bssid.isNullOrBlank() || bssid == "02:00:00:00:00:00") {
                bssid = null
            }
            ssid to bssid
        } catch (e: Exception) {
            null to null
        }
    }

    /**
     * Mark the current network as home and evaluate at once. Returns
     * the network's label, or null when no network can be read.
     */
    fun markHome(context: Context): String? {
        val (ssid, bssid) = currentWifi(context)
        if (ssid == null && bssid == null) return null
        prefs(context).edit()
            .putString("home_ssid", ssid)
            .putString("home_bssid", bssid)
            .apply()
        evaluate(context)
        return ssid ?: bssid
    }

    fun clearHome(context: Context) {
        prefs(context).edit()
            .remove("home_ssid")
            .remove("home_bssid")
            .remove("away_candidate_since")
            .putString("state", "unknown")
            .putLong("since", System.currentTimeMillis())
            .apply()
    }

    /** True at home, false away, null when it cannot be told now. */
    private fun isHome(context: Context): Boolean? {
        val p = prefs(context)
        val homeSsid = p.getString("home_ssid", null)
        val homeBssid = p.getString("home_bssid", null)
        if (homeSsid == null && homeBssid == null) return null
        val (transport, _) = Senses.networkState(context)
        if (transport != "wifi") return false
        val (ssid, bssid) = currentWifi(context)
        if (ssid == null && bssid == null) return null
        // Either identity is enough: the same home network answers on
        // a different BSSID per band or access point, so an SSID match
        // counts even when the BSSID differs, and a BSSID match counts
        // when the SSID is hidden.
        if (homeSsid != null && ssid != null && ssid == homeSsid) {
            return true
        }
        if (homeBssid != null && bssid != null &&
            bssid.equals(homeBssid, ignoreCase = true)
        ) {
            return true
        }
        // At least one identity was readable and neither matched.
        return false
    }

    private fun evaluate(context: Context) {
        try {
            if (!homeSet(context)) return
            val home = isHome(context) ?: return
            val p = prefs(context)
            val now = System.currentTimeMillis()
            if (home) {
                p.edit().remove("away_candidate_since").apply()
                if (state(context) != "home") transition(context, "home", now)
            } else {
                val candidateSince = p.getLong("away_candidate_since", 0L)
                if (candidateSince == 0L) {
                    p.edit().putLong("away_candidate_since", now).apply()
                } else if (
                    now - candidateSince >= AWAY_DEBOUNCE_MS &&
                    state(context) != "away"
                ) {
                    transition(context, "away", now)
                }
            }
        } catch (e: Exception) {
            // Presence never breaks the watchdog.
        }
    }

    private fun transition(context: Context, newState: String, now: Long) {
        prefs(context).edit()
            .putString("state", newState)
            .putLong("since", now)
            .apply()
        EventOutbox.emit(
            context, "presence.changed", "phone",
            JSONObject().put("state", newState).put("basis", "wifi")
        )
    }

    /** Watchdog sample: cheap local reads only. */
    fun tick(context: Context) = evaluate(context)

    fun status(context: Context): JSONObject {
        val since = prefs(context).getLong("since", 0L)
        return JSONObject()
            .put("state", state(context))
            .put("home_set", homeSet(context))
            .put(
                "basis",
                if (homeSet(context)) "wifi" else JSONObject.NULL
            )
            .put("since", if (since > 0L) since else JSONObject.NULL)
    }
}
