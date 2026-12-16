package mx.xcv.bifrost

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.RemoteViews

/**
 * Home-screen status widget (Luis, 2026-12-16): the Status hero
 * as a widget. Bridge state, linked devices and their screen
 * states, refreshed by the app whenever they change, with the
 * system's 30-minute update as a backstop. The arcs are rendered
 * to a bitmap by BridgeArcsView itself: widgets cannot host live
 * custom views, so the mark is a still frame per state, with no
 * traveling pulses. The power button toggles the bridge service.
 */
class StatusWidget : AppWidgetProvider() {

    override fun onEnabled(context: Context) {
        // Tracer (2026-12-16): the audit shows whether the system
        // ever binds the widget and calls the provider.
        Audit.record(context, "widget", "provider enabled", true)
    }

    override fun onUpdate(
        context: Context,
        manager: AppWidgetManager,
        ids: IntArray
    ) {
        Audit.record(
            context, "widget", "onUpdate ids=${ids.size}", true
        )
        ids.forEach { id ->
            try {
                updateOne(context, manager, id)
            } catch (e: Exception) {
                Audit.record(
                    context, "widget",
                    "update failed: ${e.javaClass.simpleName}", false
                )
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_TOGGLE) {
            if (BridgeService.isRunning()) {
                BridgeService.stop(context)
            } else {
                BridgeService.start(context)
            }
            // The service state flips asynchronously; refresh now
            // and again once it has settled.
            refresh(context)
            Handler(Looper.getMainLooper()).postDelayed(
                { refresh(context) }, 1500
            )
        }
    }

    companion object {
        const val ACTION_TOGGLE = "mx.xcv.bifrost.WIDGET_TOGGLE"

        fun refresh(context: Context) {
            try {
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(
                    ComponentName(context, StatusWidget::class.java)
                )
                ids.forEach { updateOne(context, manager, it) }
            } catch (e: Exception) {
                // A widget refresh never breaks its caller; the
                // failure lands in the audit instead.
                try {
                    Audit.record(
                        context, "widget",
                        "refresh failed: ${e.javaClass.simpleName}",
                        false
                    )
                } catch (e2: Exception) {
                    // Nothing sensible left to do.
                }
            }
        }

        private fun updateOne(
            context: Context, manager: AppWidgetManager, id: Int
        ) {
            val views = RemoteViews(
                context.packageName, R.layout.widget_status
            )
            val running = BridgeService.isRunning()
            val tvUp = Connections.tvIsUp()
            val phoneUp = Connections.phoneIsUp()
            val mode = when {
                !running -> 0
                tvUp || phoneUp -> 2
                else -> 1
            }
            views.setTextViewText(
                R.id.widget_state,
                if (running) "Bridge active" else "Bridge stopped"
            )
            views.setTextViewText(
                R.id.widget_detail,
                when {
                    tvUp && phoneUp -> "Phone and TV linked"
                    tvUp -> "TV linked"
                    phoneUp -> "Phone linked"
                    else -> "No devices linked yet"
                }
            )
            val prefs = context.getSharedPreferences(
                "bifrost_activity", Context.MODE_PRIVATE
            )
            deviceLine(
                views, R.id.widget_tv, R.id.widget_tv_dot,
                "TV", tvUp, prefs.getString("screen_tv", null)
            )
            deviceLine(
                views, R.id.widget_phone, R.id.widget_phone_dot,
                "Phone", phoneUp, prefs.getString("screen_phone", null)
            )
            val open = PendingIntent.getActivity(
                context, 0,
                Intent(context, MainActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK
                ),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, open)
            val toggle = PendingIntent.getBroadcast(
                context, 1,
                Intent(context, StatusWidget::class.java)
                    .setAction(ACTION_TOGGLE),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_power, toggle)
            manager.updateAppWidget(id, views)
            // The bitmaps land in a second update: if rendering one
            // ever fails, the texts are already on the widget and
            // the failure is in the audit, not on the home screen.
            try {
                val art = RemoteViews(
                    context.packageName, R.layout.widget_status
                )
                art.setImageViewBitmap(
                    R.id.widget_arcs, arcsBitmap(context, mode)
                )
                art.setImageViewBitmap(
                    R.id.widget_power, powerBitmap(context, running)
                )
                manager.updateAppWidget(id, art)
            } catch (e: Exception) {
                Audit.record(
                    context, "widget",
                    "bitmaps failed: ${e.javaClass.simpleName}", false
                )
            }
        }

        private fun deviceLine(
            views: RemoteViews, textId: Int, dotId: Int,
            name: String, up: Boolean, screen: String?
        ) {
            if (!up) {
                views.setTextViewText(textId, "$name · Not linked")
                views.setImageViewResource(
                    dotId, R.drawable.widget_dot_gray
                )
                return
            }
            val label = when (screen) {
                "awake" -> "Awake"
                "dreaming" -> "Dreaming"
                "asleep" -> "Asleep"
                "dozing" -> "Dozing"
                else -> "Linked"
            }
            val dot = when (screen) {
                "awake" -> R.drawable.widget_dot_green
                "dreaming" -> R.drawable.widget_dot_amber
                else -> R.drawable.widget_dot_gray
            }
            views.setTextViewText(textId, "$name · $label")
            views.setImageViewResource(dotId, dot)
        }

        private fun arcsBitmap(context: Context, mode: Int): Bitmap {
            val density = context.resources.displayMetrics.density
            val w = (180 * density).toInt().coerceAtLeast(1)
            val h = (70 * density).toInt().coerceAtLeast(1)
            val view = BridgeArcsView(context)
            view.setMode(mode)
            view.measure(
                View.MeasureSpec.makeMeasureSpec(
                    w, View.MeasureSpec.EXACTLY
                ),
                View.MeasureSpec.makeMeasureSpec(
                    h, View.MeasureSpec.EXACTLY
                )
            )
            view.layout(0, 0, w, h)
            val bitmap = Bitmap.createBitmap(
                w, h, Bitmap.Config.ARGB_8888
            )
            view.draw(Canvas(bitmap))
            return bitmap
        }

        private fun powerBitmap(
            context: Context, running: Boolean
        ): Bitmap {
            val density = context.resources.displayMetrics.density
            val size = (38 * density).toInt().coerceAtLeast(1)
            val bitmap = Bitmap.createBitmap(
                size, size, Bitmap.Config.ARGB_8888
            )
            val drawable = context
                .getDrawable(R.drawable.ic_power)?.mutate()
            if (drawable != null) {
                drawable.setTint(
                    if (running) {
                        Color.rgb(61, 220, 151)
                    } else {
                        Color.rgb(147, 164, 184)
                    }
                )
                val inset = (8 * density).toInt()
                drawable.setBounds(
                    inset, inset, size - inset, size - inset
                )
                drawable.draw(Canvas(bitmap))
            }
            return bitmap
        }
    }
}
