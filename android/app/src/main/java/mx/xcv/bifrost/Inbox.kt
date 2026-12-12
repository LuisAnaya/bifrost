package mx.xcv.bifrost

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.speech.tts.TextToSpeech
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Agent instruction inbox (Phase 1).
 *
 * The user dictates or types an instruction in the app; it travels through
 * the cloud relay as an AES-256-GCM envelope (the same E2E scheme as
 * commands, plaintext JSON {"text": "..."}) to whichever agent holds the
 * relay token. The agent claims it, executes it through the bridge and
 * posts an encrypted reply ({"text": "..."}). This object owns the local
 * history, the settings, and the announcement of replies: spoken aloud via
 * TTS when "read replies aloud" is on, a system notification otherwise.
 *
 * The relay only ever stores ciphertext; the local history holds the
 * user's own text on the user's own device.
 */
object Inbox {

    private const val PREFS = "inbox"
    private const val CHANNEL_ID = "agent_replies"
    private const val MAX_HISTORY = 50

    @Volatile
    var onChange: (() -> Unit)? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsContext: Context? = null
    private var pendingSpeech: String? = null

    // Anti-spam: while a reply is being spoken, further speak requests are
    // ignored instead of stacking up in the TTS queue.
    @Volatile
    private var speaking = false

    @Volatile
    private var speakingKey: String? = null
    private var pendingKey: String? = null

    /** Notified (on a binder thread) whenever speech starts or stops. */
    var onSpeakingChanged: ((Boolean) -> Unit)? = null

    private fun setSpeaking(value: Boolean, key: String? = null) {
        val changed = speaking != value
        speaking = value
        speakingKey = if (value) key else null
        if (changed) onSpeakingChanged?.invoke(value)
    }

    fun isSpeaking(key: String? = null): Boolean =
        speaking && (key == null || speakingKey == key)

    /** Stops the current playback (speaker icon tap while playing). */
    fun stopSpeaking() {
        pendingSpeech = null
        pendingKey = null
        try {
            tts?.stop()
        } catch (e: Exception) {
            // Already stopped.
        }
        setSpeaking(false)
    }

    // --- settings -----------------------------------------------------------

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun masterOn(context: Context): Boolean =
        prefs(context).getBoolean("master", true)

    fun setMaster(context: Context, on: Boolean) =
        prefs(context).edit().putBoolean("master", on).apply()

    fun readAloud(context: Context): Boolean =
        prefs(context).getBoolean("read_aloud", true)

    fun setReadAloud(context: Context, on: Boolean) =
        prefs(context).edit().putBoolean("read_aloud", on).apply()

    fun agentLabel(context: Context): String =
        prefs(context).getString("agent_label", "Agent")?.takeIf { it.isNotBlank() } ?: "Agent"

    fun setAgentLabel(context: Context, label: String) =
        prefs(context).edit().putString("agent_label", label.trim()).apply()

    /** Speech recognition language: "system" or a BCP-47 tag. */
    fun speechLang(context: Context): String =
        prefs(context).getString("speech_lang", "system") ?: "system"

    fun setSpeechLang(context: Context, value: String) =
        prefs(context).edit().putString("speech_lang", value).apply()

    fun speechLangLabel(code: String): String = when (code) {
        "es-MX" -> "Español (México)"
        "en-US" -> "English (US)"
        else -> "System default"
    }

    // --- history --------------------------------------------------------------

    fun history(context: Context): JSONArray {
        val raw = prefs(context).getString("history", null) ?: return JSONArray()
        return try {
            JSONArray(raw)
        } catch (e: Exception) {
            JSONArray()
        }
    }

    private fun saveHistory(context: Context, items: JSONArray) {
        // Keep the newest MAX_HISTORY entries (list is newest first).
        val trimmed = JSONArray()
        for (i in 0 until minOf(items.length(), MAX_HISTORY)) {
            trimmed.put(items.optJSONObject(i) ?: continue)
        }
        prefs(context).edit().putString("history", trimmed.toString()).apply()
    }

    fun clearHistory(context: Context) {
        prefs(context).edit()
            .putString("history", JSONArray().toString())
            .putString("announced", JSONArray().toString())
            .apply()
        onChange?.invoke()
    }

