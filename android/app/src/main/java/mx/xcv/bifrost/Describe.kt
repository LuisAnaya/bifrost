package mx.xcv.bifrost

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/**
 * The bridge's self-description: a live registry of the bridge itself and
 * every device it manages, with the exact action names each command
 * accepts. An agent connecting for the first time learns the whole surface
 * from this one answer instead of out-of-band knowledge. No secrets are
 * ever included: no passwords, tokens or keys.
 */
object Describe {

    private fun actions(vararg names: String): JSONArray {
        val arr = JSONArray()
        for (n in names) arr.put(n)
        return arr
    }

    fun build(context: Context): JSONObject {
        val info = try {
            context.packageManager.getPackageInfo(context.packageName, 0)
        } catch (e: Exception) {
            null
        }
        val bridge = JSONObject()
            .put("app", "Bifröst")
            .put("version_name", info?.versionName ?: "unknown")
            .put(
                "version_code",
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info?.longVersionCode ?: 0
                else @Suppress("DEPRECATION") (info?.versionCode ?: 0)
            )
            .put("api", 1)
            .put("transports", actions("local_http", "relay_e2e"))

        val devices = JSONArray()

        // The host phone itself.
        val phone = JSONObject()
            .put("id", "phone")
            .put("type", "phone")
            .put("role", "host")
            .put("model", (Build.MANUFACTURER + " " + Build.MODEL).trim())
            .put("android", Build.VERSION.RELEASE)
            .put("connected", Connections.phone.isConnected)
            .put("endpoint", Connections.phoneEndpoint ?: JSONObject.NULL)
            .put("actions", actions("adb", "batch"))
        batteryLevel(context)?.let { phone.put("battery", it) }
        devices.put(phone)

        // The paired Android device or TV.
        val tv = JSONObject()
            .put("id", "tv")
            .put("type", "android_device")
            .put("model", Connections.tvModel(context) ?: JSONObject.NULL)
            .put("connected", Connections.tv.isConnected)
            .put("endpoint", Connections.tvEndpoint(context))
            .put(
                "actions",
                actions(
                    "adb", "batch", "wake",
                    "cast:volume_set", "cast:volume_get", "cast:status",
                    "cast:launch", "cast:load", "cast:media_status",
                    "cast:play", "cast:pause", "cast:stop", "cast:seek",
                    "cast:youtube"
                )
            )
        devices.put(tv)

        // The paired ONVIF camera, listed only while paired.
        val camHost = Connections.cameraHost(context)
        if (camHost.isNotBlank()) {
            val label = context
                .getSharedPreferences("bifrost_camera", Context.MODE_PRIVATE)
                .getString("label", null)
            val cam = JSONObject()
                .put("id", "camera")
                .put("type", "onvif_camera")
                .put("host", camHost)
                .put("label", label ?: JSONObject.NULL)
                .put("live", HlsLive.isRunning())
                .put("motion_monitor", CameraEvents.isRunning())
                .put(
                    "actions",
                    actions(
                        "info", "profiles", "snapshot", "stream_url",
                        "live_start", "live_url", "show_tv", "show_tv_stills",
                        "stop_tv", "ptz_move", "ptz_stop", "presets",
                        "goto_preset", "imaging_get", "imaging_set",
                        "device_time", "device_reboot", "events_start",
                        "events_stop", "events_status", "events_topics"
                    )
                )
            devices.put(cam)
        }

        val events = JSONObject()
            .put("pending_on_device", EventOutbox.pendingCount(context))
            .put("types", actions(*EventOutbox.TYPES.toTypedArray()))

        return JSONObject()
            .put("ok", true)
            .put("bridge", bridge)
            .put("devices", devices)
            .put("events", events)
            .put(
                "commands",
                actions("adb", "batch", "cast", "camera", "wake", "discover", "describe", "panic")
            )
    }

    private fun batteryLevel(context: Context): Int? {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return null
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return null
        return level * 100 / scale
    }
}
