package mx.xcv.bifrost

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * ONVIF camera client (CAMERA-SPEC.md, PR D1): control and
 * snapshots for the one configured camera, hand-rolled SOAP with
 * WS-Security digest auth, no new dependency. The camera host is
 * set once through the configure action and stored like the TV
 * endpoint; its password rides the Keystore-backed secret storage
 * (Connections). Every other action talks only to that host on
 * the ONVIF port, never to a caller-supplied address.
 *
 * Body: {"action":"configure","host":"192.168.1.50","password":"..."}
 *     | {"action":"info"} | {"action":"profiles"}
 *     | {"action":"snapshot"} | {"action":"stream_url"}
 *     | {"action":"ptz_move","direction":"left","speed":0.5,"seconds":2}
 *     | {"action":"ptz_stop"} | {"action":"presets"}
 *     | {"action":"goto_preset","preset":"1"}
 * Result: {"ok":true, ...} or {"ok":false,"error":"..."}.
 * Snapshots answer with content_type and data_base64 (JPEG).
 */
object CameraClient {

    private const val ONVIF_PORT = 10080
    private const val CONNECT_TIMEOUT_MS = 6_000
    private const val READ_TIMEOUT_MS = 12_000
    private const val USER = "admin"

    fun execute(context: Context, body: JSONObject): JSONObject {
        val action = body.optString("action")
        if (action == "configure") {
            val host = body.optString("host", "").trim()
            if (!isPrivateLan(host)) {
                return error(
                    "configure needs the camera's LAN address " +
                        "(a private IPv4 like 192.168.1.50)"
                )
            }
            Connections.setCameraHost(context, host)
            val password = body.optString("password", "")
            if (password.isNotEmpty()) {
                Connections.setCameraPassword(context, password)
            }
            return JSONObject().put("ok", true).put("host", host)
        }
        val host = Connections.cameraHost(context)
        if (!isPrivateLan(host)) {
            return error(
                "no camera configured: run the configure action " +
                    "with the camera's LAN address first"
            )
        }
        return try {
            when (action) {
                "info" -> info(context, host)
                "profiles" -> profiles(context, host)
                "snapshot" -> snapshot(context, host)
                "stream_url" -> streamUrl(context, host)
                "show_tv" -> showTv(context, host)
                "show_tv_stills" -> CameraViewer.start(
                    context, rtspUrl(context, host)
                )
                "stop_tv" -> stopTv(context)
                "live_url" -> {
                    val url = HlsLive.playlistUrl(context)
                    if (url == null) {
                        error("the live stream is not running")
                    } else {
                        JSONObject().put("ok", true).put("url", url)
                    }
                }
                "ptz_move" -> ptzMove(context, host, body)
                "ptz_stop" -> ptzStop(context, host)
                "presets" -> presets(context, host)
                "goto_preset" -> gotoPreset(context, host, body)
                else -> error("unknown camera action: $action")
            }
        } catch (e: Exception) {
            error("camera failed: " + (e.message ?: "unknown error"))
        }
    }

    // --- actions --------------------------------------------------------

    private fun info(context: Context, host: String): JSONObject {
        val xml = soap(
            context, deviceUrl(host), "tds",
            "<tds:GetDeviceInformation/>"
        )
        val res = JSONObject().put("ok", true)
        for (field in listOf(
            "Manufacturer", "Model", "FirmwareVersion",
            "SerialNumber", "HardwareId"
        )) {
            val value = tag(xml, field)
            if (value != null) {
                res.put(field.replaceFirstChar { it.lowercase() }, value)
            }
        }
        return res
    }