    private fun announcedIds(context: Context): MutableSet<String> {
        val raw = prefs(context).getString("announced", null) ?: return mutableSetOf()
        val set = mutableSetOf<String>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) set.add(arr.optString(i))
        } catch (e: Exception) {
        }
        return set
    }

    private fun saveAnnounced(context: Context, ids: Set<String>) {
        val arr = JSONArray()
        ids.toList().takeLast(MAX_HISTORY).forEach { arr.put(it) }
        prefs(context).edit().putString("announced", arr.toString()).apply()
    }

    // --- sending ----------------------------------------------------------------

    /**
     * Encrypts and posts one instruction. The callback runs on a background
     * thread with (success, error message).
     */
    fun send(context: Context, text: String, callback: (Boolean, String?) -> Unit) {
        val appContext = context.applicationContext
        thread(name = "bifrost-inbox-send") {
            val envelope = RelayCrypto.encrypt(
                appContext, JSONObject().put("text", text).toString()
            )
            if (envelope == null) {
                callback(false, "Set the encryption key in the Relay tab first.")
                return@thread
            }
            try {
                val id = RelayClient.postInstruction(appContext, envelope)
                val items = JSONArray()
                items.put(
                    JSONObject()
                        .put("id", id)
                        .put("text", text)
                        .put("status", "pending")
                        .put("reply", "")
                        .put("ts", System.currentTimeMillis())
                )
                val old = history(appContext)
                for (i in 0 until old.length()) items.put(old.optJSONObject(i) ?: continue)
                saveHistory(appContext, items)
                onChange?.invoke()
                callback(true, null)
            } catch (e: Exception) {
                callback(false, e.message?.take(120) ?: "send failed")
            }
        }
    }

    // --- sync + announce ----------------------------------------------------------

    /**
     * Pulls the relay list, merges statuses and replies into the local
     * history, and announces newly finished replies. Called periodically
     * from the relay loop; safe to call from any background thread.
     */
    fun sync(context: Context) {
        val rows = RelayClient.fetchInstructions(context) ?: return
        val local = history(context)
        val byId = mutableMapOf<String, JSONObject>()
        val order = mutableListOf<String>()
        for (i in 0 until local.length()) {
            val item = local.optJSONObject(i) ?: continue
            byId[item.optString("id")] = item
            order.add(item.optString("id"))
        }
        var changed = false
        val announced = announcedIds(context)
        var announcedChanged = false
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val id = row.optString("id")
            if (id.isEmpty()) continue
            val status = row.optString("status")
            var item = byId[id]
            if (item == null) {
                // An instruction this install has not seen (e.g. after a
                // reinstall): recover its text by decrypting the envelope.
                val payload = row.optJSONObject("payload_enc")
                val plain = payload?.let { RelayCrypto.decrypt(context, it) }
                val text = try {
                    plain?.let { JSONObject(it).optString("text") } ?: ""
                } catch (e: Exception) {
                    plain ?: ""
                }
                item = JSONObject()
                    .put("id", id)
                    .put("text", text)
                    .put("status", status)
                    .put("reply", "")
                    .put("ts", System.currentTimeMillis())
                byId[id] = item
                order.add(0, id)
                changed = true
            }
            if (item.optString("status") != status) {
                item.put("status", status)
                changed = true
            }
            val replyEnc = row.optJSONObject("reply_enc")
            if (replyEnc != null && item.optString("reply").isEmpty()) {
                val plain = RelayCrypto.decrypt(context, replyEnc)
                val replyText = try {
                    plain?.let { JSONObject(it).optString("text") } ?: ""
                } catch (e: Exception) {
                    plain ?: ""
                }
                if (!replyText.isNullOrEmpty()) {
                    item.put("reply", replyText)
                    changed = true
                }
            }
            // Announce each finished reply exactly once.
            if ((status == "done" || status == "failed") &&
                item.optString("reply").isNotEmpty() && id !in announced
            ) {
                announced.add(id)
                announcedChanged = true
                if (masterOn(context)) {
                    if (readAloud(context)) speak(context, item.optString("reply"))
                    else notifyReply(context, item.optString("reply"))
                }
            }
        }
        if (changed) {
            val merged = JSONArray()
            val seen = mutableSetOf<String>()
            for (id in order) {
                if (seen.add(id)) byId[id]?.let { merged.put(it) }
            }
            saveHistory(context, merged)
            onChange?.invoke()
        }
        if (announcedChanged) saveAnnounced(context, announced)
    }

    // --- speech out -----------------------------------------------------------------

    fun speak(context: Context, text: String, key: String? = null) {
        // One voice at a time: a tap (or an arrival announcement) while a
        // reply is already being spoken, or queued behind TTS init, is
        // dropped instead of queued. Spamming the speaker button can no
        // longer stack repeated readings.
        if (speaking || pendingSpeech != null) return
        val appContext = context.applicationContext
        ttsContext = appContext
        if (tts == null) {
            pendingSpeech = text
            pendingKey = key
            tts = TextToSpeech(appContext) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) {
                    pendingSpeech?.let { speakNow(it, pendingKey) }
                    pendingSpeech = null
                    pendingKey = null
                } else {
                    pendingSpeech = null
                    pendingKey = null
                }
            }
            tts?.setOnUtteranceProgressListener(object :
                android.speech.tts.UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    setSpeaking(true, speakingKey)
                }

                override fun onDone(utteranceId: String?) {
                    setSpeaking(false)
                }

                @Deprecated("Deprecated in the framework")
                override fun onError(utteranceId: String?) {
                    setSpeaking(false)
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    setSpeaking(false)
                }
            })
            return
        }
        if (ttsReady) speakNow(text, key) else {
            pendingSpeech = text
            pendingKey = key
        }
    }

    private fun speakNow(text: String, key: String? = null) {
        // The voice obeys the same language pick as the recognizer:
        // an explicit selection wins, "system" follows the device locale.
        val ctx = ttsContext
        if (ctx != null) {
            val lang = speechLang(ctx)
            tts?.language = if (lang != "system") {
                Locale.forLanguageTag(lang)
            } else {
                Locale.getDefault()
            }
        }
        setSpeaking(true, key)
        val result = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "bifrost-reply")
        if (result != TextToSpeech.SUCCESS) setSpeaking(false)
    }

    // --- notifications ----------------------------------------------------------------

    private fun notifyReply(context: Context, text: String) {
        try {
            val manager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID, "Agent replies", NotificationManager.IMPORTANCE_DEFAULT
                    )
                )
            }
            val label = agentLabel(context)
            val notification = Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("$label replied")
                .setContentText(text.take(120))
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .build()
            manager.notify((System.currentTimeMillis() % 100000).toInt(), notification)
        } catch (e: Exception) {
            // Notifications are best-effort; the reply is in the history.
        }
    }
}
