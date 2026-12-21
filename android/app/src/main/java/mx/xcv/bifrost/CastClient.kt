package mx.xcv.bifrost

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.util.UUID
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Minimal Google Cast V2 client for the TV's built-in receiver, written
 * against the public protocol (the same one catt and mkchromecast speak)
 * instead of the Google SDK: no Play Services, no app registration, and
 * no new dependency. A CastMessage is a small proto2 message, so its
 * wire format is encoded and decoded by hand below (fields: 1 protocol
 * version, 2 source, 3 destination, 4 namespace, 5 payload type,
 * 6 payload_utf8, 7 payload_binary); frames are a 4-byte big-endian
 * length prefix plus the message bytes.
 *
 * Scope of this client: the receiver namespace (GET_STATUS with the
 * real volume level, mute, control type, running app; SET_VOLUME
 * with the level polled from follow-up status reports until the
 * receiver confirms the new value: on the target TV the first status
 * after a change still shows the previous level; LAUNCH by app id),
 * the media namespace (transport and status of the running Cast
 * session: LOAD, PLAY, PAUSE, SEEK, STOP, GET_STATUS), and YouTube
 * by video id through the MDX lounge flow (launch the YouTube
 * receiver, read its screen id from the MDX namespace, then the
 * lounge HTTP handshake at youtube.com: token, bind, setPlaylist).
 * Media transport controls a Cast session only; native TV apps
 * (Pluto and the like) stay on ADB, as the spec says.
 *
 * The destination is locked: the host is the LAN address of the TV
 * already paired for ADB (the host part of its saved endpoint), the
 * port is always 8009, and the caller cannot supply either. Cast
 * receivers present self-signed certificates and accept local senders
 * without an account or pairing ceremony (that is how Google Home
 * controls them), so the TLS context for this one socket does not
 * chain-verify; the traffic never leaves the home LAN and the target
 * is fixed.
 *
 * One short-lived session per command: CONNECT, the request, read
 * until the answering RECEIVER_STATUS (answering heartbeat PINGs with
 * PONGs on the way), CLOSE. Both transports share this executor:
 * BridgeServer exposes POST /cast, RelayClient dispatches kind "cast".
 *
 * Body: {"action":"volume_get"} | {"action":"status"} |
 * {"action":"volume_set","level":0.65} |
 * {"action":"launch","app_id":"..."} |
 * {"action":"media_status"} | {"action":"play"} | {"action":"pause"} |
 * {"action":"stop"} | {"action":"seek","position_s":120} |
 * {"action":"load","content_id":"https://.../movie.mp4"} |
 * {"action":"youtube","video_id":"dQw4w9WgXcQ"}.
 * Volume answers carry the values the receiver itself reported:
 * {"ok":true,"level":0.65,"muted":false,"control":"absolute"}.
 * Media answers carry the session's own report: player_state,
 * current_time, duration, content_id and title when present.
 */
object CastClient {

    private const val CAST_PORT = 8009
    private const val NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
    private const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
    private const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
    private const val NS_MEDIA = "urn:x-cast:com.google.cast.media"
    private const val NS_MDX = "urn:x-cast:com.google.youtube.mdx"
    private const val YOUTUBE_APP_ID = "233637DE"
    private const val DEFAULT_MEDIA_RECEIVER = "CC1AD845"
    private const val LOUNGE_TOKEN_URL =
        "https://www.youtube.com/api/lounge/pairing/get_lounge_token_batch"
    private const val LOUNGE_BIND_URL =
        "https://www.youtube.com/api/lounge/bc/bind"
    private const val SENDER_ID = "sender-0"
    private const val RECEIVER_ID = "receiver-0"
    private const val CONNECT_TIMEOUT_MS = 6_000
    private const val READ_TIMEOUT_MS = 8_000