    private fun profiles(
        context: Context, host: String
    ): JSONObject {
        val xml = soap(
            context, serviceUrl(context, host, "media"), "trt",
            "<trt:GetProfiles/>"
        )
        val tokens = Regex(
            "<(?:\\w+:)?Profiles[^>]*\\stoken=\"([^\"]+)\""
        ).findAll(xml).map { it.groupValues[1] }.toList()
        val names = Regex(
            "<(?:\\w+:)?Profiles[^>]*>(?:(?!</(?:\\w+:)?Profiles>).)*?" +
                "<(?:\\w+:)?Name>([^<]+)",
            RegexOption.DOT_MATCHES_ALL
        ).findAll(xml).map { it.groupValues[1] }.toList()
        val arr = JSONArray()
        tokens.forEachIndexed { i, token ->
            arr.put(
                JSONObject().put("token", token)
                    .put("name", names.getOrNull(i) ?: "")
            )
        }
        return JSONObject().put("ok", true).put("profiles", arr)
    }

    private fun firstProfileToken(context: Context, host: String): String {
        val result = profiles(context, host)
        val arr = result.optJSONArray("profiles")
        if (arr == null || arr.length() == 0) {
            throw IllegalStateException(
                "the camera reported no media profiles"
            )
        }
        return arr.getJSONObject(0).optString("token", "")
    }

