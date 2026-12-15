package mx.xcv.bifrost

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Agent-first layer 6: on-device scheduling, watchers and the device
 * queue. A stored command is any bridge command object (act, cast,
 * camera, adb, batch, ui, files, ble, wake, audit). Schedules run a
 * command once at a time; watchers run one when a bridge event fires;
 * both go through the queue: when the command's target device is
 * asleep or disconnected, the command waits (30 minutes by default)
 * and runs when the device returns, instead of failing. A watcher
 * may carry a match object: key/value pairs the event's data must
 * equal (compared by string form) for the watcher to fire, so one
 * event type can drive different commands per state. The bridge
 * watchdog calls tick() every 15 seconds. Watcher executions never
 * re-trigger watchers, and each watcher fires at most once per 30
 * seconds. Every execution lands in the layer-7 audit log.
 */
object Automation {

    private const val PREFS = "bifrost_automation"
    private const val DEFAULT_TTL_MS = 30 * 60_000L
    private const val WATCHER_MIN_INTERVAL_MS = 30_000L

    private val ticking = AtomicBoolean(false)
    private val watcherDepth = AtomicInteger(0)

    // ------------------------------------------------------------------
    // Storage: three JSON arrays in preferences, all access guarded.
    // ------------------------------------------------------------------

    @Synchronized
    private fun read(context: Context, key: String): JSONArray {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(key, null)
        return try {
            if (raw == null) JSONArray() else JSONArray(raw)
        } catch (e: Exception) {
            JSONArray()
        }
    }