    fun execute(context: Context, body: JSONObject): JSONObject {
        val action = body.optString("action")
        val host = castHost(context)
            ?: return error(
                "Cast needs the TV on the local network: the saved TV " +
                    "endpoint is not a LAN address"
            )
        return try {
            when (action) {
                "volume_get", "status" -> Session(host).use { s ->
                    s.connect()
                    val status = s.requestStatus()
                        ?: return error("the receiver did not report its status")
                    statusResult(status, includeApp = action == "status")
                }
                "volume_set" -> {
                    if (!body.has("level")) {
                        return error("volume_set needs a level between 0 and 1")
                    }
                    val level = body.optDouble("level", -1.0)
                    if (level < 0.0 || level > 1.0) {
                        return error("volume_set needs a level between 0 and 1")
                    }
                    Session(host).use { s ->
                        s.connect()
                        s.setVolume(level)
                        // This receiver's first status after a SET_VOLUME
                        // still reports the level from BEFORE the change;
                        // the new level only shows up a moment later
                        // (verified live on the target TV). Poll the
                        // status until it reports the requested level or
                        // the budget runs out, and answer with the
                        // freshest report either way: the level in the
                        // answer is always the receiver's own, never an
                        // echo of the request.
                        var status = s.awaitStatus() ?: s.requestStatus()
                        val deadline = System.currentTimeMillis() + 6_000
                        while (status != null &&
                            System.currentTimeMillis() < deadline
                        ) {
                            val reported = status.optJSONObject("volume")
                                ?.optDouble("level", -1.0) ?: -1.0
                            if (kotlin.math.abs(reported - level) <= 0.01) {
                                break
                            }
                            Thread.sleep(600)
                            status = s.requestStatus() ?: status
                        }
                        status ?: return error(
                            "the receiver did not confirm the volume"
                        )
                        statusResult(status, includeApp = false)
                    }
                }
                "launch" -> {
                    val appId = body.optString("app_id", "")
                    if (appId.isEmpty()) return error("launch needs an app_id")
                    Session(host).use { s ->
                        s.connect()
                        val failure = s.launch(appId)
                        when {
                            failure == null -> {
                                val status = s.awaitStatus()
                                val res = JSONObject().put("ok", true)
                                    .put("app_id", appId)
                                if (status != null) {
                                    val app = runningApp(status)
                                    if (app != null) {
                                        res.put(
                                            "app_name",
                                            app.optString("displayName", "")
                                        )
                                    }
                                }
                                res
                            }
                            failure == "no answer" -> error(
                                "the receiver did not answer the launch"
                            )
                            failure.startsWith("refused:") -> error(
                                "launch $failure"
                            )
                            else -> error("launch failed: $failure")
                        }
                    }
                }
                "media_status" -> Session(host).use { s ->
                    s.connect()
                    val found = mediaSession(s)
                        ?: return error(
                            "no active Cast media session " +
                                "(media transport controls a Cast session, " +
                                "not the TV's native apps)"
                        )
                    mediaResult(found.second, found.first)
                }
                "play", "pause", "stop" -> Session(host).use { s ->
                    s.connect()
                    val found = mediaSession(s)
                        ?: return error("no active Cast media session to $action")
                    val (app, entry) = found
                    val cmd = JSONObject()
                        .put("type", action.uppercase())
                        .put("mediaSessionId", entry.optInt("mediaSessionId"))
                    val resp = s.mediaCommand(
                        app.optString("transportId"), cmd,
                        setOf("MEDIA_STATUS", "INVALID_REQUEST"), 10_000
                    )
                    mediaCommandResult(resp, app)
                }
                "seek" -> {
                    if (!body.has("position_s")) {
                        return error("seek needs position_s (seconds)")
                    }
                    val pos = body.optDouble("position_s", -1.0)
                    if (pos < 0.0) return error("seek needs position_s >= 0")
                    Session(host).use { s ->
                        s.connect()
                        val found = mediaSession(s)
                            ?: return error("no active Cast media session to seek")
                        val (app, entry) = found
                        val cmd = JSONObject()
                            .put("type", "SEEK")
                            .put("mediaSessionId", entry.optInt("mediaSessionId"))
                            .put("currentTime", pos)
                            .put("resumeState", "PLAYBACK_START")
                        val resp = s.mediaCommand(
                            app.optString("transportId"), cmd,
                            setOf("MEDIA_STATUS", "INVALID_REQUEST"), 10_000
                        )
                        mediaCommandResult(resp, app)
                    }
                }
                "load" -> {
                    val contentId = body.optString("content_id", "")
                    if (contentId.isEmpty()) {
                        return error("load needs a content_id (the media URL)")
                    }
                    val contentType =
                        body.optString("content_type", "video/mp4")
                    Session(host).use { s ->
                        s.connect()
                        var app = runningApp(
                            s.requestStatus()
                                ?: return error("the receiver did not report its status")
                        )
                        if (app?.optString("appId") !=
                            DEFAULT_MEDIA_RECEIVER
                        ) {
                            // LOAD always targets the Default Media
                            // Receiver: it is the app that plays an
                            // arbitrary URL. Sending a foreign LOAD to
                            // whatever app happens to be in front (the
                            // YouTube receiver, say) wedges that app's
                            // session instead of playing the media
                            // (verified live). Launching the DMR
                            // supersedes the running app.
                            val failure = s.launch(DEFAULT_MEDIA_RECEIVER)
                            if (failure != null &&
                                failure.startsWith("refused:")
                            ) {
                                return error(
                                    "could not start the media receiver: $failure"
                                )
                            }
                            // "no answer" may just be a slow start;
                            // the poll below decides.
                            val deadline =
                                System.currentTimeMillis() + 12_000
                            app = null
                            while (System.currentTimeMillis() < deadline) {
                                Thread.sleep(700)
                                val st = s.requestStatus() ?: break
                                val candidate = runningApp(st)
                                if (candidate?.optString("appId") ==
                                    DEFAULT_MEDIA_RECEIVER
                                ) {
                                    app = candidate
                                    break
                                }
                            }
                            if (app == null) {
                                return error("the media receiver did not come up")
                            }
                        }
                        val transportId = app.optString("transportId", "")
                        if (transportId.isEmpty()) {
                            return error("the running app reports no transport")
                        }
                        s.connectApp(transportId)
                        val load = JSONObject()
                            .put("type", "LOAD")
                            .put("sessionId", app.optString("sessionId", ""))
                            .put(
                                "media", JSONObject()
                                    .put("contentId", contentId)
                                    .put("contentType", contentType)
                                    .put("streamType", "BUFFERED")
                                    .put("metadata", JSONObject())
                            )
                            .put("autoplay", true)
                            .put("currentTime", 0)
                            .put("customData", JSONObject())
                        s.sendMedia(transportId, load)
                        var resp = s.awaitMediaSettled(transportId, 30_000)
                        val settled = resp
                            ?.optJSONArray("status")?.optJSONObject(0)
                        if (resp?.optString("type") == "MEDIA_STATUS" &&
                            settled != null &&
                            settled.optString("idleReason") == "ERROR"
                        ) {
                            return error(
                                "load failed inside the receiver " +
                                    "(idleReason ERROR): it could not " +
                                    "fetch or play the content"
                            )
                        }
                        if (resp?.optString("type") == "MEDIA_STATUS" &&
                            settled != null &&
                            settled.optString("playerState") == "PLAYING"
                        ) {
                            // Observation window: keep this session
                            // attached ~10 s and answer with the
                            // freshest status. On the target TV a
                            // sender-owned media session is reaped
                            // when the sender disconnects, so a load
                            // only proves itself if the position
                            // advances while observed; the answer's
                            // current_time is the last one seen.
                            val observeDeadline =
                                System.currentTimeMillis() + 10_000
                            while (System.currentTimeMillis() <
                                observeDeadline
                            ) {
                                val next = s.awaitMessage(
                                    NS_MEDIA,
                                    setOf("MEDIA_STATUS"),
                                    observeDeadline -
                                        System.currentTimeMillis()
                                ) ?: break
                                val entry = next.optJSONArray("status")
                                    ?.optJSONObject(0) ?: break
                                resp = next
                                if (entry.has("idleReason")) break
                            }
                        }
                        mediaCommandResult(resp, app)
                    }
                }
                "youtube" -> {
                    val videoId = body.optString("video_id", "").trim()
                    if (videoId.isEmpty()) return error("youtube needs a video_id")
                    Session(host).use { s ->
                        s.connect()
                        var app = runningApp(
                            s.requestStatus()
                                ?: return error("the receiver did not report its status")
                        )
                        if (app?.optString("appId") != YOUTUBE_APP_ID) {
                            val failure = s.launch(YOUTUBE_APP_ID)
                            if (failure != null &&
                                failure.startsWith("refused:")
                            ) {
                                return error("youtube launch $failure")
                            }
                            // "no answer" may just be a slow cold
                            // start; the poll below decides.
                            val deadline =
                                System.currentTimeMillis() + 12_000
                            app = null
                            while (System.currentTimeMillis() < deadline) {
                                Thread.sleep(700)
                                val st = s.requestStatus() ?: break
                                val candidate = runningApp(st)
                                if (candidate?.optString("appId") ==
                                    YOUTUBE_APP_ID
                                ) {
                                    app = candidate
                                    break
                                }
                            }
                            if (app == null) {
                                return error("the YouTube receiver did not come up")
                            }
                        }
                        val transportId = app.optString("transportId", "")
                        if (transportId.isEmpty()) {
                            return error("the YouTube app reports no transport")
                        }
                        s.connectApp(transportId)
                        val screenId = s.mdxScreenId(transportId)
                            ?: return error(
                                "youtube stage mdx: the YouTube receiver " +
                                    "did not report a screen id"
                            )
                        val (token, tokenDiag) = loungeToken(screenId)
                        if (token == null) {
                            return error(
                                "youtube stage token: $tokenDiag"
                            )
                        }
                        val (bound, bindDiag) = loungeBind(token)
                        if (bound == null) {
                            return error("youtube stage bind: $bindDiag")
                        }
                        val (queued, queueDiag) = loungeQueue(
                            bound.first, bound.second, token, videoId
                        )
                        if (!queued) {
                            return error("youtube stage queue: $queueDiag")
                        }
                        JSONObject().put("ok", true)
                            .put("action", "youtube")
                            .put("video_id", videoId)
                            .put("app_id", YOUTUBE_APP_ID)
                    }
                }
                else -> error("unknown cast action: $action")
            }
        } catch (e: Exception) {
            error("cast failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun error(message: String): JSONObject =
        JSONObject().put("ok", false).put("error", message)

    /**
     * The Cast host is the host part of the TV's saved ADB endpoint,
     * and only when it is a private LAN address: a Tailscale or public
     * address cannot be the receiver across the room, and the neutral
     * example endpoint of a fresh install must not be dialed either
     * (it is a private address but nothing is paired there; in that
     * case the connect simply fails, which is reported as such).
     */
    private fun castHost(context: Context): String? {
        val host = Connections.tvEndpoint(context).substringBefore(":")
        val ip = try {
            InetAddress.getByName(host)
        } catch (e: Exception) {
            return null
        }
        if (ip !is Inet4Address) return null
        val b = ip.address.map { it.toInt() and 0xFF }
        val privateLan = b[0] == 10 ||
            (b[0] == 172 && b[1] in 16..31) ||
            (b[0] == 192 && b[1] == 168)
        return if (privateLan) host else null
    }

    /** The volume block of a RECEIVER_STATUS payload, as the bridge answer. */
    private fun statusResult(status: JSONObject, includeApp: Boolean): JSONObject {
        val volume = status.optJSONObject("volume")
            ?: return error("the receiver status has no volume block")
        val res = JSONObject()
            .put("ok", true)
            .put("level", volume.optDouble("level", -1.0))
            .put("muted", volume.optBoolean("muted", false))
            .put("control", volume.optString("controlType", ""))
        if (includeApp) {
            val app = runningApp(status)
            if (app != null) {
                res.put("app_id", app.optString("appId", ""))
                    .put("app_name", app.optString("displayName", ""))
                    .put("app_status", app.optString("statusText", ""))
            }
            if (status.has("isActiveInput")) {
                res.put("active_input", status.optBoolean("isActiveInput"))
            }
            if (status.has("isStandBy")) {
                res.put("standby", status.optBoolean("isStandBy"))
            }
        }
        return res
    }

    private fun runningApp(status: JSONObject): JSONObject? {
        val apps = status.optJSONArray("applications") ?: return null
        return if (apps.length() > 0) apps.optJSONObject(0) else null
    }

    /**
     * Resolve the running Cast app and its current media session entry
     * (status[0] of a media GET_STATUS): the pair every transport
     * command needs. Null when no app runs, the app has no transport,
     * or no media session is active on it.
     */
    private fun mediaSession(s: Session): Pair<JSONObject, JSONObject>? {
        val status = s.requestStatus() ?: return null
        val app = runningApp(status) ?: return null
        val transportId = app.optString("transportId", "")
        if (transportId.isEmpty()) return null
        s.connectApp(transportId)
        val payload = s.requestMediaStatus(transportId) ?: return null
        val entry = payload.optJSONArray("status")?.optJSONObject(0)
            ?: return null
        return app to entry
    }

    /** A media status entry as the bridge answer. */
    private fun mediaResult(entry: JSONObject, app: JSONObject?): JSONObject {
        val res = JSONObject().put("ok", true)
            .put("player_state", entry.optString("playerState", ""))
        if (entry.has("currentTime")) {
            res.put("current_time", entry.optDouble("currentTime"))
        }
        val media = entry.optJSONObject("media")
        if (media != null) {
            if (media.has("duration")) {
                res.put("duration", media.optDouble("duration"))
            }
            val contentId = media.optString("contentId", "")
            if (contentId.isNotEmpty()) res.put("content_id", contentId)
            val title = media.optJSONObject("metadata")
                ?.optString("title", "") ?: ""
            if (title.isNotEmpty()) res.put("title", title)
        }
        if (entry.has("idleReason")) {
            res.put("idle_reason", entry.optString("idleReason", ""))
        }
        if (app != null) {
            res.put("app_id", app.optString("appId", ""))
                .put("app_name", app.optString("displayName", ""))
        }
        return res
    }

    /** Interpret the answer to a media-namespace command. */
    private fun mediaCommandResult(
        resp: JSONObject?, app: JSONObject
    ): JSONObject {
        if (resp == null) {
            return error("the receiver did not answer the media command")
        }
        return when (resp.optString("type")) {
            "MEDIA_STATUS" -> {
                val entry = resp.optJSONArray("status")?.optJSONObject(0)
                if (entry == null) {
                    // An empty status after STOP means the session ended.
                    JSONObject().put("ok", true)
                        .put("player_state", "IDLE")
                        .put("note", "the media session has ended")
                } else {
                    mediaResult(entry, app)
                }
            }
            "INVALID_REQUEST" -> error(
                "media command refused: " +
                    resp.optString("reason", "invalid request")
            )
            "LOAD_FAILED" -> error(
                // The raw payload is the diagnosis: its fields (a
                // detailed error code, an item id) say why the
                // receiver refused the media.
                "load failed: " + resp.toString().take(220)
            )
            else -> error(
                "unexpected media answer: " + resp.optString("type")
            )
        }
    }

    // --- YouTube lounge (MDX) handshake, over HTTPS from the phone ------
    //
    // The same public flow open-source senders use: the YouTube
    // receiver publishes a screen id on the MDX namespace; a lounge
    // token is issued for that screen; a bind call opens a lounge
    // session (SID + gsession id); a setPlaylist command on the bound
    // session queues the video. Each stage is reported separately so
    // a failure names where the flow broke.

    private fun enc(value: String): String =
        URLEncoder.encode(value, "UTF-8")

    private fun httpForm(
        url: String,
        headers: Map<String, String>,
        fields: List<Pair<String, String>>
    ): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        conn.doOutput = true
        conn.setRequestProperty(
            "Content-Type", "application/x-www-form-urlencoded"
        )
        for ((k, v) in headers) conn.setRequestProperty(k, v)
        val body = fields.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) {
            conn.inputStream
        } else {
            conn.errorStream
        }
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        return code to text
    }

    /** A short diagnostic for a failed lounge stage. */
    private fun diag(code: Int, text: String): String {
        val snippet = text.replace('\n', ' ').trim().take(160)
        return "HTTP $code${if (snippet.isEmpty()) "" else ": $snippet"}"
    }

    /** (token, diag): the lounge token for a screen, or why not. */
    private fun loungeToken(screenId: String): Pair<String?, String> {
        val (code, text) = try {
            httpForm(
                LOUNGE_TOKEN_URL, emptyMap(),
                listOf("screen_ids" to screenId)
            )
        } catch (e: Exception) {
            return null to "network: ${e.message ?: e.javaClass.simpleName}"
        }
        if (code !in 200..299) return null to diag(code, text)
        val screens = try {
            JSONObject(text).optJSONArray("screens")
        } catch (e: Exception) {
            null
        } ?: return null to "unparsable token answer: ${diag(code, text)}"
        val token = screens.optJSONObject(0)
            ?.optString("loungeToken", "") ?: ""
        return if (token.isEmpty()) {
            null to "no token in the answer: ${diag(code, text)}"
        } else {
            token to ""
        }
    }

    /** (SID + gsession, diag): bind a lounge session, or why not. */
    private fun loungeBind(
        token: String
    ): Pair<Pair<String, String>?, String> {
        // The bind shape mirrors the one open-source senders (casttube)
        // use against the live service: fixed BIND data, the session
        // counters as URL params (RID 0, VER 8, CVER 1). Deviating
        // from it earns a plain HTTP 400 INVALID_REQUEST (verified).
        val url = "$LOUNGE_BIND_URL?RID=0&VER=8&CVER=1"
        val fields = listOf(
            "device" to "REMOTE_CONTROL",
            "id" to "aaaaaaaaaaaaaaaaaaaaaaaaaa",
            "name" to "Python",
            "mdx-version" to "3",
            "pairing_type" to "cast",
            "app" to "android-phone-13.14.55"
        )
        val headers = mapOf(
            "X-YouTube-LoungeId-Token" to token,
            "origin" to "https://www.youtube.com/"
        )
        val (code, text) = try {
            httpForm(url, headers, fields)
        } catch (e: Exception) {
            return null to "network: ${e.message ?: e.javaClass.simpleName}"
        }
        if (code !in 200..299) return null to diag(code, text)
        // The bind answer is a byte-count line followed by a JSON
        // array; the session ids are extracted with the same regexes
        // the open-source senders use ("c" carries the SID, "S" the
        // gsession id).
        val sid = Regex(""""c","(.*?)",""").find(text)?.groupValues?.get(1)
        val gsession = Regex(""""S","(.*?)"]""").find(text)?.groupValues?.get(1)
        return if (sid != null && gsession != null) {
            (sid to gsession) to ""
        } else {
            null to "no session in the bind answer: ${diag(code, text)}"
        }
    }

    /** (queued, diag): setPlaylist on the bound lounge session. */
    private fun loungeQueue(
        sid: String, gsession: String, token: String, videoId: String
    ): Pair<Boolean, String> {
        // Same casttube shape as the bind: after a bind at RID 0 the
        // first session request goes at RID 1, and the req0_ prefix
        // applies to the underscore keys only (count stays bare).
        val url = LOUNGE_BIND_URL +
            "?SID=${enc(sid)}&gsessionid=${enc(gsession)}" +
            "&RID=1&VER=8&CVER=1"
        val fields = listOf(
            "count" to "1",
            "req0_listId" to "",
            "req0__sc" to "setPlaylist",
            "req0_currentTime" to "0",
            "req0_currentIndex" to "-1",
            "req0_audioOnly" to "false",
            "req0_videoId" to videoId
        )
        val headers = mapOf(
            "X-YouTube-LoungeId-Token" to token,
            "origin" to "https://www.youtube.com/"
        )
        val (code, text) = try {
            httpForm(url, headers, fields)
        } catch (e: Exception) {
            return false to "network: ${e.message ?: e.javaClass.simpleName}"
        }
        return if (code in 200..299) {
            true to ""
        } else {
            false to diag(code, text)
        }
    }

    // --- one command session ---------------------------------------------

    private class Session(host: String) : Closeable {
        private val socket: SSLSocket
        private val out: OutputStream
        private val inp: InputStream
        private var requestId = 0

        init {
            val trustAll = object : X509TrustManager {
                override fun checkClientTrusted(
                    chain: Array<out X509Certificate>?, authType: String?
                ) = Unit

                override fun checkServerTrusted(
                    chain: Array<out X509Certificate>?, authType: String?
                ) = Unit

                override fun getAcceptedIssuers(): Array<X509Certificate> =
                    emptyArray()
            }
            val ctx = SSLContext.getInstance("TLS")
            ctx.init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
            socket = ctx.socketFactory.createSocket() as SSLSocket
            socket.connect(InetSocketAddress(host, CAST_PORT), CONNECT_TIMEOUT_MS)
            socket.soTimeout = READ_TIMEOUT_MS
            out = socket.getOutputStream()
            inp = socket.getInputStream()
            socket.startHandshake()
        }

        fun connect() {
            send(NS_CONNECTION, RECEIVER_ID, JSONObject().put("type", "CONNECT"))
        }

        /** Ask for the status and wait for the RECEIVER_STATUS answer. */
        fun requestStatus(): JSONObject? {
            val id = ++requestId
            send(
                NS_RECEIVER, RECEIVER_ID,
                JSONObject().put("type", "GET_STATUS").put("requestId", id)
            )
            return awaitStatus()
        }

        fun setVolume(level: Double) {
            val id = ++requestId
            send(
                NS_RECEIVER, RECEIVER_ID,
                JSONObject().put("type", "SET_VOLUME")
                    .put("requestId", id)
                    .put("volume", JSONObject().put("level", level))
            )
        }

        /**
         * Returns null when a RECEIVER_STATUS confirms the launch, a
         * "refused: ..." string for an explicit LAUNCH_ERROR /
         * INVALID_REQUEST, or "no answer" when the deadline passes in
         * silence. A cold app can take longer than one socket read to
         * answer, so read timeouts inside the window are not failures;
         * callers that poll for the app afterwards may treat "no
         * answer" as "still starting" instead of giving up.
         */
        fun launch(appId: String): String? {
            val id = ++requestId
            send(
                NS_RECEIVER, RECEIVER_ID,
                JSONObject().put("type", "LAUNCH")
                    .put("requestId", id)
                    .put("appId", appId)
            )
            val deadline = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < deadline) {
                val msg = try {
                    readMessage()
                } catch (e: SocketTimeoutException) {
                    continue
                } ?: return "the receiver closed the connection"
                if (msg.namespace != NS_RECEIVER || msg.payload == null) continue
                when (msg.payload.optString("type")) {
                    "RECEIVER_STATUS" -> return null
                    "LAUNCH_ERROR" -> return "refused: " + msg.payload.optString(
                        "reason", "launch error"
                    )
                    "INVALID_REQUEST" -> return "refused: " + msg.payload.optString(
                        "reason", "invalid request"
                    )
                }
            }
            return "no answer"
        }

        /** CONNECT to a running app's transport (media, MDX). */
        fun connectApp(transportId: String) {
            send(
                NS_CONNECTION, transportId,
                JSONObject().put("type", "CONNECT")
            )
        }

        /** Media GET_STATUS to the app's transport; returns the payload. */
        fun requestMediaStatus(transportId: String): JSONObject? {
            send(
                NS_MEDIA, transportId,
                JSONObject().put("type", "GET_STATUS")
                    .put("requestId", ++requestId)
            )
            return awaitMessage(
                NS_MEDIA, setOf("MEDIA_STATUS"), READ_TIMEOUT_MS.toLong()
            )
        }

        /**
         * Send a media-namespace payload (the requestId is assigned
         * here) without waiting for the answer.
         */
        fun sendMedia(transportId: String, payload: JSONObject) {
            payload.put("requestId", ++requestId)
            send(NS_MEDIA, transportId, payload)
        }

        /**
         * Send a media-namespace command (the requestId is assigned
         * here) and return the first answering payload of the given
         * types, or null on timeout/EOF.
         */
        fun mediaCommand(
            transportId: String,
            payload: JSONObject,
            awaitTypes: Set<String>,
            timeoutMs: Long
        ): JSONObject? {
            sendMedia(transportId, payload)
            return awaitMessage(NS_MEDIA, awaitTypes, timeoutMs)
        }

        /**
         * After a LOAD, keep reading MEDIA_STATUS answers until the
         * session settles: PLAYING or PAUSED, or an idleReason
         * explaining a failure (ERROR, CANCELLED, ...). The first
         * statuses after a LOAD are transient (an IDLE entry with no
         * duration, then BUFFERING); answering on BUFFERING would
         * report success for a session this receiver may still reap
         * or fail, and only a session that reached PLAYING while the
         * sender is attached proves the load took. Returns the
         * settling payload (or a LOAD_FAILED / INVALID_REQUEST
         * answer, or the last status seen when the budget runs out).
         */
        fun awaitMediaSettled(
            transportId: String, timeoutMs: Long
        ): JSONObject? {
            val deadline = System.currentTimeMillis() + timeoutMs
            var last: JSONObject? = null
            while (System.currentTimeMillis() < deadline) {
                val remaining = deadline - System.currentTimeMillis()
                val msg = awaitMessage(
                    NS_MEDIA,
                    setOf("MEDIA_STATUS", "LOAD_FAILED", "INVALID_REQUEST"),
                    remaining
                ) ?: break
                if (msg.optString("type") != "MEDIA_STATUS") return msg
                last = msg
                val entry = msg.optJSONArray("status")?.optJSONObject(0)
                    ?: return msg
                val state = entry.optString("playerState", "")
                if (state == "PLAYING" || state == "PAUSED" ||
                    entry.has("idleReason")
                ) {
                    return msg
                }
            }
            return last
        }

        /**
         * Ask the YouTube app for its MDX session status and extract
         * the lounge screen id. The id may sit at the top level of the
         * answer, under "data", or deeper; the regex over the raw
         * payload is the fallback for shapes not seen yet.
         */
        fun mdxScreenId(transportId: String): String? {
            send(
                NS_MDX, transportId,
                JSONObject().put("type", "getMdxSessionStatus")
            )
            val msg = awaitMessage(
                NS_MDX, setOf("mdxSessionStatus"), 10_000
            ) ?: return null
            val direct = msg.optString("screenId", "")
            if (direct.isNotEmpty()) return direct
            val nested = msg.optJSONObject("data")
                ?.optString("screenId", "") ?: ""
            if (nested.isNotEmpty()) return nested
            return Regex(""""screenId"\s*:\s*"([^"]+)"""")
                .find(msg.toString())?.groupValues?.get(1)
        }

        /**
         * Read frames until a payload of one of [types] arrives on
         * [namespace]; heartbeat PINGs are answered inside readMessage
         * and everything else is skipped. Null on timeout/EOF.
         */
        fun awaitMessage(
            namespace: String, types: Set<String>, timeoutMs: Long
        ): JSONObject? {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val msg = try {
                    readMessage()
                } catch (e: SocketTimeoutException) {
                    continue
                } ?: return null
                if (msg.namespace == namespace && msg.payload != null &&
                    msg.payload.optString("type") in types
                ) {
                    return msg.payload
                }
            }
            return null
        }

        /**
         * Read frames until a RECEIVER_STATUS arrives; heartbeat PINGs
         * are answered with PONGs and everything else is skipped.
         * Returns the payload's status object, or null on timeout/EOF.
         */
        fun awaitStatus(): JSONObject? {
            val deadline = System.currentTimeMillis() + READ_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                val msg = try {
                    readMessage()
                } catch (e: SocketTimeoutException) {
                    return null
                } ?: return null
                if (msg.namespace == NS_RECEIVER && msg.payload != null &&
                    msg.payload.optString("type") == "RECEIVER_STATUS"
                ) {
                    return msg.payload.optJSONObject("status")
                }
            }
            return null
        }