    private fun snapshot(context: Context, host: String): JSONObject {
        // First the ONVIF snapshot address; some firmwares
        // advertise one that never answers, so a failure falls
        // back to grabbing a frame from the RTSP stream itself.
        val onvif = runCatching { snapshotViaOnvif(context, host) }
        val bytes = onvif.getOrElse {
            RtspClient.grabJpeg(rtspUrl(context, host))
        }
        return JSONObject()
            .put("ok", true)
            .put("content_type", "image/jpeg")
            .put("data_base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
    }

    private fun snapshotViaOnvif(context: Context, host: String): ByteArray {
        val token = firstProfileToken(context, host)
        val xml = soap(
            context, serviceUrl(context, host, "media"), "trt",
            "<trt:GetSnapshotUri>" +
                "<trt:ProfileToken>$token</trt:ProfileToken>" +
                "</trt:GetSnapshotUri>"
        )
        val uri = tag(xml, "Uri")
            ?: throw IllegalStateException("the camera gave no snapshot address")
        return fetchWithDigest(context, uri)
            ?: throw IllegalStateException("the snapshot download failed")
    }

    private fun rtspUrl(context: Context, host: String): String {
        val token = firstProfileToken(context, host)
        val xml = soap(
            context, serviceUrl(context, host, "media"), "trt",
            "<trt:GetStreamUri>" +
                "<trt:StreamSetup>" +
                "<tt:Stream>RTP-Unicast</tt:Stream>" +
                "<tt:Transport><tt:Protocol>RTSP</tt:Protocol></tt:Transport>" +
                "</trt:StreamSetup>" +
                "<trt:ProfileToken>$token</trt:ProfileToken>" +
                "</trt:GetStreamUri>"
        )
        return tag(xml, "Uri")
            ?: throw IllegalStateException("the camera gave no stream address")
    }

    private fun streamUrl(context: Context, host: String): JSONObject {
        return JSONObject()
            .put("ok", true)
            .put("uri", rtspUrl(context, host))
    }

    /**
     * Live on the TV: start the HLS remux and load its playlist
     * on the TV's Cast receiver. The same URL serves the phone
     * and PC targets (live_url).
     */
    private fun showTv(context: Context, host: String): JSONObject {
        val started = HlsLive.start(context, rtspUrl(context, host))
        if (!started.optBoolean("ok")) return started
        val url = started.optString("url", "")
        val loaded = CastClient.execute(
            context,
            JSONObject()
                .put("action", "load")
                .put("content_id", url)
                .put("content_type", "application/x-mpegURL")
        )
        if (!loaded.optBoolean("ok")) {
            HlsLive.stop(context)
            return loaded
        }
        return JSONObject().put("ok", true).put("url", url)
            .put("mode", "live")
    }

    private fun stopTv(context: Context): JSONObject {
        HlsLive.stop(context)
        CameraViewer.stop(context)
        return JSONObject().put("ok", true)
    }

    private fun ptzMove(
        context: Context, host: String, body: JSONObject
    ): JSONObject {
        val direction = body.optString("direction", "")
        val speed = body.optDouble("speed", 0.5).coerceIn(0.1, 1.0)
        val seconds = body.optInt("seconds", 2).coerceIn(1, 10)
        var x = 0.0
        var y = 0.0
        var z = 0.0
        when (direction) {
            "left" -> x = -speed
            "right" -> x = speed
            "up" -> y = speed
            "down" -> y = -speed
            "zoom_in" -> z = speed
            "zoom_out" -> z = -speed
            else -> return error(
                "ptz_move needs a direction: left, right, up, down, " +
                    "zoom_in or zoom_out"
            )
        }
        val token = firstProfileToken(context, host)
        soap(
            context, serviceUrl(context, host, "ptz"), "tptz",
            "<tptz:ContinuousMove>" +
                "<tptz:ProfileToken>$token</tptz:ProfileToken>" +
                "<tptz:Velocity>" +
                "<tt:PanTilt x=\"$x\" y=\"$y\"/>" +
                "<tt:Zoom x=\"$z\"/>" +
                "</tptz:Velocity>" +
                "<tptz:Timeout>PT${seconds}S</tptz:Timeout>" +
                "</tptz:ContinuousMove>"
        )
        return JSONObject().put("ok", true)
            .put("direction", direction)
            .put("seconds", seconds)
    }

    private fun ptzStop(context: Context, host: String): JSONObject {
        val token = firstProfileToken(context, host)
        soap(
            context, serviceUrl(context, host, "ptz"), "tptz",
            "<tptz:Stop>" +
                "<tptz:ProfileToken>$token</tptz:ProfileToken>" +
                "<tptz:PanTilt>true</tptz:PanTilt>" +
                "<tptz:Zoom>true</tptz:Zoom>" +
                "</tptz:Stop>"
        )
        return JSONObject().put("ok", true)
    }

    private fun presets(context: Context, host: String): JSONObject {
        val token = firstProfileToken(context, host)
        val xml = soap(
            context, serviceUrl(context, host, "ptz"), "tptz",
            "<tptz:GetPresets>" +
                "<tptz:ProfileToken>$token</tptz:ProfileToken>" +
                "</tptz:GetPresets>"
        )
        val arr = JSONArray()
        val blocks = Regex(
            "<(?:\\w+:)?Preset[^>]*\\stoken=\"([^\"]+)\"[^>]*>(.*?)</(?:\\w+:)?Preset>",
            RegexOption.DOT_MATCHES_ALL
        ).findAll(xml)
        for (block in blocks) {
            val name = tag(block.groupValues[2], "Name") ?: ""
            arr.put(
                JSONObject()
                    .put("token", block.groupValues[1])
                    .put("name", name)
            )
        }
        return JSONObject().put("ok", true).put("presets", arr)
    }

    private fun gotoPreset(
        context: Context, host: String, body: JSONObject
    ): JSONObject {
        val preset = body.optString("preset", "").trim()
        if (preset.isEmpty()) {
            return error("goto_preset needs a preset token")
        }
        val token = firstProfileToken(context, host)
        soap(
            context, serviceUrl(context, host, "ptz"), "tptz",
            "<tptz:GotoPreset>" +
                "<tptz:ProfileToken>$token</tptz:ProfileToken>" +
                "<tptz:PresetToken>$preset</tptz:PresetToken>" +
                "</tptz:GotoPreset>"
        )
        return JSONObject().put("ok", true).put("preset", preset)
    }

    // --- ONVIF plumbing -------------------------------------------------

    private fun deviceUrl(host: String): String =
        "http://$host:$ONVIF_PORT/onvif/device_service"

    /**
     * The media/PTZ service addresses come from GetCapabilities
     * (cached in preferences); the family's conventional paths are
     * the fallback when discovery fails.
     */
    private fun serviceUrl(
        context: Context, host: String, service: String
    ): String {
        val prefs = context.getSharedPreferences(
            "bifrost_camera", Context.MODE_PRIVATE
        )
        val cached = prefs.getString("svc_$service", null)
        if (cached != null) return cached
        val fallback = when (service) {
            "media" -> "http://$host:$ONVIF_PORT/onvif/media_service"
            "ptz" -> "http://$host:$ONVIF_PORT/onvif/ptz_service"
            else -> deviceUrl(host)
        }
        try {
            val xml = soap(
                context, deviceUrl(host), "tds",
                "<tds:GetCapabilities>" +
                    "<tds:Category>All</tds:Category>" +
                    "</tds:GetCapabilities>"
            )
            val editor = prefs.edit()
            for ((name, block) in listOf(
                "media" to "Media", "ptz" to "PTZ",
                "events" to "Events", "imaging" to "Imaging"
            )) {
                val section = Regex(
                    "<(?:\\w+:)?$block>(.*?)</(?:\\w+:)?$block>",
                    RegexOption.DOT_MATCHES_ALL
                ).find(xml)?.groupValues?.get(1)
                val xaddr = section?.let { tag(it, "XAddr") }
                if (xaddr != null) {
                    editor.putString("svc_$name", xaddr)
                    if (name == service) {
                        editor.apply()
                        return xaddr
                    }
                }
            }
            editor.apply()
        } catch (e: Exception) {
            // Discovery failed; the conventional path may still work.
        }
        return fallback
    }

    private fun soap(
        context: Context, url: String, ns: String, inner: String
    ): String {
        val password = Connections.cameraPassword(context)
        val envelope = buildEnvelope(password, ns, inner)
        val conn = open(url)
        conn.requestMethod = "POST"
        conn.setRequestProperty(
            "Content-Type", "application/soap+xml; charset=utf-8"
        )
        conn.doOutput = true
        conn.outputStream.use { it.write(envelope.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val text = (
            if (code in 200..299) conn.inputStream else conn.errorStream
            )?.readBytes()?.toString(Charsets.UTF_8) ?: ""
        if (code !in 200..299) {
            val fault = tag(text, "faultstring") ?: tag(text, "Text")
            throw IllegalStateException(
                "the camera answered HTTP $code" +
                    (if (fault != null) ": $fault" else "")
            )
        }
        val fault = Regex(
            "<(?:\\w+:)?Fault>"
        ).find(text)
        if (fault != null) {
            val reason = tag(text, "Text") ?: tag(text, "faultstring")
            throw IllegalStateException(
                "the camera refused: " + (reason ?: "SOAP fault")
            )
        }
        return text
    }

    private fun buildEnvelope(
        password: String, ns: String, inner: String
    ): String {
        val nsDecl = when (ns) {
            "tds" -> "xmlns:tds=\"http://www.onvif.org/ver10/device/wsdl\""
            "trt" -> "xmlns:trt=\"http://www.onvif.org/ver10/media/wsdl\" " +
                "xmlns:tt=\"http://www.onvif.org/ver10/schema\""
            "tptz" -> "xmlns:tptz=\"http://www.onvif.org/ver20/ptz/wsdl\" " +
                "xmlns:tt=\"http://www.onvif.org/ver10/schema\""
            else -> ""
        }
        val security = if (password.isEmpty()) "" else {
            val nonce = ByteArray(16)
            SecureRandom().nextBytes(nonce)
            val created = SimpleDateFormat(
                "yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US
            ).apply { timeZone = TimeZone.getTimeZone("UTC") }
                .format(Date())
            val digest = MessageDigest.getInstance("SHA-1").apply {
                update(nonce)
                update(created.toByteArray(Charsets.UTF_8))
                update(password.toByteArray(Charsets.UTF_8))
            }.digest()
            "<wsse:Security>" +
                "<wsse:UsernameToken>" +
                "<wsse:Username>$USER</wsse:Username>" +
                "<wsse:Password Type=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest\">" +
                Base64.encodeToString(digest, Base64.NO_WRAP) +
                "</wsse:Password>" +
                "<wsse:Nonce EncodingType=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary\">" +
                Base64.encodeToString(nonce, Base64.NO_WRAP) +
                "</wsse:Nonce>" +
                "<wsu:Created>$created</wsu:Created>" +
                "</wsse:UsernameToken></wsse:Security>"
        }
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
            "<soap:Envelope " +
            "xmlns:soap=\"http://www.w3.org/2003/05/soap-envelope\" " +
            "xmlns:wsse=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd\" " +
            "xmlns:wsu=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd\" " +
            nsDecl + ">" +
            "<soap:Header>$security</soap:Header>" +
            "<soap:Body>$inner</soap:Body>" +
            "</soap:Envelope>"
    }

    /**
     * GET a snapshot URI, answering an HTTP Digest challenge when
     * the camera asks for one (MD5, qop=auth or plain).
     */
    private fun fetchWithDigest(context: Context, uri: String): ByteArray? {
        val password = Connections.cameraPassword(context)
        var conn = open(uri)
        conn.requestMethod = "GET"
        if (conn.responseCode == 401 && password.isNotEmpty()) {
            val challenge = conn.getHeaderField("WWW-Authenticate") ?: ""
            val authorization = digestHeader(
                "GET", uri, challenge, password
            ) ?: return null
            conn = open(uri)
            conn.requestMethod = "GET"
            conn.setRequestProperty("Authorization", authorization)
        }
        if (conn.responseCode !in 200..299) return null
        return conn.inputStream.use { it.readBytes() }
    }

    private fun digestHeader(
        method: String, uri: String, challenge: String, password: String
    ): String? {
        if (!challenge.startsWith("Digest")) return null
        fun param(name: String): String? = Regex(
            "$name=\"([^\"]+)\""
        ).find(challenge)?.groupValues?.get(1)
        val realm = param("realm") ?: return null
        val nonce = param("nonce") ?: return null
        val qop = param("qop")
        val path = URL(uri).let {
            it.path + (if (it.query != null) "?" + it.query else "")
        }
        fun md5(text: String): String = MessageDigest
            .getInstance("MD5")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        val ha1 = md5("$USER:$realm:$password")
        val ha2 = md5("$method:$path")
        return if (qop != null && qop.contains("auth")) {
            val cnonce = "bifrost1"
            val nc = "00000001"
            val response = md5("$ha1:$nonce:$nc:$cnonce:auth:$ha2")
            "Digest username=\"$USER\", realm=\"$realm\", " +
                "nonce=\"$nonce\", uri=\"$path\", qop=auth, " +
                "nc=$nc, cnonce=\"$cnonce\", response=\"$response\""
        } else {
            val response = md5("$ha1:$nonce:$ha2")
            "Digest username=\"$USER\", realm=\"$realm\", " +
                "nonce=\"$nonce\", uri=\"$path\", response=\"$response\""
        }
    }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = false
        }

    /** First XML tag text with the given local name, any namespace. */
    private fun tag(xml: String, name: String): String? = Regex(
        "<(?:\\w+:)?$name(?:\\s[^>]*)?>([^<]+)</(?:\\w+:)?$name>"
    ).find(xml)?.groupValues?.get(1)?.trim()

    private fun isPrivateLan(host: String): Boolean {
        val parts = host.split(".")
        if (parts.size != 4) return false
        val nums = parts.map { it.toIntOrNull() ?: return false }
        if (nums.any { it !in 0..255 }) return false
        val address = try {
            Inet4Address.getByName(host)
        } catch (e: Exception) {
            return false
        }
        return address.isSiteLocalAddress && !address.isLoopbackAddress
    }

    private fun error(message: String): JSONObject =
        JSONObject().put("ok", false).put("error", message)
}
