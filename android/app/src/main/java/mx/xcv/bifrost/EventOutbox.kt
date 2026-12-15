package mx.xcv.bifrost

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Layer 2 outbox: events from the bridge toward the agent, the mirror of
 * the instruction inbox. emit() only queues on-device (cheap, safe from
 * any thread); the relay loop flushes the queue oldest-first, encrypting
 * each event with the E2E key at send time. An event is never sent in
 * plaintext: with no key, or with the relay off or unreachable, events
 * stay queued (cap [MAX_QUEUE], oldest dropped) and leave with their
 * original timestamps once delivery works again.
 */
object EventOutbox {

    val TYPES = listOf(
        "device.connected", "device.disconnected",
        "camera.motion", "camera.live_started", "camera.live_stopped",
        "bridge.service_started", "bridge.service_stopped",
        "phone.notification", "phone.battery", "phone.battery_low",
        "phone.network", "ble.value", "ble.paired", "camera.paired",
        "link.paired", "link.diagnostic",
        "activity.media", "activity.screen", "presence.changed"
    )

    private const val PREFS = "bifrost_events"
    private const val KEY_QUEUE = "queue"
    private const val MAX_QUEUE = 200
    private const val MOTION_DEBOUNCE_MS = 60_000L

    private var lastMotionAt = 0L

    @Synchronized
    fun emit(
        context: Context,
        type: String,
        device: String? = null,
        data: JSONObject? = null
    ) {
        val now = System.currentTimeMillis()
        if (type == "camera.motion") {
            // Motion can fire in bursts; the agent hears about the first
            // one, not every frame of it.
            if (now - lastMotionAt < MOTION_DEBOUNCE_MS) return
            lastMotionAt = now
        }
        val event = JSONObject()
            .put("v", 1)
            .put("type", type)
            .put("at", now)
        if (device != null) event.put("device", device)
        if (data != null) event.put("data", data)
        val queue = readQueue(context)
        queue.put(event)
        while (queue.length() > MAX_QUEUE) queue.remove(0)
        writeQueue(context, queue)
        // Layer 6: watchers react to events. This runs after the event
        // is safely queued; Automation guards against watcher loops.
        try {
            Automation.onEvent(context, type, device, data)
        } catch (e: Exception) {
            // A watcher failure never breaks the event itself.
        }
    }

    @Synchronized
    fun pendingCount(context: Context): Int = readQueue(context).length()

    /**
     * Post queued events oldest first; stop at the first failure and keep
     * the rest queued. Called from the relay loop's idle cycle, never from
     * an emit call site.
     */
    fun flush(context: Context) {
        while (true) {
            val head = synchronized(this) {
                val queue = readQueue(context)
                if (queue.length() == 0) null else queue.getJSONObject(0)
            } ?: return
            val envelope = RelayCrypto.encrypt(context, head.toString())
                ?: return
            try {
                RelayClient.postEvent(context, envelope)
            } catch (e: Exception) {
                return
            }
            synchronized(this) {
                val queue = readQueue(context)
                if (queue.length() > 0) queue.remove(0)
                writeQueue(context, queue)
            }
        }
    }

    private fun readQueue(context: Context): JSONArray {
        // Before the first unlock, credential-encrypted storage
        // throws IllegalStateException; the service-create crash
        // loop of 2026-12-14 came from exactly this call. Events
        // are best-effort: while locked, the queue reads empty.
        val raw = try {
            context
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_QUEUE, null)
        } catch (e: IllegalStateException) {
            return JSONArray()
        }
        return try {
            if (raw == null) JSONArray() else JSONArray(raw)
        } catch (e: Exception) {
            JSONArray()
        }
    }

    private fun writeQueue(context: Context, queue: JSONArray) {
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_QUEUE, queue.toString()).apply()
        } catch (e: IllegalStateException) {
            // Locked: drop the write rather than crash the caller.
        }
    }
}