        override fun close() {
            try {
                send(NS_CONNECTION, RECEIVER_ID, JSONObject().put("type", "CLOSE"))
            } catch (e: Exception) {
                // Already gone; nothing to say politely to.
            }
            try {
                socket.close()
            } catch (e: Exception) {
                // Closing must never fail the command.
            }
        }

        // --- CastMessage framing and wire codec ---------------------------

        private data class Message(
            val source: String,
            val namespace: String,
            val payload: JSONObject?
        )

        private fun send(namespace: String, dest: String, payload: JSONObject) {
            val bytes = encodeMessage(namespace, dest, payload.toString())
            synchronized(out) {
                out.write(
                    byteArrayOf(
                        (bytes.size ushr 24).toByte(),
                        (bytes.size ushr 16).toByte(),
                        (bytes.size ushr 8).toByte(),
                        bytes.size.toByte()
                    )
                )
                out.write(bytes)
                out.flush()
            }
        }

        private fun readMessage(): Message? {
            val header = readFully(4) ?: return null
            val len = ((header[0].toInt() and 0xFF) shl 24) or
                ((header[1].toInt() and 0xFF) shl 16) or
                ((header[2].toInt() and 0xFF) shl 8) or
                (header[3].toInt() and 0xFF)
            if (len <= 0 || len > 1_000_000) return null
            val body = readFully(len) ?: return null
            val msg = decodeMessage(body)
            if (msg.namespace == NS_HEARTBEAT && msg.payload != null &&
                msg.payload.optString("type") == "PING"
            ) {
                send(
                    NS_HEARTBEAT, msg.source,
                    JSONObject().put("type", "PONG")
                )
            }
            return msg
        }

