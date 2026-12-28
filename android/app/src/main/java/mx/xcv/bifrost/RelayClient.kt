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
import java.net.URLEncoder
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
 *   GET  /api/socket           -> WebSocket push-claim (primary channel)
 *   GET  /api/pending          -> 204, or { id, kind, target, args, binary, timeout_ms }
 *                                 (fallback claim poll while the socket is down)
 *   POST /api/result?id=<uuid> -> the bridge result JSON
 * Auth: X-Relay-Token header with the bridge token; the relay stores only
 * its SHA-256 hash.
 */
object RelayClient {

    private val running = AtomicBoolean(false)
    private var worker: Thread? = null
    private var execWorker: Thread? = null
    private var fastWorker: Thread? = null
    private var slowWorker: Thread? = null
    private var socketWorker: Thread? = null

    /** The live push socket, while the push channel is up. */
    @Volatile
    private var relaySocket: RelaySocket? = null

    /** True while the WebSocket push channel is connected. */
    @Volatile
    var socketUp: Boolean = false
        private set

    /**
     * True once any socket has connected to the current relay.
     * A relay that has never accepted a socket (the previous
     * poll-only relay, say) keeps the legacy fast fallback
     * cadence, so pointing the app back at it behaves exactly
     * as before the push channel existed.
     */
    @Volatile
    private var socketEverUp: Boolean = false

    /** The socket loop's sleeps wait on this so a kick can cut them short. */
    private val socketMonitor = Object()

    /** Lane queues the dispatcher routes decrypted commands into. */
    private val fastQueue = LinkedBlockingQueue<LaneJob>()
    private val slowQueue = LinkedBlockingQueue<LaneJob>()

    /**
     * Command bodies run here, so a lane can abandon a body that
     * outlives its budget without killing the lane thread.
     */
    private val execPool = java.util.concurrent.Executors
        .newCachedThreadPool { r ->
            Thread(r, "bifrost-exec").apply { isDaemon = true }
        }

    /**
     * A decrypted command on its way through a lane. The posted
     * guard makes result posting exactly-once across the lane
     * (its budget result) and the body (its own result).
     */
    private class LaneJob(
        val command: JSONObject,
        val id: String,
        val claimedAt: Long,
        val decryptMs: Long,
        val lane: String,
        val source: String,
        val offeredAt: Long,
        val dispatchAt: Long,
        val posted: AtomicBoolean = AtomicBoolean(false)
    )

    private data class OfferInfo(val source: String, val atMs: Long)
    private val offers = ConcurrentHashMap<String, OfferInfo>()
    private val liveRecords = ConcurrentHashMap<String, CommandRecord>()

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
    private val nonTerminalStatuses = setOf("received", "queued", "running", "decrypting")
    @Volatile private var lastReconcileAt = 0L

    fun healthy(): Boolean =
        running.get() && System.currentTimeMillis() - lastPollOkAt < 20_000L

    /** Commands claimed and not yet resulted, for the
     *  Relay page's status line. */
    fun inFlightCount(): Int = inFlight.size

    fun queueDepths(): Pair<Int, Int> = fastQueue.size to slowQueue.size

    private inline fun recordSafe(block: () -> Unit) {
        try { block() } catch (_: Exception) { /* best-effort capture */ }
    }

    private fun saveRecord(context: Context, record: CommandRecord) {
        val current = CommandRecordStore.get(context, record.id)
        val terminalStatuses = setOf("done", "failed", "rejected", "budget_exceeded", "post_failed", "expired")
        if (current != null && current.status in terminalStatuses && record.status != current.status) return
        liveRecords[record.id] = record
        CommandRecordStore.upsert(context, record)
        if (record.status in terminalStatuses) {
            liveRecords.remove(record.id, record)
        }
    }

    /** Wake the poll loop now, cutting its current sleep short. */
    fun kick() {
        synchronized(wakeMonitor) { wakeMonitor.notifyAll() }
    }

