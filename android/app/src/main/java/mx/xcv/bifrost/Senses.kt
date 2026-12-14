package mx.xcv.bifrost

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONObject

/**
 * Agent-first layer 4: the host phone's senses, reported through the
 * layer-2 event channel so perception needs no polling. Battery and
 * network state are sampled by the bridge watchdog (tick); phone
 * notifications arrive through SenseListener, behind two explicit
 * gates: the system's notification-listener access for this app and
 * an in-app toggle that defaults to off.
 */
object Senses {

    private const val PREFS = "bifrost_senses"
    private const val LOW_LEVEL = 20

    fun notificationsEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean("notifications", false)

    fun setNotificationsEnabled(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("notifications", on).apply()
    }

    fun listenerGranted(context: Context): Boolean {
        val flat = Settings.Secure.getString(
            context.contentResolver, "enabled_notification_listeners"
        ) ?: return false
        return flat.split(":").any {
            it.startsWith(context.packageName + "/")
        }
    }

    private fun batteryIntent(context: Context): Intent? =
        context.registerReceiver(
            null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )

    fun batteryLevel(context: Context): Int {
        val intent = batteryIntent(context) ?: return -1
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        return if (level >= 0 && scale > 0) level * 100 / scale else -1
    }

    fun batteryCharging(context: Context): Boolean {
        val intent = batteryIntent(context) ?: return false
        val status = intent.getIntExtra(
            BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN
        )
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }

    fun networkState(context: Context): Pair<String, Boolean> {
        val cm = context.getSystemService(ConnectivityManager::class.java)
            ?: return "none" to true
        val caps = try {
            cm.getNetworkCapabilities(cm.activeNetwork)
        } catch (e: Exception) {
            null
        } ?: return "none" to true
        val transport = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ->
                "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ->
                "ethernet"
            else -> "other"
        }
        val metered = !caps.hasCapability(
            NetworkCapabilities.NET_CAPABILITY_NOT_METERED
        )
        return transport to metered
    }

    /** Watchdog sample: emits only on change. Cheap and quiet. */
    fun tick(context: Context) {
        try {
            val prefs = context.getSharedPreferences(
                PREFS, Context.MODE_PRIVATE
            )
            val charging = batteryCharging(context)
            val level = batteryLevel(context)
            val wasCharging = prefs.getBoolean("charging", false)
            val hadCharging = prefs.contains("charging")
            if (!hadCharging || charging != wasCharging) {
                prefs.edit().putBoolean("charging", charging).apply()
                if (hadCharging) {
                    EventOutbox.emit(
                        context, "phone.battery", "phone",
                        JSONObject()
                            .put("charging", charging)
                            .put("level", level)
                    )
                }
            }
            if (charging) {
                prefs.edit().putBoolean("low_warned", false).apply()
            } else if (
                level in 0..LOW_LEVEL &&
                !prefs.getBoolean("low_warned", false)
            ) {
                prefs.edit().putBoolean("low_warned", true).apply()
                EventOutbox.emit(
                    context, "phone.battery_low", "phone",
                    JSONObject().put("level", level)
                )
            }
            val (transport, metered) = networkState(context)
            val lastTransport = prefs.getString("transport", null)
            if (lastTransport != transport) {
                prefs.edit().putString("transport", transport).apply()
                if (lastTransport != null) {
                    EventOutbox.emit(
                        context, "phone.network", "phone",
                        JSONObject()
                            .put("transport", transport)
                            .put("metered", metered)
                    )
                }
            }
        } catch (e: Exception) {
            // Senses never break the watchdog.
        }
    }

    fun status(context: Context): JSONObject {
        val (transport, metered) = networkState(context)
        return JSONObject()
            .put(
                "notifications", JSONObject()
                    .put("access", listenerGranted(context))
                    .put("events", notificationsEnabled(context))
            )
            .put(
                "battery", JSONObject()
                    .put("level", batteryLevel(context))
                    .put("charging", batteryCharging(context))
            )
            .put(
                "network", JSONObject()
                    .put("transport", transport)
                    .put("metered", metered)
            )
    }
}

/**
 * The notification-listener half of the senses layer. The system
 * binds this service only after the user grants notification access
 * in system settings; events flow only while the in-app toggle is
 * also on. Content is truncated: a sense, not a message archive.
 */
class SenseListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        try {
            val context = applicationContext
            if (!Senses.notificationsEnabled(context)) return
            if (sbn.packageName == context.packageName) return
            val extras = sbn.notification?.extras ?: return
            val title = extras.getCharSequence("android.title")
                ?.toString()?.take(120)
            val text = extras.getCharSequence("android.text")
                ?.toString()?.take(200)
            if (title.isNullOrBlank() && text.isNullOrBlank()) return
            val app = try {
                val pm = context.packageManager
                pm.getApplicationLabel(
                    pm.getApplicationInfo(sbn.packageName, 0)
                ).toString()
            } catch (e: Exception) {
                sbn.packageName
            }
            EventOutbox.emit(
                context, "phone.notification", "phone",
                JSONObject()
                    .put("package", sbn.packageName)
                    .put("app", app)
                    .put("title", title ?: "")
                    .put("text", text ?: "")
            )
        } catch (e: Exception) {
            // A malformed notification is skipped, never fatal.
        }
    }
}