    @Synchronized
    private fun write(context: Context, key: String, arr: JSONArray) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(key, arr.toString()).apply()
    }

    private fun items(arr: JSONArray): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { out.add(it) }
        }
        return out
    }

    private fun toArray(list: List<JSONObject>): JSONArray {
        val arr = JSONArray()
        for (item in list) arr.put(item)
        return arr
    }

    fun status(context: Context): JSONObject = JSONObject()
        .put("schedules", read(context, "schedules").length())
        .put("watchers", read(context, "watchers").length())
        .put("queued", read(context, "queue").length())

    // ------------------------------------------------------------------
    // Command execution, queueing and targeting.
    // ------------------------------------------------------------------

    fun labelOf(cmd: JSONObject): String {
        val kind = cmd.optString("kind", "command")
        return when (kind) {
            "act" -> "act ${cmd.optString("device")} " +
                cmd.optString("action")
            "cast", "camera", "files", "ble" ->
                "$kind ${cmd.optString("action")}"
            "ui" -> "ui ${cmd.optString("device")}"
            else -> kind
        }.trim()
    }

    private fun targetDeviceOf(cmd: JSONObject): String? =
        when (cmd.optString("kind")) {
            "act", "ui" -> cmd.optString("device").ifBlank { null }
            "cast", "wake" -> "tv"
            "camera" -> "camera"
            "adb", "batch" ->
                if (cmd.optString("target") == "PHONE") "phone" else "tv"
            else -> null
        }

    private fun deviceReady(context: Context, device: String?): Boolean =
        when (device) {
            null -> true
            "tv" -> Connections.tvIsUp()
            "phone" -> Connections.phoneIsUp()
            "camera" -> Connections.cameraHost(context).isNotBlank()
            else -> true
        }

    fun runCommand(context: Context, cmd: JSONObject): JSONObject {
        val kind = cmd.optString("kind")
        return try {
            when (kind) {
                "act" -> Actions.execute(context, cmd)
                "cast" -> CastClient.execute(context, cmd)
                "camera" -> CameraClient.execute(context, cmd)
                "ui" -> UiTree.command(context, cmd)
                "files" -> Transfers.command(context, cmd)
                "audit" -> Audit.command(context, cmd)
                "automation" -> command(context, cmd)
                "ble" -> BleClient.command(context, cmd)
                "wake" -> {
                    Connections.wakeTv(context)
                    JSONObject().put("ok", true)
                }
                "batch" -> BatchRunner.run(context, cmd)
                "adb" -> runAdb(context, cmd)
                else -> Actions.fail(
                    "unknown_action", "unknown command kind: $kind"
                )
            }
        } catch (e: Exception) {
            Actions.fail("internal", e.message ?: "internal error")
        }
    }

    private fun runAdb(context: Context, cmd: JSONObject): JSONObject {
        val target = cmd.optString("target", "AUTO")
        val resolved = Connections.resolve(context, target)
            ?: return Actions.fail(
                "device_unavailable", "no device for target $target"
            )
        val argsJson = cmd.optJSONArray("args") ?: JSONArray()
        val args = mutableListOf<String>()
        for (i in 0 until argsJson.length()) {
            args.add(argsJson.optString(i))
        }
        if (args.isEmpty()) {
            return Actions.fail("invalid_param", "adb needs args")
        }
        val binary = cmd.optBoolean("binary", false)
        val timeout = cmd.optInt("timeout_s", 120)
        val result = Connections.exec(
            resolved.first, args, binary, timeout
        )
        val out = JSONObject()
            .put("ok", result.rc == 0)
            .put("rc", result.rc)
            .put("stderr", result.stderr)
        if (binary) {
            out.put(
                "stdout_b64",
                android.util.Base64.encodeToString(
                    result.stdout, android.util.Base64.NO_WRAP
                )
            )
        } else {
            out.put(
                "stdout", String(result.stdout, Charsets.UTF_8)
            )
        }
        return out
    }

    /**
     * Run a command now, or queue it when its target device is not
     * ready. The answer says which happened.
     */
    fun executeOrQueue(
        context: Context, cmd: JSONObject, transport: String,
        ttlMs: Long = DEFAULT_TTL_MS
    ): JSONObject {
        val device = targetDeviceOf(cmd)
        if (!deviceReady(context, device)) {
            val queue = read(context, "queue")
            val entry = JSONObject()
                .put("id", UUID.randomUUID().toString())
                .put("queued_at", System.currentTimeMillis())
                .put(
                    "expires_at",
                    System.currentTimeMillis() + ttlMs
                )
                .put("command", cmd)
            queue.put(entry)
            write(context, "queue", queue)
            return JSONObject()
                .put("ok", true)
                .put("queued", true)
                .put("device", device)
        }
        val resp = runCommand(context, cmd)
        Audit.record(
            context, transport, labelOf(cmd), resp.optBoolean("ok")
        )
        return resp
    }

    // ------------------------------------------------------------------
    // The watchdog tick: due schedules out, queued commands home.
    // ------------------------------------------------------------------

    fun tick(context: Context) {
        if (!ticking.compareAndSet(false, true)) return
        Thread {
            try {
                val now = System.currentTimeMillis()
                runDueSchedules(context, now)
                val queue = items(read(context, "queue"))
                if (queue.isNotEmpty()) {
                    val remaining = mutableListOf<JSONObject>()
                    for (entry in queue) {
                        val cmd = entry.optJSONObject("command")
                        when {
                            cmd == null -> Unit // drop malformed
                            entry.optLong("expires_at") < now -> {
                                Audit.record(
                                    context, "automation",
                                    "expired: ${labelOf(cmd)}", false
                                )
                            }
                            deviceReady(
                                context, targetDeviceOf(cmd)
                            ) -> {
                                val resp = runCommand(context, cmd)
                                Audit.record(
                                    context, "queue", labelOf(cmd),
                                    resp.optBoolean("ok")
                                )
                            }
                            else -> remaining.add(entry)
                        }
                    }
                    write(context, "queue", toArray(remaining))
                }
            } catch (e: Exception) {
                // Automation never breaks the watchdog.
            } finally {
                ticking.set(false)
            }
        }.start()
    }

    // ------------------------------------------------------------------
    // Watchers: called from the event outbox on every emit.
    // ------------------------------------------------------------------

    /**
     * Every pair in the watcher's match must be present in the
     * event's data with an equal value, compared by string form so
     * strings, numbers and booleans all match the way they are
     * written in JSON.
     */
    private fun matchesData(
        match: JSONObject,
        data: JSONObject?
    ): Boolean {
        if (data == null) return match.length() == 0
        val keys = match.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val expected = match.opt(key) ?: return false
            val actual = data.opt(key) ?: return false
            if (expected.toString() != actual.toString()) return false
        }
        return true
    }

    fun onEvent(
        context: Context,
        type: String,
        device: String?,
        data: JSONObject? = null
    ) {
        if (watcherDepth.get() > 0) return
        val watchers = items(read(context, "watchers"))
        val now = System.currentTimeMillis()
        var changed = false
        for (watcher in watchers) {
            if (watcher.optString("on") != type) continue
            val wanted = watcher.optString("device")
            if (wanted.isNotBlank() && wanted != device) continue
            val match = watcher.optJSONObject("match")
            if (match != null && !matchesData(match, data)) continue
            if (now - watcher.optLong("last_fired") <
                WATCHER_MIN_INTERVAL_MS
            ) {
                continue
            }
            val cmd = watcher.optJSONObject("command") ?: continue
            watcher.put("last_fired", now)
            changed = true
            watcherDepth.incrementAndGet()
            try {
                executeOrQueue(context, cmd, "watch")
            } finally {
                watcherDepth.decrementAndGet()
            }
        }
        if (changed) write(context, "watchers", toArray(watchers))
    }

    /** The due-schedule pass, shared by the tick and the alarm. */
    private fun runDueSchedules(context: Context, now: Long) {
        val schedules = items(read(context, "schedules"))
        val due = schedules.filter { it.optLong("at") <= now }
        if (due.isNotEmpty()) {
            write(
                context, "schedules",
                toArray(schedules - due.toSet())
            )
            for (entry in due) {
                entry.optJSONObject("command")?.let { cmd ->
                    executeOrQueue(context, cmd, "schedule")
                }
            }
        }
        ScheduleAlarms.armNext(context)
    }

    /**
     * Fire due schedules now, from the exact-alarm receiver. The
     * watchdog tick remains a backstop; both paths share the
     * ticking guard so a schedule can never execute twice.
     */
    fun fireDue(context: Context) {
        if (!ticking.compareAndSet(false, true)) return
        Thread {
            try {
                runDueSchedules(context, System.currentTimeMillis())
            } catch (e: Exception) {
                // Automation never breaks its caller.
            } finally {
                ticking.set(false)
            }
        }.start()
    }

    /** Epoch millis of the earliest pending schedule, or null. */
    fun nextScheduleAt(context: Context): Long? {
        val schedules = items(read(context, "schedules"))
        if (schedules.isEmpty()) return null
        return schedules.minOf { it.optLong("at") }
    }

    // ------------------------------------------------------------------
    // The automation command itself.
    // ------------------------------------------------------------------

    fun command(context: Context, body: JSONObject): JSONObject {
        return when (body.optString("action")) {
            "schedule_add" -> {
                val cmd = body.optJSONObject("command")
                    ?: return Actions.fail(
                        "missing_param",
                        "schedule_add needs a command object",
                        "command"
                    )
                val at = if (body.has("at_ms")) {
                    body.optLong("at_ms")
                } else if (body.has("delay_s")) {
                    System.currentTimeMillis() +
                        body.optLong("delay_s") * 1000
                } else {
                    return Actions.fail(
                        "missing_param",
                        "schedule_add needs at_ms or delay_s"
                    )
                }
                val entry = JSONObject()
                    .put("id", UUID.randomUUID().toString())
                    .put("at", at)
                    .put("command", cmd)
                if (body.has("label")) {
                    entry.put("label", body.optString("label"))
                }
                val schedules = read(context, "schedules")
                schedules.put(entry)
                write(context, "schedules", schedules)
                ScheduleAlarms.armNext(context)
                JSONObject().put("ok", true)
                    .put("id", entry.getString("id"))
                    .put("at", at)
            }
            "schedule_list" -> JSONObject().put("ok", true)
                .put("schedules", read(context, "schedules"))
            "schedule_cancel" -> cancel(
                context, "schedules", body.optString("id")
            )
            "watch_add" -> {
                val on = body.optString("on")
                if (on !in EventOutbox.TYPES) {
                    return Actions.fail(
                        "invalid_param",
                        "on must be one of the event types " +
                            "describe publishes",
                        "on"
                    )
                }
                val cmd = body.optJSONObject("command")
                    ?: return Actions.fail(
                        "missing_param",
                        "watch_add needs a command object",
                        "command"
                    )
                val entry = JSONObject()
                    .put("id", UUID.randomUUID().toString())
                    .put("on", on)
                    .put("command", cmd)
                if (body.has("device")) {
                    entry.put("device", body.optString("device"))
                }
                if (body.has("match")) {
                    val match = body.optJSONObject("match")
                        ?: return Actions.fail(
                            "invalid_param",
                            "match must be an object of key/value pairs",
                            "match"
                        )
                    entry.put("match", match)
                }
                val watchers = read(context, "watchers")
                watchers.put(entry)
                write(context, "watchers", watchers)
                JSONObject().put("ok", true)
                    .put("id", entry.getString("id"))
            }
            "watch_list" -> JSONObject().put("ok", true)
                .put("watchers", read(context, "watchers"))
            "watch_cancel" -> cancel(
                context, "watchers", body.optString("id")
            )
            "queue_list" -> JSONObject().put("ok", true)
                .put("queue", read(context, "queue"))
            "queue_clear" -> {
                write(context, "queue", JSONArray())
                JSONObject().put("ok", true)
            }
            else -> Actions.fail(
                "unknown_action",
                "unknown automation action: ${body.optString("action")}"
            )
        }
    }

    private fun cancel(
        context: Context, key: String, id: String
    ): JSONObject {
        if (id.isBlank()) {
            return Actions.fail("missing_param", "an id is required", "id")
        }
        val entries = items(read(context, key))
        val remaining = entries.filter { it.optString("id") != id }
        write(context, key, toArray(remaining))
        if (key == "schedules") ScheduleAlarms.armNext(context)
        return JSONObject().put("ok", true)
            .put("cancelled", entries.size - remaining.size)
    }
}