    /**
     * Wake the socket loop now and drop the current socket, so
     * it reconnects at once (new network, edited relay URL).
     */
    fun kickSocket() {
        synchronized(socketMonitor) { socketMonitor.notifyAll() }
        relaySocket?.close()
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

    fun reconcileRecords(context: Context, forceAll: Boolean = false) {
        recordSafe {
            val now = System.currentTimeMillis()
            if (!forceAll && now - lastReconcileAt < 60_000L) return@recordSafe
            lastReconcileAt = now
            val candidates = CommandRecordStore.list(context, 200)
                .filter { it.status in nonTerminalStatuses }
            for (record in candidates) {
                val referenceAt = record.started_at_ms ?: record.claimed_at_ms
                    ?: record.offered_at_ms ?: record.created_at_ms
                if (referenceAt != null) {
                    val budget = when {
                        record.lane == "fast" -> 30_000L
                        record.kind == "wake" -> 300_000L
                        record.lane == "local" -> 300_000L
                        else -> 180_000L
                    }
                    val deadline = referenceAt + (if (forceAll) 0L else budget) + 60_000L
                    if (now > deadline) {
                        recordSafe { updateJobRecord(context, record.id) { current ->
                            if (current.status in nonTerminalStatuses) current.copy(
                                status = "expired", ok = false,
                                finished_at_ms = now,
                                error = "Execution never returned; marked expired by reconciliation"
                            ) else current
                        } }
                    }
                }
            }
        }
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
                    // waiting out the current sleep or backoff,
                    // and reconnect the push socket on the new
                    // network instead of waiting out its silence
                    // window.
                    kick()
                    kickSocket()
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
        // A live socket still points at the old relay; drop it
        // so the socket loop reconnects against the new URL.
        if (running.get()) kickSocket()
    }

    fun start(context: Context) {
        if (!isEnabled(context)) return
        if (running.getAndSet(true)) return
        val appContext = context.applicationContext
        worker = thread(name = "bifrost-relay") { loop(appContext) }
        execWorker = thread(name = "bifrost-relay-dispatch") {
            dispatchLoop(appContext)
        }
        fastWorker = thread(name = "bifrost-relay-fast") {
            laneLoop(appContext, fastQueue, "fast")
        }
        slowWorker = thread(name = "bifrost-relay-slow") {
            laneLoop(appContext, slowQueue, "slow")
        }
        socketWorker = thread(name = "bifrost-relay-socket") {
            socketLoop(appContext)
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
        fastWorker?.interrupt()
        fastWorker = null
        slowWorker?.interrupt()
        slowWorker = null
        relaySocket?.close()
        relaySocket = null
        socketUp = false
        socketWorker?.interrupt()
        socketWorker = null
        inFlight.clear()
        status = "off"
    }

    private fun loop(context: Context) {
        status = "polling"
        while (running.get()) {
            try {
                if (socketUp) {
                    // The push channel is live: commands arrive
                    // on the socket, so this loop only keeps the
                    // event outbox flushed.
                    try {
                        EventOutbox.flush(context)
                    } catch (e: Exception) {
                        // Events are best-effort; commands keep flowing.
                    }
                    sleep(15000)
                    continue
                }
                val command = poll(context)
                lastPollOkAt = System.currentTimeMillis()
                if (command == null) {
                    // Idle cycle: flush queued events on EVERY cycle
                    // so an event is picked up within one poll interval.
                    // Commands keep priority. The idle cadence is
                    // the legacy 3 s until a socket has ever
                    // connected to this relay; after that the
                    // socket is the channel and the poll is only
                    // the slow fallback (60 s).
                    idleCycles++
                    try {
                        EventOutbox.flush(context)
                    } catch (e: Exception) {
                        // Events are best-effort; commands keep flowing.
                    }
                    sleep(if (socketEverUp) 60000 else 3000)
                    continue
                }
                offerCommand(command, "poll")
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
     * Intake shared by the claim poll and the push socket: the
     * in-flight guard makes a re-offered command impossible to
     * run twice, whoever delivered it.
     */
    private fun offerCommand(command: JSONObject, source: String) {
        val rowId = command.getString("id")
        if (!inFlight.add(rowId)) return
        val offeredAt = System.currentTimeMillis()
        claimTimes[rowId] = offeredAt
        offers[rowId] = OfferInfo(source, offeredAt)
        lastClaimAt = System.currentTimeMillis()
        execQueue.put(command)
    }

    /**
     * The push channel's loop: connect, read until the socket
     * ends, reconnect with backoff (1 s doubling to 60 s). A kick
     * cuts the backoff short and drops the live socket, which is
     * how network changes and URL edits take effect at once.
     */
    private fun socketLoop(context: Context) {
        var backoffMs = 1000L
        while (running.get()) {
            var socket: RelaySocket? = null
            try {
                val target = socketTarget(context)
                    ?: throw RuntimeException("relay URL has no socket form")
                val relayToken = Connections.token(context)
                    ?.takeIf { it.isNotBlank() }
                    ?: throw IllegalStateException("bridge token unavailable")
                socket = RelaySocket(
                    target.first, target.second, target.third,
                    relayToken,
                    onText = { text -> onSocketText(text) },
                    onPong = {
                        lastPollOkAt = System.currentTimeMillis()
                    }
                )
                relaySocket = socket
                val err = socket.connect()
                if (err != null) throw RuntimeException(err)
                socketUp = true
                socketEverUp = true
                backoffMs = 1000L
                lastPollOkAt = System.currentTimeMillis()
                status = "socket"
                socket.runReader()
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                // The socket is down; the claim poll covers the
                // gap at the fallback cadence.
            } finally {
                socketUp = false
                if (relaySocket === socket) relaySocket = null
                socket?.close()
                if (status == "socket") status = "polling"
            }
            if (!running.get()) break
            var waitCut = false
            synchronized(socketMonitor) {
                try {
                    socketMonitor.wait(backoffMs)
                } catch (e: InterruptedException) {
                    waitCut = true
                }
            }
            if (waitCut) break
            backoffMs = (backoffMs * 2).coerceAtMost(60000L)
        }
    }

    /** A pushed command is a claim: feed it to the shared intake. */
    private fun onSocketText(text: String) {
        lastPollOkAt = System.currentTimeMillis()
        val command = try {
            JSONObject(text)
        } catch (e: Exception) {
            return
        }
        if (!command.has("id")) return
        offerCommand(command, "socket")
    }

    /** (host, port, path) for the socket, from the relay URL. */
    private fun socketTarget(context: Context): Triple<String, Int, String>? {
        val base = relayUrl(context).trim().trimEnd('/')
        if (base.isBlank()) return null
        val url = try {
            java.net.URL(base)
        } catch (e: Exception) {
            return null
        }
        // The hand-rolled client speaks TLS only; a plain-http
        // relay keeps the poll channel and never gets a socket.
        if (url.protocol != "https") return null
        val port = if (url.port > 0) url.port else 443
        val prefix = url.path.trimEnd('/')
        return Triple(url.host, port, "$prefix/api/socket")
    }

    /**
     * Command dispatcher: takes claimed rows from the intake
     * queue, decrypts them (fast, bounded work) and routes each
     * into a lane by kind (EXECUTOR-LANES-DESIGN.md). Execution
     * used to be one serial thread, so a minutes-long wake
     * starved every command behind it, the lamp included (field
     * incident 2026-12-19); before that, execution ran inline on
     * the poll thread and starved polling itself (incident
     * 2026-12-15). The lanes keep slow work from holding fast
     * work hostage, and a per-lane budget keeps one hung command
     * from holding its own lane.
     */
    private fun dispatchLoop(context: Context) {
        while (running.get()) {
            val row = try {
                execQueue.poll(1, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                break
            } ?: continue
            val rowId = row.optString("id")
            try {
                dispatch(context, row)
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                status = "error: ${e.message?.take(60)}"
                if (rowId.isNotEmpty()) {
                    recordSafe {
                        val current = liveRecords[rowId] ?: CommandRecordStore.get(context, rowId)
                        if (current != null) saveRecord(context, current.copy(
                            status = "failed", error = safeRecordError(e)
                        ))
                    }
                    inFlight.remove(rowId)
                    claimTimes.remove(rowId)
                    offers.remove(rowId)
                }
            }
        }
    }

    /** Decrypt one claimed row and route it into its lane. */
    private fun dispatch(context: Context, commandIn: JSONObject) {
        var command = commandIn
        val id = command.getString("id")
        val claimedAt = claimTimes.remove(id)
            ?: System.currentTimeMillis()
        val offer = offers.remove(id) ?: OfferInfo("poll", claimedAt)
        val dispatchAt = System.currentTimeMillis()
        var record = CommandRecord(
            id = id, kind = command.optString("kind").takeIf { it.isNotBlank() },
            source = offer.source, status = "received", created_at_ms = offer.atMs,
            offered_at_ms = offer.atMs, claimed_at_ms = claimedAt
        )
        recordSafe { saveRecord(context, record) }
        var decryptMs = 0L
        val enc = command.optJSONObject("enc")
        if (enc == null && (
            RelayCrypto.hasKey(context) ||
                Connections.relayKey(context).isNotBlank() ||
                command.optString("kind") == "panic"
            )
        ) {
            record = record.copy(status = "rejected", error = "plaintext relay command refused (encrypted envelope required)")
            recordSafe { saveRecord(context, record) }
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
            inFlight.remove(id)
            status = "polling"
            return
        }
        if (enc != null) {
            val tDecrypt = System.currentTimeMillis()
            val plain = RelayCrypto.decrypt(context, enc)
            decryptMs = System.currentTimeMillis() - tDecrypt
            if (plain == null) {
                record = record.copy(status = "failed", error = "e2e decrypt failed (key missing or wrong)")
                recordSafe { saveRecord(context, record) }
                postResult(
                    context, id,
                    JSONObject().put("ok", false)
                        .put("error", "e2e decrypt failed (key missing or wrong)")
                )
                inFlight.remove(id)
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
        val lane = laneOf(command)
        val snapshot = Sanitizer.sanitize(command, CommandRecordStore.PAYLOAD_CAP_BYTES)
        record = record.copy(
            kind = command.optString("kind").takeIf { it.isNotBlank() } ?: record.kind, lane = lane,
            status = "queued", decrypted_at_ms = System.currentTimeMillis(),
            spans_ms = JSONObject().put("decrypt", decryptMs), payload = snapshot.value,
            payload_truncated = snapshot.metadata.truncated
        )
        recordSafe { saveRecord(context, record) }
        val job = LaneJob(command, id, claimedAt, decryptMs, lane, offer.source, offer.atMs, dispatchAt)
        (if (lane == "fast") fastQueue else slowQueue).put(job)
    }

    /** Lane policy (EXECUTOR-LANES-DESIGN.md): the whole table. */
    private fun laneOf(command: JSONObject): String {
        return when (command.optString("kind")) {
            "ping", "describe", "audit", "ble", "cast", "ui",
            "act", "camera", "panic" -> "fast"
            "wake", "stream", "batch", "files",
            "automation" -> "slow"
            else -> {
                // Raw exec (adb and friends) classifies by its
                // declared timeout; an unrecognized kind takes
                // the safe default and can never starve fast work.
                val kind = command.optString("kind")
                val timeoutSec =
                    (command.optLong("timeout_ms", 60000) / 1000)
                        .toInt().coerceIn(5, 300)
                if ((kind == "adb" || kind == "padb" ||
                        kind.isBlank()) && timeoutSec <= 30
                ) {
                    "fast"
                } else {
                    "slow"
                }
            }
        }
    }

    private fun budgetMs(job: LaneJob): Long = when {
        job.lane == "fast" -> 30_000L
        job.command.optString("kind") == "wake" -> 300_000L
        else -> 180_000L
    }

    /**
     * One lane's loop: run each job's body on the worker pool and
     * wait with the lane budget. On expiry the lane posts the
     * budget result and moves on; the abandoned body finishes
     * whenever its device call returns, and its result is dropped
     * by the post-once guard.
     */
    private fun laneLoop(
        context: Context,
        queue: LinkedBlockingQueue<LaneJob>,
        lane: String
    ) {
        while (running.get()) {
            val job = try {
                queue.poll(1, TimeUnit.SECONDS)
            } catch (e: InterruptedException) {
                break
            } ?: continue
            try {
                val startedAt = System.currentTimeMillis()
                recordSafe { updateJobRecord(context, job.id) { it.copy(
                    status = "running", started_at_ms = startedAt,
                    spans_ms = (it.spans_ms ?: JSONObject())
                        .put("pickup", (job.dispatchAt - job.offeredAt).coerceAtLeast(0L))
                        .put("queue", (startedAt - job.claimedAt).coerceAtLeast(0L))
                        .put("decrypt", job.decryptMs)
                ) } }
                val future = execPool.submit(
                    java.util.concurrent.Callable {
                        runExecution(context, job)
                    }
                )
                try {
                    future.get(budgetMs(job), TimeUnit.MILLISECONDS)
                } catch (e: java.util.concurrent.TimeoutException) {
                    postBudgetResult(context, job)
                } catch (e: Exception) {
                    // The body failed before it could post (its own
                    // errors are normally posted by runExecution);
                    // this guard is the last resort.
                    try {
                        recordSafe { updateJobRecord(context, job.id) { it.copy(
                            status = "failed", finished_at_ms = System.currentTimeMillis(),
                            error = safeRecordError(e)
                        ) } }
                        postOnce(
                            context, job,
                            JSONObject().put("ok", false)
                                .put(
                                    "error",
                                    "executor error: " +
                                        (e.message?.take(80)
                                            ?: "unknown")
                                ),
                            null
                        )
                    } catch (e2: Exception) {
                        // Nothing more can be done for this one.
                    }
                }
            } catch (e: Exception) {
                status = "error: ${e.message?.take(60)}"
                recordSafe { updateJobRecord(context, job.id) { it.copy(
                    status = "failed", finished_at_ms = System.currentTimeMillis(), error = safeRecordError(e)
                ) } }
            } finally {
                inFlight.remove(job.id)
            }
        }
    }

    private fun safeRecordError(e: Exception): String =
        (e.javaClass.simpleName + (e.message?.let { ": $it" } ?: "")).take(200)

    private inline fun updateJobRecord(
        context: Context, id: String, transform: (CommandRecord) -> CommandRecord
    ) {
        val current = liveRecords[id] ?: CommandRecordStore.get(context, id) ?: return
        saveRecord(context, transform(current))
    }

    /**
     * Post a command's result exactly once, whoever gets there
     * first: the body with its real result, or the lane with the
     * budget result.
     */
    private fun postOnce(
        context: Context, job: LaneJob, result: JSONObject,
        spans: JSONObject?
    ): Boolean {
        if (!job.posted.compareAndSet(false, true)) return false
        if (spans != null) {
            postResult(context, job.id, result, spans)
        } else {
            postResult(context, job.id, result)
        }
        return true
    }

    private fun postBudgetResult(context: Context, job: LaneJob) {
        val spans = JSONObject()
            .put("kind", job.command.optString("kind"))
            .put("lane", job.lane)
            .put(
                "queue_ms",
                System.currentTimeMillis() - job.claimedAt
            )
            .put("decrypt_ms", job.decryptMs)
            .put("exec_ms", budgetMs(job))
            .put("budget_exceeded", true)
        val budgetResult = JSONObject().put("ok", false).put("error", "exec budget exceeded")
        val postStartedAt = System.currentTimeMillis()
        var posted = false
        var postError: String? = null
        try {
            posted = postOnce(
                context, job,
                budgetResult,
                spans
            )
        } catch (e: Exception) {
            postError = safeRecordError(e)
        }
        if (posted || postError != null) {
            val snap = Sanitizer.sanitize(budgetResult, CommandRecordStore.RESULT_CAP_BYTES)
            val at = System.currentTimeMillis()
            recordSafe { updateJobRecord(context, job.id) { it.copy(
                status = "budget_exceeded", budget_exceeded = true,
                finished_at_ms = at, returned_at_ms = if (posted) at else null, ok = false,
                error = postError?.let { "exec budget exceeded; result post failed: $it" },
                result = snap.value, result_truncated = snap.metadata.truncated,
                spans_ms = JSONObject()
                    .put("pickup", (job.dispatchAt - job.offeredAt).coerceAtLeast(0L))
                    .put("queue", ((it.started_at_ms ?: job.claimedAt) - job.claimedAt).coerceAtLeast(0L))
                    .put("decrypt", job.decryptMs).put("exec", budgetMs(job))
                    .put("return", (at - postStartedAt).coerceAtLeast(0L))
                    .put("total", (at - job.offeredAt).coerceAtLeast(0L))
            ) } }
        }
        lastSpans = JSONObject(spans.toString())
            .put("post_ms", 0)
            .put(
                "total_ms",
                System.currentTimeMillis() - job.claimedAt
            )
        lastResultAt = System.currentTimeMillis()
    }

    /** A job's body: execute, span, post (once), log, panic. */
    private fun runExecution(context: Context, job: LaneJob) {
        val command = job.command
        val queueMs = System.currentTimeMillis() - job.claimedAt
        status = "executing ${command.optString("kind")}"
        try {
            val tExec = System.currentTimeMillis()
            val result = execute(context, command)
            val execMs = System.currentTimeMillis() - tExec
            // Phase 3 spans: where this command's time went inside
            // the phone, now with its lane. The relay copy carries
            // queue, decrypt and exec; post and total are only
            // knowable once the post returns, so they join the
            // local copy the Relay page reads. Timings only, never
            // command data.
            val spans = JSONObject()
                .put("kind", command.optString("kind"))
                .put("lane", job.lane)
                .put("queue_ms", queueMs)
                .put("decrypt_ms", job.decryptMs)
                .put("exec_ms", execMs)
            val resultSnapshot = Sanitizer.sanitize(result, CommandRecordStore.RESULT_CAP_BYTES)
            val finishedAt = System.currentTimeMillis()
            val tPost = System.currentTimeMillis()
            try {
                val posted = postOnce(context, job, result, spans)
                if (posted) {
                    val returnedAt = System.currentTimeMillis()
                    recordSafe { updateJobRecord(context, job.id) { it.copy(
                        status = "done", finished_at_ms = finishedAt, returned_at_ms = returnedAt,
                        result = resultSnapshot.value, result_truncated = resultSnapshot.metadata.truncated,
                        ok = result.optBoolean("ok"),
                        spans_ms = JSONObject()
                            .put("pickup", (job.dispatchAt - job.offeredAt).coerceAtLeast(0L))
                            .put("queue", ((it.started_at_ms ?: job.claimedAt) - job.claimedAt).coerceAtLeast(0L))
                            .put("decrypt", job.decryptMs).put("exec", execMs)
                            .put("return", (returnedAt - tPost).coerceAtLeast(0L))
                            .put("total", (returnedAt - job.offeredAt).coerceAtLeast(0L))
                    ) } }
                }
            } finally {
                val postMs = System.currentTimeMillis() - tPost
                lastSpans = JSONObject(spans.toString())
                    .put("post_ms", postMs)
                    .put(
                        "total_ms",
                        System.currentTimeMillis() - job.claimedAt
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
                            "(queue $queueMs \u00b7 decrypt ${job.decryptMs}" +
                            " \u00b7 exec $execMs \u00b7 " +
                            "post ${sp.optLong("post_ms")})",
                        if (result.optBoolean("ok")) 1 else 2
                    )
                }
            }
            if (command.optString("kind") == "panic") {
                // Result is posted first so the agent gets
                // confirmation; then the bridge destroys itself.
                Panic.execute(context)
            }
        } catch (e: Exception) {
            status = "error: ${e.message?.take(60)}"
            recordSafe { updateJobRecord(context, job.id) { current ->
                if (current.status == "budget_exceeded") current else current.copy(
                    status = "failed", finished_at_ms = System.currentTimeMillis(),
                    error = safeRecordError(e)
                )
            } }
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
        val relayUrl = URL(base)
        require(relayUrl.protocol.equals("https", ignoreCase = true)) {
            "relay URL must use HTTPS"
        }
        val token = Connections.token(context)?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("bridge token unavailable")
        val conn = URL(base + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.setRequestProperty("X-Relay-Token", token)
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
        val keyConfigured = Connections.relayKey(context).isNotBlank()
        val hasKey = RelayCrypto.hasKey(context)
        if (keyConfigured && !hasKey) {
            status = "error: invalid E2E key configured, result not sent"
            return
        }
        val envelope = RelayCrypto.encrypt(context, result.toString())
        if (hasKey && envelope == null) {
            // E2E is configured but encryption failed: never fall
            // back to plaintext. The post is dropped and the caller
            // times out, so the failure stays visible.
            status = "error: result encryption failed, not sent"
            return
        }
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
        val encodedId = URLEncoder.encode(id, "UTF-8")
        val conn = open(context, "/api/result?id=$encodedId", "POST")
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
