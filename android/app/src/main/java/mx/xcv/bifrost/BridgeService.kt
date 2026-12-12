package mx.xcv.bifrost

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import android.os.UserManager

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

    @Volatile
    private var restrictedMode = false

    override fun onBind(intent: Intent?): IBinder? = null

    private fun isUnlocked(): Boolean =
        getSystemService(UserManager::class.java)?.isUserUnlocked ?: true

    override fun onCreate() {
        super.onCreate()
        restrictedMode = startRestrictedRequested || (DirectBoot.isEnabled(this) && !isUnlocked())
        startRestrictedRequested = false

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Bifröst", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("Bifröst")
            .setContentText(
                if (restrictedMode) {
                    "Locked mode: relay heartbeat only"
                } else {
                    "Bridge server running on port ${BridgeServer.PORT}"
                }
            )
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .build()
        startForeground(1, notification)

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
        VoiceBubble.hostReady(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (restrictedMode && isUnlocked()) {
            // First start after the unlock: upgrade in place.
            restrictedMode = false
            startFull()
        }
        return START_STICKY
    }

    override fun onDestroy() {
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
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "bridge"

        @Volatile
        var server: BridgeServer? = null
            private set

        @Volatile
        private var startRestrictedRequested = false

        fun isRunning(): Boolean = server?.isRunning == true

        fun start(context: Context) {
            context.startForegroundService(Intent(context, BridgeService::class.java))
        }

        fun startRestricted(context: Context) {
            startRestrictedRequested = true
            context.startForegroundService(Intent(context, BridgeService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BridgeService::class.java))
        }
    }
}
