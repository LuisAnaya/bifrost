package mx.xcv.bifrost

import android.content.Context
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * Live HLS from the camera (CAMERA-SPEC.md): one persistent RTSP
 * connection feeds a hand-rolled MPEG-TS muxer; the H.264 video
 * is copied untouched (no re-encode), cut into short segments at
 * keyframes, and served with a rolling playlist over the LAN.
 * The TV's Cast receiver plays it as a normal HLS stream, and
 * the same URL works for the phone viewer and desktop players.
 * The camera's microphone track (G.711 A-law) is decoded on the
 * phone, upsampled to 16 kHz and encoded to AAC for the mux.
 *
 * The RTSP handshake intentionally mirrors RtspClient's (kept
 * separate so the proven frame grabber stays untouched).
 */
object HlsLive {

    private const val SEGMENT_TARGET_MS = 2_000
    private const val SEGMENTS_KEPT = 5
    private const val TS_PACKET = 188

    @Volatile private var running = false
    @Volatile private var liveAnnounced = false
    @Volatile private var pump: Thread? = null
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var token: String = ""
    @Volatile private var port: Int = 0
    @Volatile private var lastError: String? = null

    fun isRunning(): Boolean = running

    fun playlistUrl(context: Context): String? {
        if (!running || port == 0) return null
        val ip = lanAddress(context) ?: return null
        return "http://$ip:$port/$token/live.m3u8"
    }

