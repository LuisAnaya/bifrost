package mx.xcv.bifrost

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Cloud relay client. When enabled, the app dials OUT to the relay and
 * polls for commands, so the agent can reach the bridge on any internet
 * connection (mobile data included) with no VPN and no inbound path.
 * Commands execute through the same Connections engine as the local HTTP
 * server and results are posted back verbatim.
 *
 * Relay protocol (see relay/ in the repo):
 *   GET  /api/pending          -> 204, or { id, kind, target, args, binary, timeout_ms }
 *   POST /api/result?id=<uuid> -> the bridge result JSON
 * Auth: X-Relay-Token header with the bridge token; the relay stores only
 * its SHA-256 hash.
 */
object RelayClient {

    private val running = AtomicBoolean(false)
    private var worker: Thread? = null
    private var execWorker: Thread? = null

    /** Commands claimed from the relay, waiting for the executor. */
    private val execQueue = LinkedBlockingQueue<JSONObject>()

    /**
     * Row ids claimed and not yet answered. The relay claims a
     * command when it hands it out, so it should never offer the
     * same one twice; if that ever changes (a claim lease, say),
     * this set is what keeps a re-offer from executing twice.
     */
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private var idleCycles = 0

    /** The loop's sleeps wait on this so a kick can cut them short. */
    private val wakeMonitor = Object()

    private var netManager: ConnectivityManager? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    @Volatile
    private var lastRestartAt: Long = 0L

    @Volatile
    var status: String = "off"
        private set

    /** Last successful relay poll, for the connection watchdog. */
    @Volatile
    var lastPollOkAt: Long = 0L
        private set

    /**
     * Observability phase 3: the executor's own heartbeat (last
     * claim, last posted result) and the newest command's spans,
     * read by the Relay page. Until now the phone was a black box
     * between the relay's claimed_at and done_at; these are the
     * inside view of that gap.
     */
    @Volatile
    var lastClaimAt: Long = 0L
        private set

    @Volatile
    var lastResultAt: Long = 0L
        private set

    @Volatile
    var lastSpans: JSONObject? = null
        private set

    /** Phone-clock claim time per in-flight command id, so the
     * executor can report how long a command waited in the queue. */
    private val claimTimes = ConcurrentHashMap<String, Long>()

    fun healthy(): Boolean =
        running.get() && System.currentTimeMillis() - lastPollOkAt < 20_000L

    /** Wake the poll loop now, cutting its current sleep short. */
    fun kick() {
        synchronized(wakeMonitor) { wakeMonitor.notifyAll() }
    }

    /**
     * Watchdog hook: the relay is enabled and the loop is running
     * but no poll has succeeded for over 90 seconds, so restart
     * the loop. A wedged thread recovers here. A dead network
     * does not (the loop keeps retrying either way, and the
     * network callback polls the moment connectivity returns),
     * and a frozen process cannot run this at all.
     */
    fun restartIfStalled(context: Context) {
        if (!isEnabled(context) || !running.get()) return
        if (lastPollOkAt == 0L) return
        val now = System.currentTimeMillis()
        if (now - lastPollOkAt < 90_000L) return
        if (now - lastRestartAt < 60_000L) return
        lastRestartAt = now
        Audit.record(
            context, "relay",
            "poll stalled over 90 s, loop restarted", false
        )
        stop()
        start(context)
        LinkRestore.pulse(context, "relay")
    }

    private fun watchNetwork(context: Context) {
        if (netCallback != null) return
        try {
            val cm = context.getSystemService(
                ConnectivityManager::class.java
            ) ?: return
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    // Connectivity returned: poll now instead of
                    // waiting out the current sleep or backoff.
                    kick()
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            netManager = cm
            netCallback = cb
        } catch (e: Exception) {
            // Best-effort: the polling cadence is unchanged
            // without it.
        }
    }

    private fun unwatchNetwork() {
        try {
            val cb = netCallback
            if (cb != null) netManager?.unregisterNetworkCallback(cb)
        } catch (e: Exception) {
            // Already unregistered.
        }
        netCallback = null
        netManager = null
    }

    fun isEnabled(context: Context): Boolean = Connections.relayEnabled(context)

    fun relayUrl(context: Context): String = Connections.relayUrl(context)

    fun setEnabled(context: Context, enabled: Boolean) {
        Connections.setRelayEnabled(context, enabled)
        if (enabled) start(context) else stop()
    }

    fun setUrl(context: Context, url: String) {
        Connections.setRelayUrl(context, url)
    }

