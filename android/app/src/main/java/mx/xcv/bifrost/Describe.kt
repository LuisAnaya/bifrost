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

    /** Registry api 2: the device's typed actions, with parameters. */
    private fun actionDefs(device: String): JSONArray {
        val arr = JSONArray()
        for (d in Actions.forDevice(device)) arr.put(d.toJson())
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
            .put("api", 2)
            .put("transports", actions("local_http", "relay_e2e"))

        val devices = JSONArray()

        // The host phone itself.
        val phone = JSONObject()
            .put("id", "phone")
            .put("type", "phone")
            .put("role", "host")
            .put("model", (Build.MANUFACTURER + " " + Build.MODEL).trim())
            .put("android", Build.VERSION.RELEASE)
            .put("connected", Connections.phoneIsUp())
            .put("endpoint", Connections.phoneEndpoint ?: JSONObject.NULL)
            .put("actions", actionDefs("phone"))
        batteryLevel(context)?.let { phone.put("battery", it) }
        devices.put(phone)

        // The paired Android device or TV.
        val tv = JSONObject()
            .put("id", "tv")
            .put("type", "android_device")
            .put("model", Connections.tvModel(context) ?: JSONObject.NULL)
            .put("connected", Connections.tvIsUp())
            .put("endpoint", Connections.tvEndpoint(context))
            .put("actions", actionDefs("tv"))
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
                .put("actions", actionDefs("camera"))
            devices.put(cam)
        }

        // Paired Bluetooth devices, one entry each. The ble actions
        // take the device by name, index or address ("device" param).
        val bleList = Connections.bleDevices(context)
        for (i in 0 until bleList.length()) {
            val item = bleList.optJSONObject(i) ?: continue
            val address = item.optString("address")
            if (address.isBlank()) continue
            devices.put(JSONObject()
                .put("id", "ble:$address")
                .put("type", "ble_device")
                .put("name", item.optString("name"))
                .put("address", address)
                .put("connected", BleClient.currentConnection() == address)
                .put("actions", actions(
                    "ble.connect", "ble.disconnect", "ble.services",
                    "ble.read", "ble.write", "ble.subscribe"
                )))
        }

        // Paired serial links (Layer 9), one entry each. The stream
        // actions take the target by id, name or index ("target").
        val linkList = Connections.linkTargets(context)
        for (i in 0 until linkList.length()) {
            val item = linkList.optJSONObject(i) ?: continue
            val id = item.optString("id")
            if (id.isBlank()) continue
            val transport = item.optString("transport")
            val endpoint = if (transport == "tcp") {
                "${item.optString("host")}:${item.optInt("port")}"
            } else {
                item.optString("address")
            }
            devices.put(JSONObject()
                .put("id", "link:$id")
                .put("type", "serial_link")
                .put("name", item.optString("name"))
                .put("transport", transport)
                .put("endpoint", endpoint)
                .put("connected", StreamLinks.isOpen(id))
                .put("actions", actions(
                    "stream.open", "stream.send", "stream.close"
                )))
        }

        val events = JSONObject()
            .put("pending_on_device", EventOutbox.pendingCount(context))
            .put("types", actions(*EventOutbox.TYPES.toTypedArray()))

        return JSONObject()
            .put("ok", true)
            .put("bridge", bridge)
            .put("devices", devices)
            .put("events", events)
            .put("senses", Senses.status(context))
            .put("activity", ActivityState.describe(context))
            .put("presence", Presence.status(context))
            .put("automation", Automation.status(context))
            .put("ble", BleClient.statusSummary(context))
            .put(
                "audit",
                JSONObject().put("entries", Audit.count(context))
            )
            .put(
                "commands",
                actions(
                    "adb", "batch", "cast", "camera", "act", "ui",
                    "files", "automation", "audit", "ble",
                    "wake", "discover", "describe", "panic"
                )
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