    fun start(
        context: Context, rtspUrl: String, withAudio: Boolean = true,
        origin: String? = null
    ): JSONObject {
        if (running) {
            return JSONObject().put("ok", true).put("already", true)
                .put("url", playlistUrl(context) ?: JSONObject.NULL)
        }
        val dir = File(context.cacheDir, "hls")
        dir.deleteRecursively()
        dir.mkdirs()
        token = randomToken()
        running = true
        lastError = null
        startServer(dir)
        val appContext = context.applicationContext
        pump = thread(isDaemon = true, name = "bifrost-hls") {
            try {
                pumpStream(rtspUrl, dir, withAudio)
            } catch (e: Exception) {
                lastError = e.message
            } finally {
                running = false
                announceStopped(appContext)
            }
        }
        // Wait until three segments exist so the player has
        // buffer (some refuse live playlists with fewer).
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline && running) {
            val segments = dir.listFiles { f -> f.name.endsWith(".ts") }
            if (segments != null && segments.size >= 3) break
            Thread.sleep(250)
        }
        val url = playlistUrl(appContext)
        if (url == null) {
            stop(appContext)
            return JSONObject().put("ok", false)
                .put("error", "the live stream did not start: " +
                    (lastError ?: "no LAN address"))
        }
        liveAnnounced = true
        EventOutbox.emit(
            appContext, "camera.live_started", "camera",
            JSONObject().put("target", origin ?: "unknown")
        )
        return JSONObject().put("ok", true).put("url", url)
    }

    /** Emit live_stopped exactly once per announced live session. */
    private fun announceStopped(context: Context) {
        synchronized(this) {
            if (!liveAnnounced) return
            liveAnnounced = false
        }
        EventOutbox.emit(context, "camera.live_stopped", "camera")
    }

    fun stop(context: Context) {
        announceStopped(context)
        running = false
        pump?.interrupt()
        pump = null
        try {
            serverSocket?.close()
        } catch (e: Exception) {
            // Already closed.
        }
        serverSocket = null
    }

    // --- HTTP serving -------------------------------------------------

    private fun startServer(dir: File) {
        val socket = ServerSocket(0)
        serverSocket = socket
        port = socket.localPort
        thread(isDaemon = true, name = "bifrost-hls-http") {
            while (running && !socket.isClosed) {
                try {
                    val client = socket.accept()
                    thread(isDaemon = true) { serveClient(client, dir) }
                } catch (e: Exception) {
                    break
                }
            }
        }
    }

    private fun serveClient(client: Socket, dir: File) {
        client.use { socket ->
            socket.soTimeout = 5_000
            val reader = socket.getInputStream().bufferedReader()
            val line = reader.readLine() ?: return
            val parts = line.split(" ")
            if (parts.size < 2) return
            val path = parts[1].substringBefore('?')
            val out = socket.getOutputStream()
            fun respond(code: Int, type: String, body: ByteArray) {
                val head = "HTTP/1.1 $code\r\nContent-Type: $type\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Cache-Control: no-cache\r\nConnection: close\r\n\r\n"
                out.write(head.toByteArray(Charsets.US_ASCII))
                out.write(body)
                out.flush()
            }
            if (!path.startsWith("/$token/")) {
                respond(404, "text/plain", ByteArray(0))
                return
            }
            val name = path.removePrefix("/$token/")
            if (name == "live.m3u8") {
                val playlist = buildPlaylist(dir)
                if (playlist == null) {
                    respond(404, "text/plain", ByteArray(0))
                } else {
                    respond(
                        200, "application/vnd.apple.mpegurl",
                        playlist.toByteArray(Charsets.UTF_8)
                    )
                }
                return
            }
            if (name.matches(Regex("seg-\\d+\\.ts"))) {
                val file = File(dir, name)
                if (file.exists()) {
                    respond(200, "video/mp2t", file.readBytes())
                } else {
                    respond(404, "text/plain", ByteArray(0))
                }
                return
            }
            respond(404, "text/plain", ByteArray(0))
        }
    }

    private fun buildPlaylist(dir: File): String? {
        val segments = segmentFiles(dir)
        if (segments.isEmpty()) return null
        val first = segments.first().first
        // TARGETDURATION must cover the longest segment in the
        // list; a segment longer than the declared target makes
        // strict players reject the playlist outright.
        val target = maxOf(
            4, segments.maxOf { (it.second + 999) / 1000 }.toInt()
        )
        val sb = StringBuilder()
        sb.append("#EXTM3U\n")
        sb.append("#EXT-X-VERSION:3\n")
        sb.append("#EXT-X-TARGETDURATION:$target\n")
        sb.append("#EXT-X-MEDIA-SEQUENCE:$first\n")
        for ((index, durationMs) in segments) {
            sb.append("#EXTINF:${durationMs / 1000.0},\n")
            sb.append("seg-$index.ts\n")
        }
        return sb.toString()
    }

    /** (index, durationMs) pairs, oldest first, from the meta files. */
    private fun segmentFiles(dir: File): List<Pair<Int, Long>> {
        val files = dir.listFiles { f -> f.name.endsWith(".ts") }
            ?: return emptyList()
        val result = mutableListOf<Pair<Int, Long>>()
        for (file in files) {
            val index = file.name.removePrefix("seg-")
                .removeSuffix(".ts").toIntOrNull() ?: continue
            val meta = File(dir, "seg-$index.meta")
            val duration = if (meta.exists()) {
                meta.readText().trim().toLongOrNull() ?: 0L
            } else {
                0L
            }
            result.add(index to duration)
        }
        return result.sortedBy { it.first }.takeLast(SEGMENTS_KEPT)
    }

    private fun lanAddress(context: Context): String? {
        // Same choice MediaServer makes: the address on the
        // camera's /24 is not knowable here, so take the first
        // private site-local address of an up interface.
        val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
            ?: return null
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) continue
            for (address in iface.inetAddresses) {
                if (address is java.net.Inet4Address &&
                    address.isSiteLocalAddress
                ) {
                    return address.hostAddress
                }
            }
        }
        return null
    }

    private fun randomToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    // --- RTSP pump ------------------------------------------------------

    private fun pumpStream(
        rtspUrl: String, dir: File, withAudio: Boolean
    ) {
        val uri = URI(rtspUrl)
        val host = uri.host ?: throw IllegalStateException("bad RTSP address")
        val port = if (uri.port > 0) uri.port else 554
        val path = if (uri.path.isNullOrEmpty()) "/" else uri.path
        Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress(host, port), 6_000)
            socket.soTimeout = 8_000
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            var cseq = 0
            fun request(
                method: String, url: String, headers: Map<String, String>
            ): Triple<Int, Map<String, String>, ByteArray> {
                cseq++
                val sb = StringBuilder()
                sb.append("$method $url RTSP/1.0\r\n")
                sb.append("CSeq: $cseq\r\n")
                sb.append("User-Agent: Bifrost\r\n")
                for ((k, v) in headers) sb.append("$k: $v\r\n")
                sb.append("\r\n")
                output.write(sb.toString().toByteArray(Charsets.US_ASCII))
                output.flush()
                return readResponse(input)
            }
            request("OPTIONS", rtspUrl, emptyMap())
            val (_, _, sdpBytes) = request(
                "DESCRIBE", rtspUrl, mapOf("Accept" to "application/sdp")
            )
            val track = parseVideoTrack(sdpBytes.toString(Charsets.UTF_8))
                ?: throw IllegalStateException("the stream has no H.264 video track")
            val trackUrl = resolveControl(rtspUrl, path, track.control)
            val (_, setupHeaders, _) = request(
                "SETUP", trackUrl,
                mapOf("Transport" to "RTP/AVP/TCP;unicast;interleaved=0-1")
            )
            val session = (setupHeaders["session"] ?: "")
                .substringBefore(";").trim()
            if (session.isEmpty()) {
                throw IllegalStateException("the camera opened no RTSP session")
            }
            // The microphone track joins the same session when the
            // stream offers one; its absence is not fatal.
            val audioControl = if (withAudio) {
                parseAudioTrack(sdpBytes.toString(Charsets.UTF_8))
            } else {
                null
            }
            var audioOk = false
            if (audioControl != null) {
                val audioUrl = resolveControl(rtspUrl, path, audioControl)
                val (audioStatus, _, _) = request(
                    "SETUP", audioUrl,
                    mapOf(
                        "Transport" to
                            "RTP/AVP/TCP;unicast;interleaved=2-3",
                        "Session" to session
                    )
                )
                audioOk = audioStatus in 200..299
            }
            request(
                "PLAY", trackUrl,
                mapOf("Session" to session, "Range" to "npt=0.000-")
            )
            val muxer = TsMuxer(dir, track.sps, track.pps, audioOk)
            val header = ByteArray(4)
            while (running) {
                if (!readFully(input, header, 4)) break
                if (header[0] != '$'.code.toByte()) continue
                val channel = header[1].toInt()
                val length = ((header[2].toInt() and 0xFF) shl 8) or
                    (header[3].toInt() and 0xFF)
                val packet = ByteArray(length)
                if (!readFully(input, packet, length)) break
                when (channel) {
                    0 -> muxer.accept(packet)
                    2 -> if (audioOk) muxer.acceptAudio(packet)
                }
            }
            muxer.finish()
        }
    }

    private fun readResponse(
        input: BufferedInputStream
    ): Triple<Int, Map<String, String>, ByteArray> {
        val headerBytes = ByteArrayOutputStream()
        var last1 = -1
        var last2 = -1
        var last3 = -1
        while (true) {
            val b = input.read()
            if (b < 0) throw IllegalStateException("the camera closed the RTSP connection")
            if (headerBytes.size() == 0 && b == '$'.code) {
                val frameHeader = ByteArray(3)
                if (!readFully(input, frameHeader, 3)) {
                    throw IllegalStateException("the camera closed the RTSP connection")
                }
                val length = ((frameHeader[1].toInt() and 0xFF) shl 8) or
                    (frameHeader[2].toInt() and 0xFF)
                val skip = ByteArray(length)
                if (!readFully(input, skip, length)) {
                    throw IllegalStateException("the camera closed the RTSP connection")
                }
                continue
            }
            headerBytes.write(b)
            val crlfCrlf = last3 == 13 && last2 == 10 && last1 == 13 && b == 10
            val lfLf = last1 == 10 && b == 10
            last3 = last2
            last2 = last1
            last1 = b
            if (crlfCrlf || lfLf) break
            if (headerBytes.size() > 16_384) {
                throw IllegalStateException("RTSP response too large")
            }
        }
        val headerText = headerBytes.toByteArray().toString(Charsets.UTF_8)
        val status = Regex("RTSP/1.0 (\\d+)")
            .find(headerText)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val headers = mutableMapOf<String, String>()
        var contentLength = 0
        for (line in headerText.lines().drop(1)) {
            val idx = line.indexOf(':')
            if (idx > 0) {
                val name = line.substring(0, idx).trim().lowercase()
                val value = line.substring(idx + 1).trim()
                headers[name] = value
                if (name == "content-length") {
                    contentLength = value.toIntOrNull() ?: 0
                }
            }
        }
        val body = ByteArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val n = input.read(body, read, contentLength - read)
            if (n < 0) break
            read += n
        }
        return Triple(status, headers, body)
    }

    private data class VideoTrack(
        val control: String,
        val sps: ByteArray?,
        val pps: ByteArray?
    )

    private fun parseVideoTrack(sdp: String): VideoTrack? {
        val lines = sdp.lines()
        var inVideo = false
        var control: String? = null
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var h264 = false
        for (line in lines) {
            when {
                line.startsWith("m=video") -> inVideo = true
                line.startsWith("m=") -> inVideo = false
                inVideo && line.startsWith("a=rtpmap:") &&
                    line.contains("H264") -> h264 = true
                inVideo && line.startsWith("a=control:") ->
                    control = line.removePrefix("a=control:").trim()
                inVideo && line.startsWith("a=fmtp:") &&
                    line.contains("sprop-parameter-sets=") -> {
                    val sets = line.substringAfter("sprop-parameter-sets=")
                        .substringBefore(";").split(",")
                    if (sets.size >= 2) {
                        sps = java.util.Base64.getMimeDecoder()
                            .decode(sets[0].trim())
                        pps = java.util.Base64.getMimeDecoder()
                            .decode(sets[1].trim())
                    }
                }
            }
        }
        if (!h264) return null
        return VideoTrack(control ?: "*", sps, pps)
    }

    private fun parseAudioTrack(sdp: String): String? {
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

    private fun resolveControl(base: String, path: String, control: String): String {
        return when {
            control == "*" -> base
            control.startsWith("rtsp://") -> control
            control.startsWith("/") -> {
                val uri = URI(base)
                "rtsp://${uri.host}:${if (uri.port > 0) uri.port else 554}$control"
            }
            else -> {
                val parent = path.substringBeforeLast('/', "")
                "rtsp://${URI(base).host}:" +
                    "${if (URI(base).port > 0) URI(base).port else 554}" +
                    "$parent/$control"
            }
        }
    }

    private fun readFully(
        input: BufferedInputStream, buffer: ByteArray, count: Int
    ): Boolean {
        var read = 0
        while (read < count) {
            val n = input.read(buffer, read, count - read)
            if (n < 0) return false
            read += n
        }
        return true
    }

    // --- MPEG-TS muxer --------------------------------------------------

    /**
     * Minimal MPEG-TS muxer for one H.264 video stream. Access
     * units arrive assembled from RTP packets; each becomes one
     * PES on PID 0x101, preceded by PAT/PMT at segment starts.
     * Segments cut at keyframes once they pass the target length,
     * with the RTP timestamp (90 kHz) driving PTS and segment
     * durations.
     */
    private class TsMuxer(
        private val dir: File,
        private val sps: ByteArray?,
        private val pps: ByteArray?,
        private val withAudio: Boolean
    ) {
        private val continuity = mutableMapOf<Int, Int>()
        private var segmentIndex = 0
        private var segmentBytes = ByteArrayOutputStream()
        private var segmentStartTs: Long = -1
        private var baseTs: Long = -1

        private var spsSeen: ByteArray? = sps
        private var ppsSeen: ByteArray? = pps
        private var auNals = mutableListOf<ByteArray>()
        private var auTimestamp: Long = -1
        private var auIsKeyframe = false
        private var fuBuffer: ByteArrayOutputStream? = null
        private var fuIsKeyframe = false

        fun accept(packet: ByteArray) {
            if (packet.size < 13) return
            val payloadStart = rtpPayloadStart(packet) ?: return
            val timestamp = rtpTimestamp(packet)
            val marker = (packet[1].toInt() and 0x80) != 0
            if (auTimestamp >= 0 && timestamp != auTimestamp) {
                flushAccessUnit()
            }
            if (auTimestamp < 0) auTimestamp = timestamp
            val nalHeader = packet[payloadStart].toInt() and 0xFF
            when (val nalType = nalHeader and 0x1F) {
                7 -> spsSeen = packet.copyOfRange(payloadStart, packet.size)
                8 -> ppsSeen = packet.copyOfRange(payloadStart, packet.size)
                24 -> {
                    var offset = payloadStart + 1
                    while (offset + 2 <= packet.size) {
                        val size = ((packet[offset].toInt() and 0xFF) shl 8) or
                            (packet[offset + 1].toInt() and 0xFF)
                        offset += 2
                        if (offset + size > packet.size) break
                        addNal(packet.copyOfRange(offset, offset + size))
                        offset += size
                    }
                }
                28 -> {
                    if (packet.size < payloadStart + 2) return
                    val fuHeader = packet[payloadStart + 1].toInt() and 0xFF
                    val start = (fuHeader and 0x80) != 0
                    val end = (fuHeader and 0x40) != 0
                    val innerType = fuHeader and 0x1F
                    if (start) {
                        fuBuffer = ByteArrayOutputStream()
                        fuBuffer!!.write((nalHeader and 0xE0) or innerType)
                        fuIsKeyframe = innerType == 5
                    }
                    fuBuffer?.write(
                        packet, payloadStart + 2,
                        packet.size - payloadStart - 2
                    )
                    if (end && fuBuffer != null) {
                        val nal = fuBuffer!!.toByteArray()
                        if (fuIsKeyframe) auIsKeyframe = true
                        auNals.add(nal)
                        fuBuffer = null
                    }
                }
                else -> addNal(
                    packet.copyOfRange(payloadStart, packet.size), nalType
                )
            }
            if (marker) flushAccessUnit()
        }

        private fun addNal(nal: ByteArray, type: Int = -1) {
            val nalType = if (type >= 0) type else (nal[0].toInt() and 0x1F)
            when (nalType) {
                7 -> spsSeen = nal
                8 -> ppsSeen = nal
                5 -> {
                    auIsKeyframe = true
                    auNals.add(nal)
                }
                1 -> auNals.add(nal)
                else -> auNals.add(nal)
            }
        }

        private fun flushAccessUnit() {
            if (auNals.isEmpty() || auTimestamp < 0) {
                auNals = mutableListOf()
                auIsKeyframe = false
                auTimestamp = -1
                return
            }
            // A live mux must start on a keyframe: access units
            // before the first one carry no parameter sets and
            // reference frames the player never received, and a
            // first segment in that state makes strict players
            // fail the whole load.
            if (baseTs < 0 && !auIsKeyframe) {
                auNals = mutableListOf()
                auIsKeyframe = false
                auTimestamp = -1
                return
            }
            if (baseTs < 0) baseTs = auTimestamp
            val relative = auTimestamp - baseTs
            val payload = ByteArrayOutputStream()
            // Access unit delimiter, then SPS/PPS ahead of keyframes.
            payload.write(byteArrayOf(0, 0, 0, 1, 0x09, 0xF0.toByte()))
            if (auIsKeyframe) {
                spsSeen?.let {
                    payload.write(byteArrayOf(0, 0, 0, 1)); payload.write(it)
                }
                ppsSeen?.let {
                    payload.write(byteArrayOf(0, 0, 0, 1)); payload.write(it)
                }
            }
            for (nal in auNals) {
                val type = nal[0].toInt() and 0x1F
                if (auIsKeyframe && (type == 7 || type == 8)) continue
                payload.write(byteArrayOf(0, 0, 0, 1))
                payload.write(nal)
            }
            writePes(payload.toByteArray(), relative, auIsKeyframe)
            auNals = mutableListOf()
            auIsKeyframe = false
            auTimestamp = -1
        }

        private fun writePes(payload: ByteArray, pts90k: Long, keyframe: Boolean) {
            if (segmentStartTs < 0) {
                segmentStartTs = pts90k
                writeTables()
            }
            if (keyframe && pts90k - segmentStartTs >=
                SEGMENT_TARGET_MS * 90L && segmentBytes.size() > 0
            ) {
                closeSegment(pts90k)
                segmentStartTs = pts90k
                writeTables()
            }
            // PES header: PTS and DTS, both the AU time (5 bytes
            // each, so the header data length is 10).
            val pesHeader = ByteArrayOutputStream()
            pesHeader.write(byteArrayOf(0, 0, 1))
            pesHeader.write(0xE0)
            pesHeader.write(byteArrayOf(0, 0))
            pesHeader.write(0x80)
            pesHeader.write(0xC0)
            pesHeader.write(10)
            pesHeader.write(encodeTimestamp(0x3, pts90k))
            pesHeader.write(encodeTimestamp(0x1, pts90k))
            val full = ByteArrayOutputStream()
            full.write(pesHeader.toByteArray())
            full.write(payload)
            packetize(0x101, full.toByteArray(), firstHasPcr = true, pts90k)
        }

        private fun encodeTimestamp(prefix: Int, value: Long): ByteArray {
            val v = value and 0x1FFFFFFFFL
            return byteArrayOf(
                ((prefix shl 4) or ((((v shr 30) and 0x7L).toInt()) shl 1) or 1).toByte(),
                ((v shr 22) and 0xFFL).toByte(),
                ((((v shr 15) and 0x7FL).toInt() shl 1) or 1).toByte(),
                ((v shr 7) and 0xFFL).toByte(),
                (((v and 0x7FL).toInt() shl 1) or 1).toByte()
            )
        }

        private fun writeTables() {
            // PAT: program 1 -> PMT PID 0x100.
            val pat = ByteArrayOutputStream()
            pat.write(0)
            pat.write(
                byteArrayOf(
                    0x00, 0xB0.toByte(), 0x0D, 0x00, 0x01, 0xC1.toByte(),
                    0x00, 0x00, 0x00, 0x01, 0xE1.toByte(), 0x00
                )
            )
            pat.write(crc32Mpeg(pat.toByteArray(), 1, 12))
            packetize(0, pat.toByteArray(), firstHasPcr = false, 0)
            // PMT: video stream 0x1B on PID 0x101, plus the audio
            // stream 0x0F (AAC with ADTS) on PID 0x102 when the
            // camera's microphone track joined the session.
            val pmt = ByteArrayOutputStream()
            pmt.write(0)
            val pmtSection = ByteArrayOutputStream()
            pmtSection.write(
                byteArrayOf(
                    0x02, 0xB0.toByte(), 0x00, 0x00, 0x01, 0xC1.toByte(),
                    0x00, 0x00, 0xE1.toByte(), 0x01, 0xF0.toByte(), 0x00,
                    0x1B, 0xE1.toByte(), 0x01, 0xF0.toByte(), 0x00
                )
            )
            if (withAudio) {
                pmtSection.write(
                    byteArrayOf(
                        0x0F, 0xE1.toByte(), 0x02, 0xF0.toByte(), 0x00
                    )
                )
            }
            val sectionBytes = pmtSection.toByteArray()
            sectionBytes[2] = (sectionBytes.size + 4 - 3).toByte()
            pmt.write(sectionBytes)
            pmt.write(crc32Mpeg(pmt.toByteArray(), 1, sectionBytes.size))
            packetize(0x100, pmt.toByteArray(), firstHasPcr = false, 0)
        }

        private fun packetize(
            pid: Int, data: ByteArray, firstHasPcr: Boolean, pcrBase: Long
        ) {
            var offset = 0
            var first = true
            while (offset < data.size || (first && data.isEmpty())) {
                val packet = ByteArray(TS_PACKET) { 0xFF.toByte() }
                packet[0] = 0x47
                val cc = continuity.getOrDefault(pid, 0)
                continuity[pid] = (cc + 1) and 0xF
                var adaptation = 1 // payload only
                var payloadStart = 4
                val remaining = data.size - offset
                val wantsPcr = first && firstHasPcr
                if (wantsPcr) {
                    // Adaptation field with PCR (42 bits: 33 base + ext).
                    adaptation = 3
                    packet[4] = 13 // length: flags + PCR + stuffing
                    packet[5] = 0x10 // PCR flag
                    val pcr = encodePcr(pcrBase)
                    System.arraycopy(pcr, 0, packet, 6, 6)
                    payloadStart = 4 + 1 + packet[4].toInt()
                }
                val capacity = TS_PACKET - payloadStart
                val take = minOf(capacity, remaining)
                if (take < capacity && !wantsPcr) {
                    // Stuff the tail with an adaptation field.
                    adaptation = 3
                    val stuffing = capacity - take
                    packet[4] = (stuffing - 1).toByte()
                    if (stuffing >= 2) packet[5] = 0
                    payloadStart = 4 + stuffing
                } else if (take < capacity && wantsPcr) {
                    val stuffing = capacity - take
                    packet[4] = (packet[4].toInt() + stuffing).toByte()
                    payloadStart += stuffing
                }
                packet[1] = (((if (first) 0x40 else 0) or (pid shr 8)) and 0xFF).toByte()
                packet[2] = (pid and 0xFF).toByte()
                packet[3] = ((adaptation shl 4) or cc).toByte()
                if (take > 0) {
                    System.arraycopy(data, offset, packet, payloadStart, take)
                    offset += take
                }
                segmentBytes.write(packet)
                first = false
                if (data.isEmpty()) break
            }
        }

        private fun encodePcr(base: Long): ByteArray {
            val b = base and 0x1FFFFFFFFL
            return byteArrayOf(
                ((b shr 25) and 0xFFL).toByte(),
                ((b shr 17) and 0xFFL).toByte(),
                ((b shr 9) and 0xFFL).toByte(),
                ((b shr 1) and 0xFFL).toByte(),
                ((((b and 1L).toInt()) shl 7) or 0x7E).toByte(),
                0
            )
        }

        private fun closeSegment(endTs: Long) {
            val bytes = segmentBytes.toByteArray()
            if (bytes.isEmpty()) return
            val file = File(dir, "seg-$segmentIndex.ts")
            file.writeBytes(bytes)
            val durationMs = (endTs - segmentStartTs) / 90
            File(dir, "seg-$segmentIndex.meta").writeText(durationMs.toString())
            // Prune old segments beyond the kept window.
            val cutoff = segmentIndex - SEGMENTS_KEPT
            if (cutoff >= 0) {
                File(dir, "seg-$cutoff.ts").delete()
                File(dir, "seg-$cutoff.meta").delete()
            }
            segmentIndex++
            segmentBytes = ByteArrayOutputStream()
        }

        fun finish() {
            flushAccessUnit()
            if (segmentStartTs >= 0) {
                closeSegment(segmentStartTs + SEGMENT_TARGET_MS * 90L)
            }
            encoder?.release()
            encoder = null
        }

        // --- audio: G.711 in, AAC in the mux -------------------------

        private var encoder: AacEncoder? = null
        private val pcmPending = ByteArrayOutputStream()
        private var audioSamples = 0L

        fun acceptAudio(packet: ByteArray) {
            if (segmentStartTs < 0) return // video opens every segment
            var start = rtpPayloadStart(packet) ?: return
            // Some camera servers prefix every G.711 frame with
            // a 4-byte vendor header (magic 0x0010 + a length
            // word). Decoded as A-law, those four bytes become
            // loud spikes at the packet rate, a harsh buzz over
            // the real audio, so the prefix is skipped when its
            // signature is present.
            if (packet.size - start >= 8 &&
                packet[start] == 0.toByte() &&
                packet[start + 1] == 0x10.toByte()
            ) {
                start += 4
            }
            if (encoder == null) encoder = AacEncoder()
            // A-law decode at 8 kHz, each sample doubled to 16 kHz.
            for (i in start until packet.size) {
                val sample = alawDecode(packet[i])
                repeat(2) {
                    pcmPending.write(sample and 0xFF)
                    pcmPending.write((sample shr 8) and 0xFF)
                }
            }
            while (pcmPending.size() >= 2048) {
                val all = pcmPending.toByteArray()
                val frame = all.copyOfRange(0, 2048)
                pcmPending.reset()
                pcmPending.write(all, 2048, all.size - 2048)
                val enc = encoder ?: return
                for (adts in enc.encode(frame)) {
                    writeAudioPes(adts, audioSamples * 45 / 8)
                    audioSamples += 1024
                }
            }
        }

        private fun writeAudioPes(adtsFrame: ByteArray, pts90k: Long) {
            val header = ByteArrayOutputStream()
            header.write(byteArrayOf(0, 0, 1))
            header.write(0xC0)
            header.write(byteArrayOf(0, 0))
            header.write(0x80)
            header.write(0x80) // PTS only
            header.write(5)
            header.write(encodeTimestamp(0x2, pts90k))
            val full = ByteArrayOutputStream()
            full.write(header.toByteArray())
            full.write(adtsFrame)
            packetize(0x102, full.toByteArray(), firstHasPcr = false, 0)
        }

        /** ITU G.711 A-law decoding of one byte to a PCM sample. */
        private fun alawDecode(code: Byte): Int {
            val b = (code.toInt() and 0xFF) xor 0x55
            val sign = b and 0x80
            val seg = (b shr 4) and 0x7
            val mant = b and 0xF
            val mag = when (seg) {
                0 -> (mant shl 4) + 8
                1 -> (mant shl 4) + 0x108
                else -> ((mant shl 4) + 0x108) shl (seg - 1)
            }
            return if (sign != 0) -mag else mag
        }

        /** AAC-LC encoder (16 kHz mono) adding ADTS headers. */
        private class AacEncoder {
            private val codec: android.media.MediaCodec

            init {
                val format = android.media.MediaFormat.createAudioFormat(
                    android.media.MediaFormat.MIMETYPE_AUDIO_AAC,
                    16_000, 1
                )
                format.setInteger(
                    android.media.MediaFormat.KEY_AAC_PROFILE,
                    android.media.MediaCodecInfo.CodecProfileLevel
                        .AACObjectLC
                )
                format.setInteger(
                    android.media.MediaFormat.KEY_BIT_RATE, 32_000
                )
                format.setInteger(
                    android.media.MediaFormat.KEY_MAX_INPUT_SIZE, 8192
                )
                codec = android.media.MediaCodec.createEncoderByType(
                    android.media.MediaFormat.MIMETYPE_AUDIO_AAC
                )
                codec.configure(
                    format, null, null,
                    android.media.MediaCodec.CONFIGURE_FLAG_ENCODE
                )
                codec.start()
            }

            /** PCM in (2048 bytes = 1024 samples), ADTS frames out. */
            fun encode(pcmFrame: ByteArray): List<ByteArray> {
                val out = mutableListOf<ByteArray>()
                val inIndex = codec.dequeueInputBuffer(2_000)
                if (inIndex >= 0) {
                    val buffer = codec.getInputBuffer(inIndex)!!
                    buffer.clear()
                    buffer.put(pcmFrame)
                    codec.queueInputBuffer(
                        inIndex, 0, pcmFrame.size, 0, 0
                    )
                }
                val info = android.media.MediaCodec.BufferInfo()
                while (true) {
                    val outIndex = codec.dequeueOutputBuffer(info, 0)
                    if (outIndex < 0) break
                    val buffer = codec.getOutputBuffer(outIndex)!!
                    val raw = ByteArray(info.size)
                    buffer.position(info.offset)
                    buffer.get(raw)
                    codec.releaseOutputBuffer(outIndex, false)
                    val isConfig = info.flags and
                        android.media.MediaCodec
                            .BUFFER_FLAG_CODEC_CONFIG != 0
                    if (!isConfig && raw.isNotEmpty()) {
                        out.add(adts(raw))
                    }
                }
                return out
            }

            private fun adts(aac: ByteArray): ByteArray {
                val length = 7 + aac.size
                val header = byteArrayOf(
                    0xFF.toByte(), 0xF1.toByte(),
                    // AAC LC, sampling index 8 (16 kHz), mono.
                    ((1 shl 6) or (8 shl 2)).toByte(),
                    ((1 shl 6) or (length shr 11)).toByte(),
                    ((length shr 3) and 0xFF).toByte(),
                    (((length and 7) shl 5) or 0x1F).toByte(),
                    0xFC.toByte()
                )
                return header + aac
            }

            fun release() {
                try {
                    codec.stop()
                    codec.release()
                } catch (e: Exception) {
                    // Already released.
                }
            }
        }

        private fun rtpTimestamp(packet: ByteArray): Long {
            return ((packet[4].toLong() and 0xFF) shl 24) or
                ((packet[5].toLong() and 0xFF) shl 16) or
                ((packet[6].toLong() and 0xFF) shl 8) or
                (packet[7].toLong() and 0xFF)
        }

        private fun rtpPayloadStart(packet: ByteArray): Int? {
            if (packet.size < 12) return null
            val csrcCount = packet[0].toInt() and 0x0F
            var start = 12 + csrcCount * 4
            val extension = (packet[0].toInt() and 0x10) != 0
            if (extension) {
                if (packet.size < start + 4) return null
                val words = ((packet[start + 2].toInt() and 0xFF) shl 8) or
                    (packet[start + 3].toInt() and 0xFF)
                start += 4 + words * 4
            }
            return if (start < packet.size) start else null
        }

        private fun crc32Mpeg(data: ByteArray, offset: Int, length: Int): ByteArray {
            var crc = 0xFFFFFFFFL
            for (i in offset until offset + length) {
                crc = crc xor ((data[i].toLong() and 0xFF) shl 24)
                repeat(8) {
                    crc = if (crc and 0x80000000L != 0L) {
                        ((crc shl 1) xor 0x04C11DB7L) and 0xFFFFFFFFL
                    } else {
                        (crc shl 1) and 0xFFFFFFFFL
                    }
                }
            }
            return byteArrayOf(
                ((crc shr 24) and 0xFF).toByte(),
                ((crc shr 16) and 0xFF).toByte(),
                ((crc shr 8) and 0xFF).toByte(),
                (crc and 0xFF).toByte()
            )
        }
    }
}
