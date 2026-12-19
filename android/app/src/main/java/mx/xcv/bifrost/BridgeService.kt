package mx.xcv.bifrost

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Foreground service hosting the bridge HTTP server. Started from the
 * activity's toggle and at boot by BootReceiver. Holds a partial wake lock
 * while running (the Termux server needed termux-wake-lock for the same
 * reason: requests must be answerable while the phone idles).
 */
class BridgeService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    private val watchdogHandler = Handler(Looper.getMainLooper())
    private val watchdog = object : Runnable {
        override fun run() {
            Notifier.watch(applicationContext)
            // Layer 4 senses sampling and layer 6 automation share
            // the watchdog's 15-second cadence.
            Senses.tick(applicationContext)
            Presence.tick(applicationContext)
            ActivityState.tick(applicationContext)
            Automation.tick(applicationContext)
            RelayClient.restartIfStalled(applicationContext)
            BleClient.tick()
            maybeRestoreLinks()
            watchdogHandler.postDelayed(this, 15_000)
        }
    }

    // Link restore pulse (Luis, 2026-12-18): a link the user
    // left on that drops (the phone's wireless debugging restarts
    // and rotates its port on its own) reconnects itself; nothing
    // that was never turned on ever connects. The check is cheap
    // (persisted on-flags and cached up-state), the restore runs
    // single-flight on a worker thread because restoreLinks
    // blocks on connects, and the gap between attempts doubles
    // from 30 s to at most 5 min while a link stays down, so a
    // dead device is not hammered. The watchdog posts immediately
    // when the service starts, so the first pulse is also the
    // on-start restore.
    private val restoringLinks = AtomicBoolean(false)

    @Volatile
    private var lastRestoreAt = 0L

    @Volatile
    private var restoreGapMs = 30_000L

    private fun maybeRestoreLinks() {
        val ctx = applicationContext
        val phoneDown = Connections.linkOn(ctx, "phone") &&
            !Connections.phoneIsUp()
        val tvDown = Connections.linkOn(ctx, "tv") &&
            !Connections.tvIsUp()
        if (!phoneDown && !tvDown) {
            // Only the worker thread updates the gap while a
            // restore runs; the main thread resets it only when
            // no restore is in flight, so the two never race.
            if (!restoringLinks.get()) restoreGapMs = 30_000L
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastRestoreAt < restoreGapMs) return
        if (!restoringLinks.compareAndSet(false, true)) return
        lastRestoreAt = now
        thread {
            try {
                Connections.restoreLinks(ctx)
            } catch (e: Exception) {
                // best effort; the next pulse retries
            } finally {
                restoringLinks.set(false)
                val stillDown =
                    (Connections.linkOn(ctx, "phone") &&
                        !Connections.phoneIsUp()) ||
                        (Connections.linkOn(ctx, "tv") &&
                            !Connections.tvIsUp())
                restoreGapMs = if (stillDown) {
                    (restoreGapMs * 2).coerceAtMost(300_000L)
                } else {
                    30_000L
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(1, Notifier.statusNotification(this))

        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bifrost:server").apply {
            setReferenceCounted(false)
            acquire()
        }

        startFull()
        // Layer 2: the agent learns the bridge started.
        EventOutbox.emit(applicationContext, "bridge.service_started", "bridge")
    }

    private fun startFull() {
        AdbIdentity.init(this)
        if (server == null) {
            server = BridgeServer(applicationContext)
        }
        try {
            server?.start()
        } catch (e: Exception) {
            // Port busy (e.g. the old Termux server still running): the
            // activity surfaces this through the server status.
        }
        RelayClient.start(applicationContext)
        // Re-arm the exact alarm for the earliest pending
        // schedule (service restarts must not lose it).
        ScheduleAlarms.armNext(applicationContext)
        // The camera motion monitor restores itself from its
        // persisted intent (Luis, 2026-12-14): updates and restarts
        // must not silently turn it off. This is not a device link;
        // the manual-connection rule for devices stands.
        CameraEvents.restoreIfDesired(applicationContext)
        // Device links connect manually (Luis, 2026-12-14);
        // links the user left on restore themselves through the
        // watchdog's restore pulse (Luis, 2026-12-18). The server
        // restores itself; nothing else connects unasked.
        Notifier.batteryHealthCheck(applicationContext)
        watchdogHandler.removeCallbacks(watchdog)
        watchdogHandler.post(watchdog)
        StatusWidget.refresh(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        watchdogHandler.removeCallbacks(watchdog)
        RelayClient.stop()
        server?.stop()
        server = null
        try {
            wakeLock?.release()
        } catch (e: Exception) {
            // not held
        }
        wakeLock = null
        // Queued only: the relay loop is already stopped, so this is
        // delivered on the next service start.
        EventOutbox.emit(
            applicationContext, "bridge.service_stopped", "bridge"
        )
        StatusWidget.refresh(applicationContext)
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "bridge"
        const val ACTION_STOP = "mx.xcv.bifrost.STOP"

        @Volatile
        var server: BridgeServer? = null
            private set

        fun isRunning(): Boolean = server?.isRunning == true

        /**
         * The durable server toggle: whether the user left the server
         * on. An app update kills the process; BootReceiver reads
         * this to restore the service afterwards (UX audit finding 8).
         */
        fun wasOn(context: Context): Boolean =
            context.getSharedPreferences("bifrost_service", Context.MODE_PRIVATE)
                .getBoolean("server_on", false)

        private fun setWasOn(context: Context, on: Boolean) {
            context.getSharedPreferences("bifrost_service", Context.MODE_PRIVATE)
                .edit().putBoolean("server_on", on).apply()
        }

        fun start(context: Context) {
            setWasOn(context, true)
            context.startForegroundService(Intent(context, BridgeService::class.java))
        }

        fun stop(context: Context) {
            setWasOn(context, false)
            context.stopService(Intent(context, BridgeService::class.java))
        }
    }
}
