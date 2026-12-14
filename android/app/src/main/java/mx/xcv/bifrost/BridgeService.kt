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
import kotlin.concurrent.thread
import android.os.UserManager
import org.json.JSONObject

/**
 * Foreground service hosting the bridge HTTP server. Started from the
 * activity's toggle and at boot by BootReceiver. Holds a partial wake lock
 * while running (the Termux server needed termux-wake-lock for the same
 * reason: requests must be answerable while the phone idles).
 *
 * Direct Boot: when the option is enabled, BootReceiver starts this
 * service in restricted mode at LOCKED_BOOT_COMPLETED (before the first
 * unlock). Restricted mode runs only the relay client in ping/panic mode:
 * no HTTP server, no ADB identity, no device control. The first full
 * start after the user unlocks upgrades the running service in place.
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
            Automation.tick(applicationContext)
            BleClient.tick()
            watchdogHandler.postDelayed(this, 15_000)
        }
    }

    @Volatile
    private var restrictedMode = false

    override fun onBind(intent: Intent?): IBinder? = null

    private fun isUnlocked(): Boolean =
        getSystemService(UserManager::class.java)?.isUserUnlocked ?: true

    override fun onCreate() {
        super.onCreate()
        restrictedMode = startRestrictedRequested || (DirectBoot.isEnabled(this) && !isUnlocked())
        startRestrictedRequested = false

        startForeground(1, Notifier.statusNotification(this, restrictedMode))
        if (restrictedMode) {
            Notifier.security(this, "Locked mode active")
        }

        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bifrost:server").apply {
            setReferenceCounted(false)
            acquire()
        }

        if (restrictedMode) {
            RelayClient.restricted = true
            RelayClient.start(applicationContext)
        } else {
            startFull()
        }
        // Layer 2: the agent learns the bridge started. In restricted
        // mode this only queues on-device (no key access); it is
        // delivered after unlock with its original timestamp.
        EventOutbox.emit(
            applicationContext, "bridge.service_started", "bridge",
            JSONObject().put("restricted", restrictedMode)
        )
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
        RelayClient.restricted = false
        RelayClient.start(applicationContext)
        // Bring back the device links that were left on, the same
        // way the server itself came back (boot, update, start).
        thread(name = "bifrost-link-restore") {
            Connections.restoreLinks(applicationContext)
        }
        VoiceBubble.hostReady(this)
        Notifier.batteryHealthCheck(applicationContext)
        watchdogHandler.removeCallbacks(watchdog)
        watchdogHandler.post(watchdog)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (restrictedMode && isUnlocked()) {
            // First start after the unlock: upgrade in place.
            restrictedMode = false
            startFull()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        watchdogHandler.removeCallbacks(watchdog)
        VoiceBubble.hostGone()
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
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "bridge"
        const val ACTION_STOP = "mx.xcv.bifrost.STOP"

        @Volatile
        var server: BridgeServer? = null
            private set

        @Volatile
        private var startRestrictedRequested = false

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

        fun startRestricted(context: Context) {
            startRestrictedRequested = true
            context.startForegroundService(Intent(context, BridgeService::class.java))
        }

        fun stop(context: Context) {
            setWasOn(context, false)
            context.stopService(Intent(context, BridgeService::class.java))
        }
    }
}
