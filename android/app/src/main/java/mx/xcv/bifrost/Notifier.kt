package mx.xcv.bifrost

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

/**
 * All app notifications, in one place. Luis's rules (2026-12-13):
 * short and clear, in English, and never carrying data that can be
 * consulted in the app (no IPs, no ports, no endpoints).
 *
 * Channels: status (the persistent foreground-service notification),
 * connections (device and relay loss/recovery, anti-flap), security
 * (rare, immediate), health (one-time battery warning).
 */
object Notifier {

    const val CH_STATUS = "status"
    const val CH_CONNECTIONS = "connections"
    const val CH_SECURITY = "security"
    const val CH_HEALTH = "health"

    private const val ID_TV = 101
    private const val ID_PHONE = 102
    private const val ID_RELAY = 103
    private const val ID_SECURITY = 104
    private const val ID_HEALTH = 105
    private const val ID_UPDATE = 106
    private const val ID_CAMERA = 107

    /** A link must stay down this long before its loss is announced. */
    private const val DOWN_THRESHOLD_MS = 60_000L

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CH_STATUS, "Status", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(
                CH_CONNECTIONS, "Connections", NotificationManager.IMPORTANCE_DEFAULT
            )
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_SECURITY, "Security", NotificationManager.IMPORTANCE_HIGH)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_HEALTH, "Service health", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun openAppIntent(context: Context): PendingIntent =
        PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

    private fun post(context: Context, channel: String, id: Int, text: String) {
        ensureChannels(context)
        val notification = Notification.Builder(context, channel)
            .setContentTitle("Bifröst")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_nav_status)
            .setContentIntent(openAppIntent(context))
            .build()
        try {
            context.getSystemService(NotificationManager::class.java)?.notify(id, notification)
        } catch (e: SecurityException) {
            // Permission not granted yet: notifications stay silent
            // instead of crashing the caller.
        }
    }

    fun security(context: Context, text: String) = post(context, CH_SECURITY, ID_SECURITY, text)

    /** One short line per new stable release; tapping opens the app. */
    fun updateAvailable(context: Context, version: String) =
        post(context, CH_HEALTH, ID_UPDATE, "Update available: $version")

    /** Camera motion alert; short by design, detail lives in the app. */
    fun cameraMotion(context: Context) =
        post(context, CH_SECURITY, ID_CAMERA, "Motion detected on camera")

    /**
     * Layer 7: the approval prompt for a destructive agent action.
     * The gate's id doubles as the notification id (gate ids start
     * above 1000, clear of the fixed ids). Approve and Deny are
     * broadcast actions into ApprovalReceiver.
     */
    fun approval(context: Context, id: Int, label: String) {
        ensureChannels(context)
        fun actionIntent(action: String, requestCode: Int): PendingIntent =
            PendingIntent.getBroadcast(
                context, requestCode,
                Intent(action)
                    .setClass(context, ApprovalReceiver::class.java)
                    .putExtra(ApprovalReceiver.EXTRA_ID, id),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE
            )
        val notification = Notification.Builder(context, CH_SECURITY)
            .setContentTitle("Bifröst")
            .setContentText("Approve agent action: $label")
            .setSmallIcon(R.drawable.ic_shield)
            .setContentIntent(openAppIntent(context))
            .addAction(
                R.drawable.ic_check, "Approve",
                actionIntent(ApprovalReceiver.ACTION_APPROVE, id * 2)
            )
            .addAction(
                R.drawable.ic_close, "Deny",
                actionIntent(ApprovalReceiver.ACTION_DENY, id * 2 + 1)
            )
            .setAutoCancel(true)
            .build()
        try {
            context.getSystemService(NotificationManager::class.java)
                ?.notify(id, notification)
        } catch (e: SecurityException) {
            // Without the notification permission the gate simply
            // times out and the action is refused.
        }
    }

    fun cancelApproval(context: Context, id: Int) {
        try {
            context.getSystemService(NotificationManager::class.java)
                ?.cancel(id)
        } catch (e: Exception) {
            // Already gone.
        }
    }

    /** The persistent foreground-service notification: name and state only. */
    fun statusNotification(context: Context, restricted: Boolean): Notification {
        ensureChannels(context)
        val open = openAppIntent(context)
        val stop = PendingIntent.getService(
            context, 1,
            Intent(context, BridgeService::class.java).setAction(BridgeService.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(context, CH_STATUS)
            .setContentTitle("Bifröst")
            .setContentText(if (restricted) "Locked mode" else "Active")
            .setSmallIcon(R.drawable.ic_nav_status)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null as Icon?, "Open", open).build())
            .addAction(Notification.Action.Builder(null as Icon?, "Stop", stop).build())
            .setOngoing(true)
            .build()
    }

    // -- Connection watchdog --------------------------------------------
    // Runs from BridgeService every ~15 s. A loss is announced only
    // after 60 s down; the recovery is announced only if the loss was.

    private class Link(var downSince: Long = 0L, var notified: Boolean = false)

    private val tvLink = Link()
    private val phoneLink = Link()
    private val relayLink = Link()

    @Synchronized
    fun watch(context: Context) {
        check(context, tvLink, ID_TV, Connections.tv.isConnected,
            "TV disconnected", "TV reconnected", "tv")
        check(context, phoneLink, ID_PHONE, Connections.phone.isConnected,
            "Phone connection lost", "Phone reconnected", "phone")
        if (Connections.relayEnabled(context)) {
            check(context, relayLink, ID_RELAY, RelayClient.healthy(),
                "Relay offline", "Relay back online", "relay")
        } else {
            relayLink.downSince = 0L
            relayLink.notified = false
        }
    }

    private fun check(
        context: Context, link: Link, id: Int, up: Boolean,
        downText: String, upText: String, device: String
    ) {
        val now = System.currentTimeMillis()
        if (up) {
            if (link.notified) {
                post(context, CH_CONNECTIONS, id, upText)
                link.notified = false
                // The agent hears the same story the owner does: the
                // recovery is an event only if the loss was announced.
                EventOutbox.emit(context, "device.connected", device)
            }
            link.downSince = 0L
        } else {
            if (link.downSince == 0L) link.downSince = now
            if (!link.notified && now - link.downSince >= DOWN_THRESHOLD_MS) {
                post(context, CH_CONNECTIONS, id, downText)
                link.notified = true
                EventOutbox.emit(context, "device.disconnected", device)
            }
        }
    }

    // -- Battery health (one-time) ---------------------------------------

    private const val PREFS = "bifrost-notifier"
    private const val KEY_BATTERY_WARNED = "battery_warned"

    /** One-time warning when Android may kill the bridge in background. */
    fun batteryHealthCheck(context: Context) {
        val pm = context.getSystemService(PowerManager::class.java) ?: return
        if (pm.isIgnoringBatteryOptimizations(context.packageName)) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_BATTERY_WARNED, false)) return
        prefs.edit().putBoolean(KEY_BATTERY_WARNED, true).apply()
        ensureChannels(context)
        val fix = PendingIntent.getActivity(
            context, 2,
            Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:${context.packageName}")
            ),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(context, CH_HEALTH)
            .setContentTitle("Bifröst")
            .setContentText("Android may stop Bifröst in the background")
            .setSmallIcon(R.drawable.ic_nav_status)
            .setContentIntent(fix)
            .build()
        try {
            context.getSystemService(NotificationManager::class.java)
                ?.notify(ID_HEALTH, notification)
        } catch (e: SecurityException) {
            // as above
        }
    }
}