    fun start(context: Context) {
        if (!isEnabled(context)) return
        if (running.getAndSet(true)) return
        val appContext = context.applicationContext
        worker = thread(name = "bifrost-relay") { loop(appContext) }
        execWorker = thread(name = "bifrost-relay-exec") {
            execLoop(appContext)
        }
        watchNetwork(appContext)
    }

    fun stop() {
        running.set(false)
        unwatchNetwork()
        worker?.interrupt()
        worker = null
        execWorker?.interrupt()
        execWorker = null
        inFlight.clear()
        status = "off"
    }

    private fun loop(context: Context) {
        status = "polling"
        while (running.get()) {
            try {
                val command = poll(context)
                lastPollOkAt = System.currentTimeMillis()
                if (command == null) {
                    // Idle cycle: flush queued events on EVERY cycle
                    // so an event is picked up within one poll interval
                    // (~3 s). Commands keep priority.
                    idleCycles++
                    try {
                        EventOutbox.flush(context)
                    } catch (e: Exception) {
                        // Events are best-effort; commands keep flowing.
                    }
                    sleep(3000)
                    continue
                }
                val rowId = command.getString("id")
                if (!inFlight.add(rowId)) {
                    // Already queued or executing: never run a
                    // command twice. Wait for the executor to answer
                    // it instead of spinning on the re-offer.
                    sleep(1000)
                    continue
                }
                claimTimes[rowId] = System.currentTimeMillis()
                lastClaimAt = System.currentTimeMillis()
                execQueue.put(command)
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                status = "error: ${e.message?.take(60)}"
                sleep(10000)
            }
        }
        status = "off"
    }

