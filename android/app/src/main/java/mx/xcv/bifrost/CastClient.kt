package mx.xcv.bifrost

import android.content.Context
import org.json.JSONObject
import java.io.Closeable
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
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
 * Scope of this client: the receiver namespace only. GET_STATUS (the
 * real volume level, mute, control type, running app), SET_VOLUME
 * (with the level polled from follow-up status reports until the
 * receiver confirms the new value: on the target TV the first status
 * after a change still shows the previous level), and LAUNCH by app
 * id. Media transport and the YouTube lounge flow build on this
 * session in a later change.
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
 * {"action":"launch","app_id":"..."}.
 * Volume answers carry the values the receiver itself reported:
 * {"ok":true,"level":0.65,"muted":false,"control":"absolute"}.
 */
object CastClient {

    private const val CAST_PORT = 8009
    private const val NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
    private const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
    private const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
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
                        if (failure != null) {
                            error("launch refused: $failure")
                        } else {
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

        /** Returns a refusal reason, or null when the launch was accepted. */
        fun launch(appId: String): String? {
            val id = ++requestId
            send(
                NS_RECEIVER, RECEIVER_ID,
                JSONObject().put("type", "LAUNCH")
                    .put("requestId", id)
                    .put("appId", appId)
            )
            val deadline = System.currentTimeMillis() + READ_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                val msg = readMessage() ?: return "the receiver closed the connection"
                if (msg.namespace != NS_RECEIVER || msg.payload == null) continue
                when (msg.payload.optString("type")) {
                    "RECEIVER_STATUS" -> return null
                    "LAUNCH_ERROR" -> return msg.payload.optString(
                        "reason", "launch error"
                    )
                    "INVALID_REQUEST" -> return msg.payload.optString(
                        "reason", "invalid request"
                    )
                }
            }
            return "the receiver did not answer the launch"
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
