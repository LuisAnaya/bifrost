package mx.xcv.bifrost

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.VideoView
import org.json.JSONObject
import kotlin.concurrent.thread

/**
 * In-app camera viewer (CAMERA-SPEC.md, "Show on device: this
 * phone"): plays the same HLS the TV gets, with a simple PTZ
 * pad. Starting it also starts the live remux if needed; the
 * stream is shared, so closing the viewer does not stop a TV
 * session using it.
 */
class CameraViewActivity : Activity() {

    private lateinit var video: VideoView
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        status = TextView(this).apply {
            text = "Starting the live stream..."
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(24, 16, 24, 8)
        }
        root.addView(status)
        video = VideoView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        root.addView(video)
        root.addView(ptzPad())
        val close = Button(this).apply {
            text = "Close"
            setOnClickListener { finish() }
        }
        root.addView(close)
        setContentView(root)

        thread {
            val result = CameraClient.execute(
                this,
                JSONObject().put("action", "live_start")
            )
            runOnUiThread {
                if (result.optBoolean("ok")) {
                    val url = result.optString("url", "")
                    status.text = "Live"
                    video.setVideoPath(url)
                    video.start()
                } else {
                    status.text = "Could not start the stream: " +
                        result.optString("error", "unknown error")
                }
            }
        }
    }

    private fun ptzPad(): LinearLayout {
        val pad = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(16, 8, 16, 8)
        }
        for ((label, direction) in listOf(
            "◀" to "left", "▲" to "up", "▼" to "down", "▶" to "right"
        )) {
            pad.addView(Button(this).apply {
                text = label
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
                setOnClickListener {
                    thread {
                        CameraClient.execute(
                            this@CameraViewActivity,
                            JSONObject()
                                .put("action", "ptz_move")
                                .put("direction", direction)
                                .put("seconds", 1.0)
                        )
                    }
                }
            })
        }
        return pad
    }

    override fun onDestroy() {
        try {
            video.stopPlayback()
        } catch (e: Exception) {
            // Already stopped.
        }
        super.onDestroy()
    }
}