    /**
     * Command executor: runs claimed commands one at a time, in
     * claim order, on its own thread. Execution used to run inline
     * on the poll thread, so a slow command (waking a sleeping TV
     * takes minutes: reconnect plus a confirm loop) stopped polling
     * entirely, and the stall watchdog read the silence as a dead
     * loop and restarted it mid-command (incident 2026-12-15: a wake
     * claimed at 18:59 was still executing when the loop was
     * restarted at 19:00, and its answer reached the relay at 19:03,
     * after the caller had given up). The poll thread now only polls
     * and enqueues; this thread does the slow work, so polling, and
     * the health signal it feeds, stay truthful while a command runs.
     */
    private fun execLoop(context: Context) {
        while (running.get()) {
            // Poll with a timeout, not take(): an interrupt swallowed
            // inside a command's network work must not leave this
            // thread blocked on the queue forever after stop().
            val command = try {
                execQueue.poll(1, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                break
            } ?: continue
            val rowId = command.optString("id")
            try {
                processCommand(context, command)
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                status = "error: ${e.message?.take(60)}"
            } finally {
                if (rowId.isNotEmpty()) {
                    inFlight.remove(rowId)
                    claimTimes.remove(rowId)
                }
            }
        }
    }

    private fun processCommand(context: Context, commandIn: JSONObject) {
        var command = commandIn
        val id = command.getString("id")
        val claimedAt = claimTimes.remove(id)
            ?: System.currentTimeMillis()
        val queueMs = System.currentTimeMillis() - claimedAt
        var decryptMs = 0L
        val enc = command.optJSONObject("enc")
        if (enc == null && RelayCrypto.hasKey(context) &&
            command.optString("kind") != "panic"
        ) {
            // With an E2E key configured, plaintext relay commands
            // are refused: a database-level injection must not be
            // able to make the phone execute anything. Panic is the
            // single exception: it carries no payload and a forged
            // one can only cost availability.
            postResult(
                context, id,
                JSONObject().put("ok", false)
                    .put("error", "plaintext relay command refused (E2E key configured)")
            )
            status = "polling"
            return
        }
        if (enc != null) {
            val tDecrypt = System.currentTimeMillis()
            val plain = RelayCrypto.decrypt(context, enc)
            decryptMs = System.currentTimeMillis() - tDecrypt
            if (plain == null) {
                postResult(
                    context, id,
                    JSONObject().put("ok", false)
                        .put("error", "e2e decrypt failed (key missing or wrong)")
                )
                status = "polling"
                return
            }
            val parsed = JSONObject(plain)
            // The relay row id is metadata, not payload: only
            // expose it when the payload carries no id of its
            // own. Payload ids (an automation schedule id, for
            // example) belong to the command and must survive
            // the trip intact; overwriting them broke every
            // id-addressed command over the relay.
            command = if (parsed.has("id")) parsed
                else parsed.put("id", id)
        }
        status = "executing ${command.optString("kind")}"
        val tExec = System.currentTimeMillis()
        val result = execute(context, command)
        val execMs = System.currentTimeMillis() - tExec
        // Phase 3 spans: where this command's time went inside the
        // phone. The relay copy carries queue, decrypt and exec;
        // post and total are only knowable once the post returns,
        // so they join the local copy the Relay page and the
        // per-device log read. Timings only, never command data.
        val spans = JSONObject()
            .put("kind", command.optString("kind"))
            .put("queue_ms", queueMs)
            .put("decrypt_ms", decryptMs)
            .put("exec_ms", execMs)
        val tPost = System.currentTimeMillis()
        try {
            postResult(context, id, result, spans)
        } finally {
            val postMs = System.currentTimeMillis() - tPost
            lastSpans = JSONObject(spans.toString())
                .put("post_ms", postMs)
                .put(
                    "total_ms",
                    System.currentTimeMillis() - claimedAt
                )
            lastResultAt = System.currentTimeMillis()
        }
        val devTarget = command.optString("target")
        if (devTarget == "tv" || devTarget == "phone") {
            val sp = lastSpans
            if (sp != null) {
                DeviceLog.add(
                    devTarget,
                    "relay ${command.optString("kind")} \u00b7 " +
                        "total ${sp.optLong("total_ms")} ms " +
                        "(queue $queueMs \u00b7 decrypt $decryptMs" +
                        " \u00b7 exec $execMs \u00b7 " +
                        "post ${sp.optLong("post_ms")})",
                    if (result.optBoolean("ok")) 1 else 2
                )
            }
        }
        if (command.optString("kind") == "panic") {
            // Result is posted first so the agent gets confirmation;
            // then the bridge destroys itself.
            Panic.execute(context)
        }
        status = "polling"
    }

    private fun sleep(ms: Long) {
        synchronized(wakeMonitor) {
            try {
                wakeMonitor.wait(ms)
            } catch (e: InterruptedException) {
                throw e
            }
        }
    }

    private fun open(context: Context, path: String, method: String): HttpURLConnection {
        val base = relayUrl(context).trimEnd('/')
        val conn = URL(base + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.setRequestProperty("X-Relay-Token", Connections.token(context))
        conn.connectTimeout = 15000
        return conn
    }

    private fun poll(context: Context): JSONObject? {
        val conn = open(context, "/api/pending", "GET")
        conn.readTimeout = 35000
        val code = conn.responseCode
        if (code == 204) return null
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.readBytes()?.toString(Charsets.UTF_8) ?: ""
        if (code !in 200..299) throw RuntimeException("pending HTTP $code: ${text.take(120)}")
        return JSONObject(text)
    }

    private fun postResult(context: Context, id: String, result: JSONObject) {
        postResult(context, id, result, null)
    }

    private fun postResult(
        context: Context, id: String, result: JSONObject,
        spans: JSONObject?
    ) {
        val envelope = RelayCrypto.encrypt(context, result.toString())
        val payload = if (envelope != null) {
            JSONObject().put("enc", envelope)
        } else {
            result
        }
        // With spans, the wire form wraps the payload:
        // { payload, spans }. The relay unwraps it; a relay too
        // old to unwrap would store the wrapper as the result, so
        // the spans-capable relay ships first (it did, 2026-12-17).
        val wire = if (spans != null) {
            JSONObject().put("payload", payload).put("spans", spans)
        } else {
            payload
        }
        val body = wire.toString().toByteArray(Charsets.UTF_8)
        val conn = open(context, "/api/result?id=$id", "POST")
        conn.doOutput = true
        conn.readTimeout = 60000
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(body) }
        val code = conn.responseCode
        if (code !in 200..299) {
            val text = conn.errorStream?.readBytes()?.toString(Charsets.UTF_8) ?: ""
            throw RuntimeException("result HTTP $code: ${text.take(120)}")
        }
    }

    // --- Agent instruction inbox (Phase 1) ----------------------------------
    // Instructions and replies are always E2E envelopes; the relay stores
    // ciphertext only and refuses plaintext bodies for this resource.

    /** POST /api/instructions with an encrypted envelope; returns the id. */

    /** POST /api/events with an encrypted envelope; returns the id. */
    fun postEvent(context: Context, envelope: JSONObject): String {
        val body = JSONObject().put("enc", envelope).toString()
            .toByteArray(Charsets.UTF_8)
        val conn = open(context, "/api/events", "POST")
        conn.doOutput = true
        conn.readTimeout = 30000
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(body) }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.readBytes()?.toString(Charsets.UTF_8) ?: ""
        if (code !in 200..299) {
            throw RuntimeException("events HTTP $code: ${text.take(120)}")
        }
        return JSONObject(text).getString("id")
    }

    /** GET /api/instructions; returns the instructions array, or null. */

