package mx.xcv.bifrost

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ONVIF event monitoring for the paired camera (1.19.0).
 *
 * Opens a pull-point subscription on the camera's events service
 * and polls it from a background thread. Every notification is
 * recorded (topic + time, newest last, capped); a motion-true
 * notification also raises a phone notification through Notifier.
 * The subscription is renewed each cycle and unsubscribed on stop.
 * Everything runs over the same digest-authenticated SOAP channel
 * as CameraClient; no new dependency.
 *
 * The on/off state is the owner's intent and is persisted: the
 * monitor restores itself when the bridge service starts, and a
 * camera that faults every poll (firmware without pull-point
 * support) never turns the intent off by itself; the loop retries
 * with backoff and the status line says the camera is not
 * delivering events.
 */
object CameraEvents {

    private const val MAX_EVENTS = 20
    private const val PREFS = "bifrost_camera"
    private const val KEY_DESIRED = "motion_alerts_on"

    /** The persisted intent: should the monitor be on? */
    fun desiredOn(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_DESIRED, false)

    private fun setDesired(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_DESIRED, on).apply()
    }

    @Volatile
    private var running = false

    @Volatile
    private var generation = 0

    @Volatile
    private var lastError: String? = null

    private val events = mutableListOf<JSONObject>()

    fun isRunning(): Boolean = running

    fun status(): JSONObject {
        val arr = JSONArray()
        synchronized(events) { events.forEach { arr.put(it) } }
        val res = JSONObject().put("ok", true).put("running", running)
            .put("events", arr)
        lastError?.let { res.put("last_error", it) }
        return res
    }

    /** One line for the camera card: state plus the newest event. */
    fun statusSummary(): String {
        if (!running) return "Motion alerts: off"
        val last = synchronized(events) { events.lastOrNull() }
        return when {
            last != null -> "Motion alerts: on · last " + last.optString("at")
            lastError != null ->
                "Motion alerts: on · this camera is not delivering events"
            else -> "Motion alerts: on"
        }
    }

    fun start(context: Context): JSONObject {
        if (running) return status()
        val host = Connections.cameraHost(context)
        if (host.isNullOrBlank()) {
            return JSONObject().put("ok", false)
                .put("error", "no camera configured")
        }
        setDesired(context, true)
        running = true
        lastError = null
        val gen = ++generation
        val app = context.applicationContext
        Thread { loop(app, host, gen) }.apply {
            isDaemon = true
            name = "bifrost-camera-events"
        }.start()
        return status()
    }

    fun stop(context: Context): JSONObject {
        setDesired(context, false)
        running = false
        generation++
        return status()
    }

    /** Called when the bridge service starts: restore the intent. */
    fun restoreIfDesired(context: Context) {
        if (!desiredOn(context)) return
        if (Connections.cameraHost(context).isNullOrBlank()) return
        start(context)
    }

    // -- subscription loop ---------------------------------------------

    private class Subscription(
        val address: String,
        val header: String
    )

    private fun loop(context: Context, host: String, gen: Int) {
        var subscription: Subscription? = null
        var failures = 0
        while (running && gen == generation) {
            try {
                if (subscription == null) {
                    subscription = subscribe(context, host)
                }
                val sub = subscription
                val xml = CameraClient.soap(
                    context, sub.address, "tev",
                    "<tev:PullMessages>" +
                        "<tev:Timeout>PT5S</tev:Timeout>" +
                        "<tev:MessageLimit>10</tev:MessageLimit>" +
                        "</tev:PullMessages>",
                    sub.header
                )
                record(xml, context)
                renew(context, sub)
                failures = 0
                lastError = null
            } catch (e: Exception) {
                failures++
                lastError = e.message ?: "event poll failed"
                // A faulted pull usually means the subscription is
                // gone (camera reboot, expiry) or the firmware does
                // not implement pull messages at all: rebuild next
                // cycle and back off, but never give up on the
                // owner's intent; only stop() ends the loop.
                subscription = null
                sleepQuiet(minOf(5_000L * failures, 60_000L))
            }
        }
        val sub = subscription
        if (sub != null) {
            try {
                CameraClient.soap(
                    context, sub.address, "wsnt",
                    "<wsnt:Unsubscribe/>", sub.header
                )
            } catch (e: Exception) {
                // Best effort: the subscription expires on its own.
            }
        }
    }

    private fun subscribe(context: Context, host: String): Subscription {
        val eventsUrl = CameraClient.serviceUrl(context, host, "events")
        val xml = CameraClient.soap(
            context, eventsUrl, "tev",
            "<tev:CreatePullPointSubscription>" +
                "<tev:InitialTerminationTime>PT120S" +
                "</tev:InitialTerminationTime>" +
                "</tev:CreatePullPointSubscription>"
        )
        val address = CameraClient.tag(xml, "Address") ?: eventsUrl
        val params = Regex(
            "<(?:\\w+:)?ReferenceParameters[^>]*>(.*?)</(?:\\w+:)?ReferenceParameters>",
            RegexOption.DOT_MATCHES_ALL
        ).find(xml)?.groupValues?.get(1)?.trim() ?: ""
        // Reference parameters must come back as SOAP headers,
        // each marked as a WS-Addressing reference parameter.
        val header = if (params.isEmpty()) "" else Regex(
            "<(\\w+):(\\w+)((?:\\s[^>]*)?)(/?)>"
        ).replace(params) { m ->
            "<${m.groupValues[1]}:${m.groupValues[2]}" +
                m.groupValues[3] +
                " wsa:IsReferenceParameter=\"true\"" +
                m.groupValues[4] + ">"
        }
        return Subscription(address, header)
    }

    private fun renew(context: Context, sub: Subscription) {
        CameraClient.soap(
            context, sub.address, "wsnt",
            "<wsnt:Renew>" +
                "<wsnt:TerminationTime>PT120S</wsnt:TerminationTime>" +
                "</wsnt:Renew>",
            sub.header
        )
    }

    /** Parse one PullMessages response; record + notify on motion. */
    private fun record(xml: String, context: Context) {
        val blocks = Regex(
            "<(?:\\w+:)?NotificationMessage>(.*?)</(?:\\w+:)?NotificationMessage>",
            RegexOption.DOT_MATCHES_ALL
        ).findAll(xml).map { it.groupValues[1] }.toList()
        for (block in blocks) {
            val topic = CameraClient.tag(block, "TopicExpression")
                ?: "event"
            val motion = Regex(
                "Name=\"IsMotion\"[^>]*Value=\"true\""
            ).containsMatchIn(block) || (
                topic.contains("Motion") && Regex(
                    "Value=\"true\""
                ).containsMatchIn(block)
                )
            val at = SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss", Locale.US
            ).format(Date())
            synchronized(events) {
                events.add(
                    JSONObject().put("at", at).put("topic", topic)
                        .put("motion", motion)
                )
                while (events.size > MAX_EVENTS) events.removeAt(0)
            }
            if (motion) {
                Notifier.cameraMotion(context)
                EventOutbox.emit(
                    context, "camera.motion", "camera",
                    JSONObject().put("topic", topic)
                )
            }
        }
    }

    private fun sleepQuiet(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            // Stop path: the loop condition ends the thread.
        }
    }
}
