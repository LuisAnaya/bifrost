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
 *     | {"action":"imaging_get"} | {"action":"imaging_set",...}
 *     | {"action":"device_time"} | {"action":"device_reboot"}
 *     | {"action":"events_topics"} | {"action":"events_start"}
 *     | {"action":"events_stop"} | {"action":"events_status"}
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
                "hls_log" -> hlsLog(context)
                "show_tv_video" -> showTv(context, host, videoOnly = true)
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
                "live_start" -> HlsLive.start(
                    context,
                    if (body.optString("profile") == "main") {
                        rtspUrl(context, host)
                    } else {
                        liveRtspUrl(context, host)
                    }
                )
                "talk_test" -> talkTest(context, host, body)
                "audio_raw" -> audioRaw(context, host)
                "ptz_move" -> ptzMove(context, host, body)
                "ptz_stop" -> ptzStop(context, host)
                "presets" -> presets(context, host)
                "goto_preset" -> gotoPreset(context, host, body)
                "imaging_get" -> imagingGet(context, host)
                "imaging_set" -> imagingSet(context, host, body)
                "device_time" -> deviceTime(context, host)
                "device_reboot" -> deviceReboot(context, host)
                "events_topics" -> eventsTopics(context, host)
                "events_start" -> CameraEvents.start(context)
                "events_stop" -> CameraEvents.stop(context)
                "events_status" -> CameraEvents.status()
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

    // --- imaging, device, events (1.19.0) ----------------------------

    /** The first profile's video source token, for imaging calls. */
    private fun videoSourceToken(context: Context, host: String): String {
        val xml = soap(
            context, serviceUrl(context, host, "media"), "trt",
            "<trt:GetProfiles/>"
        )
        val block = Regex(
            "<(?:\\w+:)?VideoSourceConfiguration[^>]*>(.*?)</(?:\\w+:)?VideoSourceConfiguration>",
            RegexOption.DOT_MATCHES_ALL
        ).find(xml)?.groupValues?.get(1)
        return (block?.let { tag(it, "SourceToken") })
            ?: throw IllegalStateException(
                "the camera did not report a video source token"
            )
    }

    private fun imagingSettingsXml(
        context: Context, host: String
    ): String {
        val token = videoSourceToken(context, host)
        return soap(
            context, serviceUrl(context, host, "imaging"), "timg",
            "<timg:GetImagingSettings>" +
                "<timg:VideoSourceToken>$token</timg:VideoSourceToken>" +
                "</timg:GetImagingSettings>"
        )
    }

    private fun imagingGet(context: Context, host: String): JSONObject {
        val xml = imagingSettingsXml(context, host)
        val res = JSONObject().put("ok", true)
        for (field in listOf(
            "Brightness", "ColorSaturation", "Contrast", "Sharpness"
        )) {
            val value = tag(xml, field)?.toDoubleOrNull()
            if (value != null) {
                res.put(field.replaceFirstChar { it.lowercase() }, value)
            }
        }
        // Allowed ranges, when the camera publishes them.
        try {
            val token = videoSourceToken(context, host)
            val options = soap(
                context, serviceUrl(context, host, "imaging"), "timg",
                "<timg:GetOptions>" +
                    "<timg:VideoSourceToken>$token</timg:VideoSourceToken>" +
                    "</timg:GetOptions>"
            )
            val ranges = JSONObject()
            for (field in listOf(
                "Brightness", "ColorSaturation", "Contrast", "Sharpness"
            )) {
                val block = Regex(
                    "<(?:\\w+:)?$field>(.*?)</(?:\\w+:)?$field>",
                    RegexOption.DOT_MATCHES_ALL
                ).find(options)?.groupValues?.get(1) ?: continue
                val min = tag(block, "Min")?.toDoubleOrNull()
                val max = tag(block, "Max")?.toDoubleOrNull()
                if (min != null && max != null) {
                    ranges.put(
                        field.replaceFirstChar { it.lowercase() },
                        JSONObject().put("min", min).put("max", max)
                    )
                }
            }
            if (ranges.length() > 0) res.put("ranges", ranges)
        } catch (e: Exception) {
            // Ranges are a courtesy; current values already answered.
        }
        return res
    }

    private fun imagingSet(
        context: Context, host: String, body: JSONObject
    ): JSONObject {
        // SetImagingSettings replaces the whole settings document:
        // read the current values and merge the requested ones.
        val current = imagingGet(context, host)
        fun merged(field: String, key: String): Double {
            val requested = body.optDouble(key, Double.NaN)
            if (!requested.isNaN()) return requested
            return current.optDouble(key, Double.NaN)
        }
        val brightness = merged("Brightness", "brightness")
        val saturation = merged("ColorSaturation", "saturation")
        val contrast = merged("Contrast", "contrast")
        val sharpness = merged("Sharpness", "sharpness")
        if (
            listOf(brightness, saturation, contrast, sharpness)
                .any { it.isNaN() }
        ) {
            return error(
                "imaging_set needs brightness, saturation, contrast " +
                    "and sharpness to be readable or provided"
            )
        }
        val token = videoSourceToken(context, host)
        soap(
            context, serviceUrl(context, host, "imaging"), "timg",
            "<timg:SetImagingSettings>" +
                "<timg:VideoSourceToken>$token</timg:VideoSourceToken>" +
                "<timg:ImagingSettings>" +
                "<tt:Brightness>$brightness</tt:Brightness>" +
                "<tt:ColorSaturation>$saturation</tt:ColorSaturation>" +
                "<tt:Contrast>$contrast</tt:Contrast>" +
                "<tt:Sharpness>$sharpness</tt:Sharpness>" +
                "</timg:ImagingSettings>" +
                "<timg:ForcePersistence>true</timg:ForcePersistence>" +
                "</timg:SetImagingSettings>"
        )
        return imagingGet(context, host)
    }

    private fun deviceTime(context: Context, host: String): JSONObject {
        val xml = soap(
            context, deviceUrl(host), "tds",
            "<tds:GetSystemDateAndTime/>"
        )
        val utc = Regex(
            "<(?:\\w+:)?UTCDateTime>(.*?)</(?:\\w+:)?UTCDateTime>",
            RegexOption.DOT_MATCHES_ALL
        ).find(xml)?.groupValues?.get(1)
        val res = JSONObject().put("ok", true)
        val tz = tag(xml, "TZ")
        if (tz != null) res.put("timeZone", tz)
        if (utc != null) {
            fun part(name: String) = tag(utc, name)?.toIntOrNull()
            val year = part("Year"); val month = part("Month")
            val day = part("Day"); val hour = part("Hour")
            val minute = part("Minute"); val second = part("Second")
            if (
                listOf(year, month, day, hour, minute, second)
                    .all { it != null }
            ) {
                res.put(
                    "utc",
                    "%04d-%02d-%02d %02d:%02d:%02d".format(
                        year, month, day, hour, minute, second
                    )
                )
            }
        }
        return res
    }

    private fun deviceReboot(context: Context, host: String): JSONObject {
        val xml = soap(
            context, deviceUrl(host), "tds", "<tds:SystemReboot/>"
        )
        val message = tag(xml, "Message")
        return JSONObject().put("ok", true)
            .put("rebooting", true)
            .put("message", message ?: "")
    }

    private fun eventsTopics(context: Context, host: String): JSONObject {
        val xml = soap(
            context, serviceUrl(context, host, "events"), "tev",
            "<tev:GetEventProperties/>"
        )
        val topics = Regex(
            "FullTopicExpression=\"([^\"]+)\""
        ).findAll(xml).map { it.groupValues[1] }.toList()
        val arr = JSONArray()
        topics.distinct().forEach { arr.put(it) }
        return JSONObject().put("ok", true).put("topics", arr)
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
        val starts = Regex(
            "<(?:\\w+:)?Profiles[^>]*\\stoken=\"[^\"]+\""
        ).findAll(xml).map { it.range.first }.toList()
        tokens.forEachIndexed { i, token ->
            val obj = JSONObject().put("token", token)
                .put("name", names.getOrNull(i) ?: "")
            // The profile block embeds its video encoder
            // configuration, resolution included.
            val from = starts.getOrNull(i)
            val to = starts.getOrNull(i + 1) ?: xml.length
            if (from != null) {
                val block = xml.substring(from, to)
                val w = Regex(
                    "<(?:\\w+:)?Width>(\\d+)<"
                ).find(block)?.groupValues?.get(1)?.toIntOrNull()
                val h = Regex(
                    "<(?:\\w+:)?Height>(\\d+)<"
                ).find(block)?.groupValues?.get(1)?.toIntOrNull()
                if (w != null && h != null) {
                    obj.put("width", w).put("height", h)
                }
            }
            arr.put(obj)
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
        return streamUriFor(context, host, firstProfileToken(context, host))
    }

    /**
     * The live view uses the smallest-resolution profile: the
     * main stream of many cameras is larger than what a TV
     * decoder accepts, while the sub-stream is made for live
     * viewing. Snapshots keep the main profile.
     */
    private fun liveRtspUrl(context: Context, host: String): String {
        val result = profiles(context, host)
        val arr = result.optJSONArray("profiles")
        if (arr == null || arr.length() == 0) {
            throw IllegalStateException(
                "the camera reported no media profiles"
            )
        }
        var best: JSONObject? = null
        var bestArea = Long.MAX_VALUE
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val w = obj.optInt("width", 0)
            val h = obj.optInt("height", 0)
            if (w > 0 && h > 0 && w.toLong() * h < bestArea) {
                bestArea = w.toLong() * h
                best = obj
            }
        }
        val chosen = best ?: arr.getJSONObject(arr.length() - 1)
        return streamUriFor(
            context, host, chosen.optString("token", "")
        )
    }

    private fun streamUriFor(
        context: Context, host: String, token: String
    ): String {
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
    private fun hlsLog(context: Context): JSONObject {
        val sb = StringBuilder()
        for (f in listOf(
            java.io.File(context.cacheDir, "hls/requests.log"),
            java.io.File(context.cacheDir, "hls-requests.log")
        )) {
            if (f.exists()) {
                sb.append("== ").append(f.path).append(" ==\n")
                sb.append(f.readText().takeLast(6000)).append('\n')
            }
        }
        if (sb.isEmpty()) sb.append("(no request log found)")
        return JSONObject().put("ok", true).put("log", sb.toString())
    }

    private fun showTv(
        context: Context, host: String, videoOnly: Boolean = false
    ): JSONObject {
        val started = HlsLive.start(
            context, liveRtspUrl(context, host),
            withAudio = !videoOnly
        )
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
        // The receiver can accept the load and still fail on the
        // stream itself a second later; only a media session
        // actually playing our playlist counts as success.
        val deadline = System.currentTimeMillis() + 10_000
        var playing = false
        while (System.currentTimeMillis() < deadline) {
            val status = CastClient.execute(
                context, JSONObject().put("action", "media_status")
            )
            val text = status.toString()
            if (text.contains("LOAD_FAILED")) break
            if (text.contains("live.m3u8") &&
                text.contains("PLAYING")
            ) {
                playing = true
                break
            }
            Thread.sleep(800)
        }
        if (!playing) {
            HlsLive.stop(context)
            return error(
                "the TV receiver did not start playing the live " +
                    "stream (no playing media session)"
            )
        }
        return JSONObject().put("ok", true).put("url", url)
            .put("mode", "live")
    }

    private fun stopTv(context: Context): JSONObject {
        HlsLive.stop(context)
        CameraViewer.stop(context)
        return JSONObject().put("ok", true)
    }

    /**
     * Pairing probe for the in-app form: saves the candidate
     * credentials, runs a real device read, and restores the
     * previous configuration when the candidate does not answer.
     */
    fun testPairing(
        context: Context, host: String, password: String
    ): JSONObject {
        if (!isPrivateLan(host)) {
            return error("the address must be a private LAN IPv4")
        }
        val oldHost = Connections.cameraHost(context)
        val oldPassword = Connections.cameraPassword(context)
        clearServiceCache(context)
        Connections.setCameraHost(context, host)
        Connections.setCameraPassword(context, password)
        val result = try {
            info(context, host)
        } catch (e: Exception) {
            error("camera failed: " + (e.message ?: "unknown error"))
        }
        if (!result.optBoolean("ok")) {
            Connections.setCameraHost(context, oldHost ?: "")
            Connections.setCameraPassword(context, oldPassword)
            clearServiceCache(context)
        }
        return result
    }

    /** The configured camera's RTSP address, for in-app viewers. */
    fun currentRtspUrl(context: Context): String? {
        val host = Connections.cameraHost(context) ?: return null
        if (!isPrivateLan(host)) return null
        return try {
            rtspUrl(context, host)
        } catch (e: Exception) {
            null
        }
    }

    private fun clearServiceCache(context: Context) {
        val prefs = context.getSharedPreferences(
            "bifrost_camera", Context.MODE_PRIVATE
        )
        val editor = prefs.edit()
        for (key in prefs.all.keys) {
            if (key.startsWith("svc_")) editor.remove(key)
        }
        editor.apply()
    }

    /**
     * Speaker experiment (CAMERA-SPEC.md): tries the ONVIF RTSP
     * backchannel - DESCRIBE and SETUP of the audio track with
     * the backchannel Require header - and, when the camera
     * accepts, plays a one-second test tone as G.711 RTP. The
     * result reports each step's status so the verdict is
     * evidence, not a guess; many firmwares refuse the SETUP,
     * which means their talk feature is proprietary.
     */
    /**
     * Diagnostic: capture one second of the audio track's raw
     * RTP payloads (the G.711 bytes exactly as the camera sends
     * them) for offline analysis.
     */
    private fun audioRaw(context: Context, host: String): JSONObject {
        val url = rtspUrl(context, host)
        val uri = java.net.URI(url)
        val port = if (uri.port > 0) uri.port else 554
        val socket = java.net.Socket()
        try {
            socket.connect(java.net.InetSocketAddress(uri.host, port), 6_000)
            socket.soTimeout = 6_000
            val input = java.io.BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            var cseq = 0
            fun request(
                method: String, target: String,
                headers: Map<String, String>
            ): Triple<Int, Map<String, String>, ByteArray> {
                cseq++
                val sb = StringBuilder()
                sb.append("$method $target RTSP/1.0\r\n")
                sb.append("CSeq: $cseq\r\n")
                sb.append("User-Agent: Bifrost\r\n")
                for ((k, v) in headers) sb.append("$k: $v\r\n")
                sb.append("\r\n")
                output.write(sb.toString().toByteArray(Charsets.US_ASCII))
                output.flush()
                return RtspWire.readResponse(input)
            }
            request("OPTIONS", url, emptyMap())
            val (_, _, sdpBytes) = request(
                "DESCRIBE", url, mapOf("Accept" to "application/sdp")
            )
            val audioControl = parseAudioControl(
                sdpBytes.toString(Charsets.UTF_8)
            ) ?: return error("the stream has no audio track")
            val videoControl = parseVideoControl(
                sdpBytes.toString(Charsets.UTF_8)
            ) ?: return error("the stream has no video track")
            val audioUrl = resolveRtspControl(url, audioControl)
            val videoUrl = resolveRtspControl(url, videoControl)
            // Mirror the live pump: one session, video first,
            // audio second, aggregate PLAY. An audio-only
            // session is accepted by this server family but
            // never produces media.
            val (videoSetupStatus, videoSetupHeaders, _) = request(
                "SETUP", videoUrl,
                mapOf(
                    "Transport" to "RTP/AVP/TCP;unicast;interleaved=0-1"
                )
            )
            if (videoSetupStatus !in 200..299) {
                return JSONObject().put("ok", false)
                    .put("stage", "video_setup")
                    .put("status", videoSetupStatus)
            }
            val session = (videoSetupHeaders["session"] ?: "")
                .substringBefore(";").trim()
            val (setupStatus, _, _) = request(
                "SETUP", audioUrl,
                mapOf(
                    "Transport" to "RTP/AVP/TCP;unicast;interleaved=2-3",
                    "Session" to session
                )
            )
            if (setupStatus !in 200..299) {
                return JSONObject().put("ok", false)
                    .put("stage", "setup").put("status", setupStatus)
            }
            val (playStatus, _, _) = request(
                "PLAY", url,
                mapOf("Session" to session, "Range" to "npt=0.000-")
            )
            if (playStatus !in 200..299) {
                return JSONObject().put("ok", false)
                    .put("stage", "play").put("status", playStatus)
            }
            val collected = java.io.ByteArrayOutputStream()
            val header = ByteArray(4)
            val deadline = System.currentTimeMillis() + 5_000
            try {
                while (collected.size() < 8000 &&
                    System.currentTimeMillis() < deadline
                ) {
                    if (!RtspWire.readFully(input, header, 4)) break
                    if (header[0] != '$'.code.toByte()) break
                    val channel = header[1].toInt() and 0xFF
                    val length = ((header[2].toInt() and 0xFF) shl 8) or
                        (header[3].toInt() and 0xFF)
                    val payload = ByteArray(length)
                    if (!RtspWire.readFully(input, payload, length)) {
                        break
                    }
                    if (channel != 2 || payload.size < 12) continue
                    val csrc = payload[0].toInt() and 0x0F
                    var start = 12 + csrc * 4
                    if ((payload[0].toInt() and 0x10) != 0) {
                        if (payload.size < start + 4) continue
                        val words =
                            ((payload[start + 2].toInt() and 0xFF)
                                shl 8) or
                                (payload[start + 3].toInt() and 0xFF)
                        start += 4 + words * 4
                    }
                    if (start < payload.size) {
                        collected.write(
                            payload, start, payload.size - start
                        )
                    }
                }
            } catch (e: java.net.SocketTimeoutException) {
                // Keep whatever was captured.
            }
            try {
                output.write(
                    (
                        "TEARDOWN $audioUrl RTSP/1.0\r\n" +
                            "CSeq: 99\r\nSession: $session\r\n\r\n"
                        ).toByteArray(Charsets.US_ASCII)
                )
                output.flush()
            } catch (e: Exception) {
                // The capture is already in.
            }
            val bytes = collected.toByteArray()
            return JSONObject().put("ok", true)
                .put("bytes", bytes.size)
                .put(
                    "data_base64",
                    Base64.encodeToString(bytes, Base64.NO_WRAP)
                )
        } finally {
            try {
                socket.close()
            } catch (e: Exception) {
                // Already closed.
            }
        }
    }

    private fun talkTest(
        context: Context, host: String, body: JSONObject
    ): JSONObject {
        val url = rtspUrl(context, host)
        val uri = java.net.URI(url)
        val port = if (uri.port > 0) uri.port else 554
        val socket = java.net.Socket()
        try {
            socket.connect(
                java.net.InetSocketAddress(uri.host, port), 6_000
            )
            socket.soTimeout = 8_000
            val input = java.io.BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            var cseq = 0
            fun request(
                method: String, target: String,
                headers: Map<String, String>
            ): Triple<Int, Map<String, String>, ByteArray> {
                cseq++
                val sb = StringBuilder()
                sb.append("$method $target RTSP/1.0\r\n")
                sb.append("CSeq: $cseq\r\n")
                sb.append("User-Agent: Bifrost\r\n")
                for ((k, v) in headers) sb.append("$k: $v\r\n")
                sb.append("\r\n")
                output.write(sb.toString().toByteArray(Charsets.US_ASCII))
                output.flush()
                return RtspWire.readResponse(input)
            }
            val require = mapOf(
                "Require" to "www.onvif.org/ver20/backchannel"
            )
            request("OPTIONS", url, emptyMap())
            val (_, _, sdpBytes) = request(
                "DESCRIBE", url,
                mapOf("Accept" to "application/sdp") + require
            )
            val sdp = sdpBytes.toString(Charsets.UTF_8)
            val audioControl = parseAudioControl(sdp)
                ?: return error("the stream has no audio track to send to")
            val videoControl = parseVideoControl(sdp)
                ?: return error("the stream has no video track")
            val audioUrl = resolveRtspControl(url, audioControl)
            val videoUrl = resolveRtspControl(url, videoControl)
            // The backchannel joins the SAME session as the video
            // stream: a standalone audio session is accepted by
            // this server family but its audio never reaches the
            // speaker, so the media session is the carrier.
            val (videoSetupStatus, videoSetupHeaders, _) = request(
                "SETUP", videoUrl,
                mapOf(
                    "Transport" to
                        "RTP/AVP/TCP;unicast;interleaved=0-1"
                )
            )
            if (videoSetupStatus !in 200..299) {
                return JSONObject().put("ok", false)
                    .put("stage", "video_setup")
                    .put("status", videoSetupStatus)
                    .put("error", "the camera refused the video SETUP")
            }
            val session = (videoSetupHeaders["session"] ?: "")
                .substringBefore(";").trim()
            if (session.isEmpty()) {
                return error("the camera opened no RTSP session")
            }
            val (setupStatus, setupHeaders, _) = request(
                "SETUP", audioUrl,
                mapOf(
                    "Transport" to
                        "RTP/AVP/TCP;unicast;interleaved=2-3",
                    "Session" to session
                ) + require
            )
            if (setupStatus !in 200..299) {
                return JSONObject().put("ok", false)
                    .put("stage", "setup")
                    .put("status", setupStatus)
                    .put(
                        "error",
                        "the camera refused the backchannel SETUP " +
                            "(HTTP $setupStatus): its speaker is not " +
                            "reachable over the ONVIF backchannel"
                    )
            }
            // The SETUP answer negotiates the SSRC the camera
            // expects on the backchannel; sending with any other
            // SSRC is silently dropped by this server family.
            val transport = setupHeaders["transport"] ?: ""
            val ssrc = Regex("ssrc=([0-9a-fA-F]+)")
                .find(transport)?.groupValues?.get(1)
                ?.toLongOrNull(16) ?: 0x42L
            val (playStatus, _, _) = request(
                "PLAY", url,
                mapOf("Session" to session, "Range" to "npt=0.000-") +
                    require
            )
            if (playStatus !in 200..299) {
                return JSONObject().put("ok", false)
                    .put("stage", "play")
                    .put("status", playStatus)
                    .put("error", "the camera refused backchannel PLAY")
            }
            // The camera now streams video and microphone audio
            // at us; drain and discard those frames so its send
            // buffer never stalls the session while we talk.
            val draining = java.util.concurrent.atomic.AtomicBoolean(true)
            val drainer = kotlin.concurrent.thread(
                isDaemon = true, name = "bifrost-talk-drain"
            ) {
                val frameHeader = ByteArray(4)
                try {
                    while (draining.get()) {
                        if (!RtspWire.readFully(input, frameHeader, 4)) {
                            break
                        }
                        if (frameHeader[0] != '$'.code.toByte()) {
                            continue
                        }
                        val length =
                            ((frameHeader[2].toInt() and 0xFF) shl 8) or
                                (frameHeader[3].toInt() and 0xFF)
                        if (!RtspWire.readFully(
                                input, ByteArray(length), length
                            )
                        ) {
                            break
                        }
                    }
                } catch (e: Exception) {
                    // Socket closed at teardown.
                }
            }
            // A sustained test tone, G.711 A-law, 20 ms packets.
            val seconds = body.optDouble("seconds", 5.0)
                .coerceIn(1.0, 15.0)
            var sequence = 1
            var timestamp = 0L
            val packets = (seconds * 50).toInt()
            for (p in 0 until packets) {
                val payload = ByteArray(160)
                for (i in 0 until 160) {
                    val t = (p * 160 + i) / 8000.0
                    val sample = (kotlin.math.sin(
                        2.0 * kotlin.math.PI * 880.0 * t
                    ) * 12000).toInt()
                    payload[i] = alawEncode(sample)
                }
                val rtp = ByteArray(12)
                rtp[0] = 0x80.toByte()
                rtp[1] = 8 // PCMA
                rtp[2] = (sequence shr 8).toByte()
                rtp[3] = sequence.toByte()
                rtp[4] = (timestamp shr 24).toByte()
                rtp[5] = (timestamp shr 16).toByte()
                rtp[6] = (timestamp shr 8).toByte()
                rtp[7] = timestamp.toByte()
                rtp[8] = (ssrc shr 24).toByte()
                rtp[9] = (ssrc shr 16).toByte()
                rtp[10] = (ssrc shr 8).toByte()
                rtp[11] = ssrc.toByte()
                output.write(
                    byteArrayOf(
                        '$'.code.toByte(), 2,
                        (172 shr 8).toByte(), 172.toByte()
                    )
                )
                output.write(rtp)
                output.write(payload)
                output.flush()
                sequence++
                timestamp += 160
                Thread.sleep(18)
            }
            draining.set(false)
            try {
                // Raw TEARDOWN: the drainer owns the input side,
                // so the answer is not read here.
                output.write(
                    (
                        "TEARDOWN $url RTSP/1.0\r\n" +
                            "CSeq: 99\r\n" +
                            "Session: $session\r\n\r\n"
                        ).toByteArray(Charsets.US_ASCII)
                )
                output.flush()
            } catch (e: Exception) {
                // The verdict is already in.
            }
            drainer.join(500)
            return JSONObject().put("ok", true)
                .put("video_setup_status", videoSetupStatus)
                .put("setup_status", setupStatus)
                .put("play_status", playStatus)
                .put("packets_sent", packets)
                .put("ssrc", java.lang.Long.toHexString(ssrc))
        } finally {
            try {
                socket.close()
            } catch (e: Exception) {
                // Already closed.
            }
        }
    }

    private fun parseVideoControl(sdp: String): String? {
        var inVideo = false
        for (line in sdp.lines()) {
            when {
                line.startsWith("m=video") -> inVideo = true
                line.startsWith("m=") -> inVideo = false
                inVideo && line.startsWith("a=control:") ->
                    return line.removePrefix("a=control:").trim()
            }
        }
        return null
    }

    private fun parseAudioControl(sdp: String): String? {
        var inAudio = false
        for (line in sdp.lines()) {
            when {
                line.startsWith("m=audio") -> inAudio = true
                line.startsWith("m=") -> inAudio = false
                inAudio && line.startsWith("a=control:") ->
                    return line.removePrefix("a=control:").trim()
            }
        }
        return null
    }

    private fun resolveRtspControl(base: String, control: String): String {
        if (control == "*") return base
        if (control.startsWith("rtsp://")) return control
        val uri = java.net.URI(base)
        val port = if (uri.port > 0) uri.port else 554
        return if (control.startsWith("/")) {
            "rtsp://${uri.host}:$port$control"
        } else {
            val parent = (uri.path ?: "").substringBeforeLast('/', "")
            "rtsp://${uri.host}:$port$parent/$control"
        }
    }

    /** ITU G.711 A-law encoding of one 16-bit PCM sample. */
    private fun alawEncode(pcm: Int): Byte {
        var sample = pcm
        var sign = 0
        if (sample < 0) {
            sign = 0x80
            sample = -sample
        }
        if (sample > 32635) sample = 32635
        val segEnds = intArrayOf(
            0xFF, 0x1FF, 0x3FF, 0x7FF, 0xFFF, 0x1FFF, 0x3FFF, 0x7FFF
        )
        var seg = 0
        while (seg < 8 && sample > segEnds[seg]) seg++
        val mantissa = if (seg < 2) {
            (sample shr 4) and 0xF
        } else {
            (sample shr (seg + 3)) and 0xF
        }
        return ((sign or (seg shl 4) or mantissa) xor 0x55).toByte()
    }

    private fun ptzMove(
        context: Context, host: String, body: JSONObject
    ): JSONObject {
        val direction = body.optString("direction", "")
        val speed = body.optDouble("speed", 0.5).coerceIn(0.1, 1.0)
        val seconds = body.optDouble("seconds", 2.0).coerceIn(0.2, 10.0)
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
        // Some firmware ignores the ContinuousMove timeout and runs to
        // the mechanical end stop, so always send an explicit Stop
        // after the requested duration.
        Thread.sleep((seconds * 1000).toLong())
        ptzStop(context, host)
        return JSONObject().put("ok", true)
            .put("direction", direction)
            .put("seconds", seconds)
            .put("stopped", true)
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
    fun serviceUrl(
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

    fun soap(
        context: Context, url: String, ns: String, inner: String,
        extraHeader: String = ""
    ): String {
        val password = Connections.cameraPassword(context)
        val envelope = buildEnvelope(password, ns, inner, extraHeader)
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
        password: String, ns: String, inner: String,
        extraHeader: String = ""
    ): String {
        val nsDecl = when (ns) {
            "tds" -> "xmlns:tds=\"http://www.onvif.org/ver10/device/wsdl\""
            "trt" -> "xmlns:trt=\"http://www.onvif.org/ver10/media/wsdl\" " +
                "xmlns:tt=\"http://www.onvif.org/ver10/schema\""
            "tptz" -> "xmlns:tptz=\"http://www.onvif.org/ver20/ptz/wsdl\" " +
                "xmlns:tt=\"http://www.onvif.org/ver10/schema\""
            "tev" -> "xmlns:tev=\"http://www.onvif.org/ver10/events/wsdl\" " +
                "xmlns:tt=\"http://www.onvif.org/ver10/schema\" " +
                "xmlns:wsa=\"http://www.w3.org/2005/08/addressing\" " +
                "xmlns:wsnt=\"http://docs.oasis-open.org/wsn/b-2\""
            "timg" -> "xmlns:timg=\"http://www.onvif.org/ver20/imaging/wsdl\" " +
                "xmlns:tt=\"http://www.onvif.org/ver10/schema\""
            "wsnt" -> "xmlns:wsnt=\"http://docs.oasis-open.org/wsn/b-2\" " +
                "xmlns:wsa=\"http://www.w3.org/2005/08/addressing\""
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
            "<soap:Header>$security$extraHeader</soap:Header>" +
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
    fun tag(xml: String, name: String): String? = Regex(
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