    private fun execute(context: Context, command: JSONObject): JSONObject {
        val resp = executeInner(context, command)
        // Layer 7: every executed command lands in the audit log.
        val kind = command.optString("kind")
        Audit.record(
            context, "relay",
            if (kind.isBlank()) "adb" else Automation.labelOf(command),
            resp.optBoolean("ok")
        )
        return resp
    }

    private fun executeInner(
        context: Context, command: JSONObject
    ): JSONObject {
        return when (command.optString("kind")) {
            "cast" -> CastClient.execute(context, command)
            "camera" -> CameraClient.execute(context, command)
            "describe" -> Describe.build(context)
            "files" -> Transfers.command(context, command)
            "automation" -> Automation.command(context, command)
            "audit" -> Audit.command(context, command)
            "ble" -> BleClient.command(context, command)
            "stream" -> StreamLinks.command(context, command)
            "act" -> {
                val resp = Actions.execute(context, command)
                val result = resp.optJSONObject("result")
                if (result != null && result.has("stdout_b64")) {
                    shrinkScreenshot(result)
                }
                resp
            }
            "ui" -> UiTree.command(context, command)
            "batch" -> {
                val resp = BatchRunner.run(context, command)
                // Oversized binary step results (screenshots) get the
                // same shrink single binary commands get, so the batch
                // result stays under the relay's body cap.
                val steps = resp.optJSONArray("results")
                if (steps != null) {
                    for (i in 0 until steps.length()) {
                        val step = steps.optJSONObject(i) ?: continue
                        if (step.has("stdout_b64")) shrinkScreenshot(step)
                    }
                }
                resp
            }
            "panic" -> JSONObject().put("ok", true).put("panic", "confirmed")
            "wake" -> {
                val (ok, info) = Connections.wakeTv(context)
                if (ok) JSONObject().put("ok", true).put("woke_via", info)
                else JSONObject().put("ok", false).put("error", info)
            }
            "ping" -> JSONObject()
                .put("ok", true)
                .put("tv_connected", Connections.tvIsUp())
                .put("tv_endpoint", Connections.tvEndpoint(context))
                .put("phone_connected", Connections.phoneIsUp())
                .put("phone_endpoint", Connections.phoneEndpoint ?: JSONObject.NULL)
            else -> {
                val argsJson = command.optJSONArray("args") ?: JSONArray()
                val args = (0 until argsJson.length()).map { argsJson.optString(it) }
                val target = command.optString("target", "AUTO")
                val binary = command.optBoolean("binary", false)
                val timeoutSec = (command.optLong("timeout_ms", 60000) / 1000)
                    .toInt().coerceIn(5, 300)
                var resolved = Connections.resolve(context, target)
                    ?: return JSONObject().put("ok", false)
                        .put("error", "device not connected for target $target")
                var result = Connections.exec(resolved.first, args, binary, timeoutSec)
                if (result.rc == -1 && !Connections.isUp(resolved.first)) {
                    resolved = Connections.resolve(context, target)
                        ?: return JSONObject().put("ok", false)
                            .put("error", "device not connected for target $target")
                    result = Connections.exec(resolved.first, args, binary, timeoutSec)
                }
                val resp = JSONObject()
                    .put("ok", result.rc == 0)
                    .put("rc", result.rc)
                    .put("stderr", result.stderr)
                    .put("target_used", resolved.second)
                if (binary) {
                    resp.put(
                        "stdout_b64",
                        Base64.encodeToString(result.stdout, Base64.NO_WRAP)
                    )
                    shrinkScreenshot(resp)
                } else {
                    resp.put("stdout", String(result.stdout, Charsets.UTF_8))
                }
                resp
            }
        }
    }

    /**
     * Serverless relays cap request bodies (Vercel: about 4.5 MB). A full
     * resolution PNG screenshot can exceed that once base64 encoded, so an
     * oversized image is transcoded to a 1080-wide JPEG before upload and
     * flagged with stdout_format so the client saves it with the right
     * extension.
     */
    private fun shrinkScreenshot(result: JSONObject) {
        val b64 = result.optString("stdout_b64", "")
        if (b64.length <= 3_000_000) return
        try {
            val png = Base64.decode(b64, Base64.NO_WRAP)
            val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return
            val scaled = if (bitmap.width > 1080) {
                val h = bitmap.height * 1080 / bitmap.width
                Bitmap.createScaledBitmap(bitmap, 1080, h, true)
            } else bitmap
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
            result.put("stdout_b64", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
            result.put("stdout_format", "jpeg")
        } catch (e: Exception) {
            // Keep the original payload if transcoding fails.
        }
    }
}