        private fun readFully(n: Int): ByteArray? {
            val buf = ByteArray(n)
            var off = 0
            while (off < n) {
                val r = inp.read(buf, off, n - off)
                if (r < 0) {
                    if (off == 0) return null
                    throw EOFException("connection closed mid-frame")
                }
                off += r
            }
            return buf
        }

        private fun encodeMessage(
            namespace: String,
            dest: String,
            payloadUtf8: String
        ): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            fun varint(v: Long) {
                var x = v
                while (true) {
                    if (x < 0x80) {
                        out.write(x.toInt())
                        return
                    }
                    out.write((x and 0x7F or 0x80).toInt())
                    x = x ushr 7
                }
            }
            fun tag(field: Int, wire: Int) = varint(((field shl 3) or wire).toLong())
            fun str(field: Int, value: String) {
                val bytes = value.toByteArray(Charsets.UTF_8)
                tag(field, 2)
                varint(bytes.size.toLong())
                out.write(bytes)
            }
            tag(1, 0); varint(0) // protocol_version = CASTV2_1_0
            str(2, SENDER_ID)
            str(3, dest)
            str(4, namespace)
            tag(5, 0); varint(0) // payload_type = STRING
            str(6, payloadUtf8)
            return out.toByteArray()
        }

        private fun decodeMessage(bytes: ByteArray): Message {
            var pos = 0
            fun varint(): Long {
                var result = 0L
                var shift = 0
                while (pos < bytes.size) {
                    val b = bytes[pos++].toInt() and 0xFF
                    result = result or ((b and 0x7F).toLong() shl shift)
                    if (b and 0x80 == 0) return result
                    shift += 7
                }
                return result
            }
            var source = ""
            var namespace = ""
            var payloadType = 0
            var payloadText: String? = null
            while (pos < bytes.size) {
                val key = varint()
                val field = (key ushr 3).toInt()
                when ((key and 0x7).toInt()) {
                    0 -> {
                        val v = varint()
                        if (field == 5) payloadType = v.toInt()
                    }
                    2 -> {
                        val len = varint().toInt()
                        if (len < 0 || pos + len > bytes.size) {
                            pos = bytes.size
                            break
                        }
                        val slice = bytes.copyOfRange(pos, pos + len)
                        pos += len
                        when (field) {
                            2 -> source = String(slice, Charsets.UTF_8)
                            4 -> namespace = String(slice, Charsets.UTF_8)
                            6 -> payloadText = String(slice, Charsets.UTF_8)
                        }
                    }
                    1 -> pos += 8
                    5 -> pos += 4
                    else -> pos = bytes.size
                }
            }
            val payload = if (payloadType == 0 && payloadText != null) {
                try {
                    JSONObject(payloadText)
                } catch (e: Exception) {
                    null
                }
            } else {
                null
            }
            return Message(source, namespace, payload)
        }
    }
}
