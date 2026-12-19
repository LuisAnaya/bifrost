package mx.xcv.bifrost

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.json.JSONObject

/**
 * Link restore: the one owner of reconnecting the links the user
 * left on (design: LINK-RESTORE-DESIGN.md). Every trigger calls
 * [pulse]: service start and the watchdog cadence, the return of
 * network connectivity, a relay poll-loop recovery, and an exact
 * alarm that backstops a frozen or killed process. The pulse is a
 * cheap gate (persisted on-flags, cached up-state, a backoff gap,
 * a single-flight flag); the restore itself runs on a worker
 * thread because it blocks on connects. Manual paths (the connect
 * buttons, a command targeting the device) call the ensure
 * functions directly and are never throttled by the pulse.
 *
 * Every attempt reports its outcome per link, in the vocabulary
 * Connections records (already_up, cached, discovered, no_port,
 * refused, error): to the on-device audit always, and to the relay
 * as a link.restore event on recovery and at most once per link
 * per 10 minutes while failing, so a dead link cannot flood the
 * events inbox.
 */
object LinkRestore {

    private val restoring = AtomicBoolean(false)

    @Volatile
    private var lastAttemptAt = 0L

    @Volatile
    private var gapMs = 30_000L

    @Volatile
    private var phoneWasDown = false

    @Volatile
    private var tvWasDown = false

    @Volatile
    private var lastFailEmitPhone = 0L

    @Volatile
    private var lastFailEmitTv = 0L

    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var netManager: ConnectivityManager? = null

    private fun phoneDown(context: Context): Boolean =
        Connections.linkOn(context, "phone") && !Connections.phoneIsUp()

    private fun tvDown(context: Context): Boolean =
        Connections.linkOn(context, "tv") && !Connections.tvIsUp()

    /** One restore attempt, gated. Safe to call from any thread. */
    fun pulse(context: Context, reason: String) {
        val app = context.applicationContext
        val pDown = phoneDown(app)
        val tDown = tvDown(app)
        if (!pDown && !tDown) {
            // Only the worker thread updates the gap while a
            // restore runs; other callers reset it only when no
            // restore is in flight, so the two never race.
            if (!restoring.get()) gapMs = 30_000L
            RestoreAlarms.disarm(app)
            return
        }
        if (pDown) phoneWasDown = true
        if (tDown) tvWasDown = true
        val now = System.currentTimeMillis()
        if (now - lastAttemptAt < gapMs) {
            RestoreAlarms.arm(app, gapMs)
            return
        }
        if (!restoring.compareAndSet(false, true)) return
        lastAttemptAt = now
        thread {
            try {
                Connections.restoreLinks(app)
            } catch (e: Exception) {
                // best effort; the next pulse retries
            } finally {
                restoring.set(false)
                val pStill = phoneDown(app)
                val tStill = tvDown(app)
                report(app, "phone", pStill, reason)
                report(app, "tv", tStill, reason)
                if (pStill || tStill) {
                    gapMs = (gapMs * 2).coerceAtMost(300_000L)
                    RestoreAlarms.arm(app, gapMs)
                } else {
                    gapMs = 30_000L
                    RestoreAlarms.disarm(app)
                }
            }
        }
    }

    private fun report(
        context: Context,
        which: String,
        stillDown: Boolean,
        reason: String
    ) {
        if (!Connections.linkOn(context, which)) return
        val wasDown = if (which == "phone") phoneWasDown else tvWasDown
        if (!wasDown) return
        val outcome = if (which == "phone") {
            Connections.phoneOutcome
        } else {
            Connections.tvOutcome
        }
        val ok = !stillDown
        Audit.record(
            context, "link",
            "$which restore ($reason): $outcome", ok
        )
        val now = System.currentTimeMillis()
        if (ok) {
            if (which == "phone") phoneWasDown = false else tvWasDown = false
            emit(context, which, outcome, reason, true)
            return
        }
        val lastEmit = if (which == "phone") {
            lastFailEmitPhone
        } else {
            lastFailEmitTv
        }
        if (now - lastEmit >= 600_000L) {
            if (which == "phone") {
                lastFailEmitPhone = now
            } else {
                lastFailEmitTv = now
            }
            emit(context, which, outcome, reason, false)
        }
    }

    private fun emit(
        context: Context,
        which: String,
        outcome: String,
        reason: String,
        ok: Boolean
    ) {
        val data = JSONObject()
            .put("outcome", outcome)
            .put("reason", reason)
            .put("ok", ok)
        Connections.lastConnectError?.let { data.put("error", it) }
        EventOutbox.emit(context, "link.restore", which, data)
    }

    /**
     * Network return is the best restore moment there is: a
     * network change is what rotates the phone's debugging port
     * and strands the TV at a stale address, and connectivity has
     * just been proven. Registered while the service runs.
     */
    fun watchNetwork(context: Context) {
        if (netCallback != null) return
        try {
            val cm = context.getSystemService(
                ConnectivityManager::class.java
            ) ?: return
            val app = context.applicationContext
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    pulse(app, "network")
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            netManager = cm
            netCallback = cb
        } catch (e: Exception) {
            // Best-effort: the other triggers still apply.
        }
    }

    fun unwatchNetwork() {
        try {
            val cb = netCallback
            if (cb != null) netManager?.unregisterNetworkCallback(cb)
        } catch (e: Exception) {
            // Already unregistered.
        }
        netCallback = null
        netManager = null
    }
}

/**
 * The frozen-process backstop: while a link is on but down, one
 * alarm stays armed at the restore backoff gap (5-minute floor).
 * The alarm carries no restore logic of its own; it wakes the
 * process, makes sure the service is up, and lets the pulse do
 * the work, so there is exactly one restore code path. Mirrors
 * ScheduleAlarms, including the exact-alarm permission fallback.
 */
object RestoreAlarms {

    const val ACTION_DUE = "mx.xcv.bifrost.RESTORE_DUE"

    private const val REQUEST_CODE = 0x5CE1
    private const val FLOOR_MS = 300_000L

    fun arm(context: Context, gapMs: Long) {
        val app = context.applicationContext
        val am = app.getSystemService(AlarmManager::class.java) ?: return
        val at = System.currentTimeMillis() + maxOf(gapMs, FLOOR_MS)
        val pi = pendingIntent(app)
        try {
            if (ScheduleAlarms.canScheduleExact(app)) {
                am.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP, at, pi
                )
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            }
        } catch (e: Exception) {
            try {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            } catch (e2: Exception) {
                // The watchdog cadence remains as the last backstop.
            }
        }
    }

    fun disarm(context: Context) {
        val app = context.applicationContext
        try {
            val am = app.getSystemService(AlarmManager::class.java)
                ?: return
            am.cancel(pendingIntent(app))
        } catch (e: Exception) {
            // Nothing armed, or already gone.
        }
    }

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, LinkRestoreReceiver::class.java)
            .setAction(ACTION_DUE)
        return PendingIntent.getBroadcast(
            context, REQUEST_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
    }
}

/** Wakes the bridge for a due restore alarm; see RestoreAlarms. */
class LinkRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != RestoreAlarms.ACTION_DUE) return
        val app = context.applicationContext
        if (!BridgeService.wasOn(app)) return
        if (!BridgeService.isRunning()) {
            try {
                BridgeService.start(app)
            } catch (e: Exception) {
                // A background start can be refused on newer
                // Android versions; the pulse below still runs in
                // this process for as long as it lives.
            }
        }
        LinkRestore.pulse(app, "alarm")
    }
}
