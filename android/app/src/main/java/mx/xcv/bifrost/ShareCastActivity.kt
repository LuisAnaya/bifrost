package mx.xcv.bifrost

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * Share-sheet target: "Cast to TV". Another app shares a video
 * file or a link here; this activity hands it to the same
 * CastClient the bridge uses and reports the outcome on a small
 * card, then closes itself on success.
 *
 * A shared link is either a YouTube URL (played through the
 * lounge flow by video id) or a direct media URL (loaded on the
 * Default Media Receiver). A shared file is served to the
 * receiver by MediaServer over the LAN and loaded the same way.
 */
class ShareCastActivity : Activity() {

    private val bg = Color.rgb(11, 14, 19)
    private val cardFill = Color.rgb(16, 21, 29)
    private val cardStroke = Color.rgb(42, 52, 68)
    private val textPrimary = Color.rgb(234, 242, 250)
    private val textSecondary = Color.rgb(147, 164, 184)
    private val accent = Color.rgb(56, 225, 255)
    private val green = Color.rgb(61, 220, 151)
    private val red = Color.rgb(255, 107, 122)

    private lateinit var statusView: TextView
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action != Intent.ACTION_SEND) {
            finish()
            return
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(cardFill)
                setStroke(2, cardStroke)
                cornerRadius = 32f
            }
            setPadding(56, 48, 56, 48)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        card.addView(TextView(this).apply {
            text = "Bifröst"
            setTextColor(accent)
            textSize = 15f
        })
        statusView = TextView(this).apply {
            text = "Preparing…"
            setTextColor(textPrimary)
            textSize = 18f
            setPadding(0, 16, 0, 8)
        }
        card.addView(statusView)
        card.addView(TextView(this).apply {
            text = "Casting to your TV"
            setTextColor(textSecondary)
            textSize = 14f
        })
        val close = Button(this).apply {
            text = "Close"
            setOnClickListener { finish() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 32 }
        }
        card.addView(close)
        root.addView(card)
        setContentView(root)

        thread(isDaemon = true, name = "bifrost-share-cast") {
            runCast()
        }
    }

    private fun runCast() {
        try {
            val body = buildCastBody()
            val result = CastClient.execute(applicationContext, body)
            if (result.optBoolean("ok")) {
                showStatus("Playing on your TV", green, autoClose = true)
            } else {
                showStatus(
                    "Could not cast: " +
                        result.optString("error", "unknown error"),
                    red,
                    autoClose = false
                )
            }
        } catch (e: Exception) {
            showStatus(
                "Could not cast: " + (e.message ?: "unknown error"),
                red,
                autoClose = false
            )
        }
    }

    private fun buildCastBody(): JSONObject {
        val stream: Uri? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        if (stream != null) {
            require(stream.scheme == "content") { "only content:// shared files are supported" }
            require(stream.authority != packageName && stream.authority?.startsWith("$packageName.") != true) { "sharing this app's private content is not supported" }
            showStatus("Serving the file to your TV…", textPrimary, false)
            val url = MediaServer.serve(applicationContext, stream)
            val mime = contentResolver.getType(stream) ?: "video/mp4"
            return JSONObject()
                .put("action", "load")
                .put("content_id", url)
                .put("content_type", mime)
        }
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)
            ?: intent.getStringExtra(Intent.EXTRA_SUBJECT)
            ?: error("nothing was shared")
        val url = Regex("https?://\\S+").find(text)?.value
            ?.trimEnd('.', ',', ')', '"', '\'')
            ?: error("no link found in the shared text")
        val youtubeId = youtubeIdOf(url)
        if (youtubeId != null) {
            showStatus("Opening YouTube on your TV…", textPrimary, false)
            return JSONObject()
                .put("action", "youtube")
                .put("video_id", youtubeId)
        }
        showStatus("Loading the video on your TV…", textPrimary, false)
        return JSONObject()
            .put("action", "load")
            .put("content_id", url)
            .put("content_type", contentTypeOf(url))
    }

    private fun youtubeIdOf(url: String): String? {
        val uri = try {
            Uri.parse(url)
        } catch (_: Exception) {
            return null
        }
        if (uri.scheme?.lowercase() !in setOf("http", "https")) return null
        val host = uri.host?.lowercase() ?: return null
        if (host !in setOf("youtube.com", "www.youtube.com", "m.youtube.com", "youtu.be")) {
            return null
        }
        val id = when (host) {
            "youtu.be" -> uri.pathSegments.firstOrNull()
            else -> when (uri.path) {
                "/watch" -> uri.getQueryParameter("v")
                else -> uri.pathSegments.let { segments ->
                    if (segments.size >= 2 && segments[0] in setOf("shorts", "live", "embed")) {
                        segments[1]
                    } else null
                }
            }
        }
        return id?.takeIf { Regex("^[A-Za-z0-9_-]{11}$").matches(it) }
    }

    private fun contentTypeOf(url: String): String =
        when (url.substringBefore("?")
            .substringAfterLast(".", "").lowercase()) {
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "mp3" -> "audio/mpeg"
            "m3u8" -> "application/x-mpegURL"
            else -> "video/mp4"
        }

    private fun showStatus(text: String, color: Int, autoClose: Boolean) {
        handler.post {
            if (isFinishing || isDestroyed) return@post
            statusView.text = text
            statusView.setTextColor(color)
            if (autoClose) {
                handler.postDelayed(
                    { if (!isFinishing && !isDestroyed) finish() },
                    2500
                )
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
