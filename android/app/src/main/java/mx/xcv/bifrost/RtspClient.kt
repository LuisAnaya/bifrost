package mx.xcv.bifrost

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.MediaCodec
import android.media.MediaFormat
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Socket
import java.net.URI
import java.util.Base64

/**
 * RTSP frame grabber and TV viewer (CAMERA-SPEC.md, PR D2 first
 * slice). Pulls the configured camera's RTSP stream (RTP over
 * TCP, interleaved), assembles the first complete H.264 keyframe
 * and decodes it with MediaCodec into a JPEG. That one primitive
 * powers the snapshot fallback (for cameras whose ONVIF snapshot
 * address never answers) and the TV viewer: frames are served
 * through MediaServer and loaded on the TV's Cast receiver as
 * images, refreshed on a cadence. Live HLS video builds on this
 * same client later; nothing here re-encodes video.
 */
object RtspClient {

    private const val CONNECT_TIMEOUT_MS = 6_000
    private const val GRAB_TIMEOUT_MS = 12_000

    /** One JPEG frame from the stream at [rtspUrl]. */
    fun grabJpeg(rtspUrl: String): ByteArray {
        val uri = URI(rtspUrl)
        val host = uri.host ?: throw IllegalStateException("bad RTSP address")
        val port = if (uri.port > 0) uri.port else 554
        val path = if (uri.path.isNullOrEmpty()) "/" else uri.path
        Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            socket.soTimeout = 5_000
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            var cseq = 0
            fun request(method: String, url: String, headers: Map<String, String>): Triple<Int, Map<String, String>, ByteArray> {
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
            val sdp = sdpBytes.toString(Charsets.UTF_8)
            val video = parseVideoTrack(sdp)
                ?: throw IllegalStateException("the stream has no H.264 video track")
            val trackUrl = resolveControl(rtspUrl, path, video.control)
            val (_, setupHeaders, _) = request(
                "SETUP", trackUrl,
                mapOf("Transport" to "RTP/AVP/TCP;unicast;interleaved=0-1")
            )
            val session = (setupHeaders["session"] ?: "")
                .substringBefore(";").trim()
            if (session.isEmpty()) {
                throw IllegalStateException("the camera opened no RTSP session")
            }
            request(
                "PLAY", trackUrl,
                mapOf("Session" to session, "Range" to "npt=0.000-")
            )
            val accessUnit = readKeyframe(input, video, GRAB_TIMEOUT_MS)
                ?: throw IllegalStateException("no keyframe arrived in time")
            return decodeToJpeg(accessUnit, video)
        }
    }

    // --- SDP ------------------------------------------------------------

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
                        sps = Base64.getMimeDecoder().decode(sets[0].trim())
                        pps = Base64.getMimeDecoder().decode(sets[1].trim())
                    }
                }
            }
        }
        if (!h264) return null
        return VideoTrack(control ?: "*", sps, pps)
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

    // --- RTSP response + RTP ---------------------------------------------

    private fun readResponse(
        input: BufferedInputStream
    ): Triple<Int, Map<String, String>, ByteArray> {
        // Status line and headers end with a blank line; an SDP body
        // follows when Content-Length is present. Some servers
        // answer with LF-only line endings, so accept both the
        // CRLFCRLF and LFLF terminators. Around PLAY the media
        // flow may already be running: interleaved frames (a '$'
        // byte) arriving before the response are skipped, not
        // mistaken for header bytes.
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
                    throw IllegalStateException(
                        "the camera closed the RTSP connection"
                    )
                }
                val length = ((frameHeader[1].toInt() and 0xFF) shl 8) or
                    (frameHeader[2].toInt() and 0xFF)
                val skip = ByteArray(length)
                if (!readFully(input, skip, length)) {
                    throw IllegalStateException(
                        "the camera closed the RTSP connection"
                    )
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

    /**
     * Read interleaved frames until the first complete keyframe
     * access unit is assembled (SPS + PPS + IDR), or give up at
     * the deadline. Non-video channels and non-keyframe units are
     * discarded.
     */
    private fun readKeyframe(
        input: BufferedInputStream, track: VideoTrack, timeoutMs: Int
    ): ByteArray? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var sps = track.sps
        var pps = track.pps
        var idr = ByteArrayOutputStream()
        var fuBuffer: ByteArrayOutputStream? = null
        var collectingIdr = false
        val header = ByteArray(4)
        while (System.currentTimeMillis() < deadline) {
            readFully(input, header, 4) ?: return null
            if (header[0] != '$'.code.toByte()) {
                // Not an interleaved frame boundary; resync by
                // scanning for the next '$'.
                continue
            }
            val channel = header[1].toInt()
            val length = ((header[2].toInt() and 0xFF) shl 8) or
                (header[3].toInt() and 0xFF)
            val packet = ByteArray(length)
            readFully(input, packet, length) ?: return null
            if (channel != 0 || packet.size < 13) continue
            val marker = (packet[1].toInt() and 0x80) != 0
            val payloadStart = rtpPayloadStart(packet) ?: continue
            val nalHeader = packet[payloadStart].toInt() and 0xFF
            val nalType = nalHeader and 0x1F
            when (nalType) {
                7 -> sps = packet.copyOfRange(payloadStart, packet.size)
                8 -> pps = packet.copyOfRange(payloadStart, packet.size)
                24 -> {
                    // STAP-A: a run of length-prefixed NALs.
                    var offset = payloadStart + 1
                    while (offset + 2 <= packet.size) {
                        val size = ((packet[offset].toInt() and 0xFF) shl 8) or
                            (packet[offset + 1].toInt() and 0xFF)
                        offset += 2
                        if (offset + size > packet.size) break
                        val innerType = packet[offset].toInt() and 0x1F
                        if (innerType == 7) {
                            sps = packet.copyOfRange(offset, offset + size)
                        }
                        if (innerType == 8) {
                            pps = packet.copyOfRange(offset, offset + size)
                        }
                        if (innerType == 5) {
                            idr.write(packet, offset, size)
                            collectingIdr = true
                        }
                        offset += size
                    }
                }
                28 -> {
                    // FU-A: fragmentation unit.
                    if (packet.size < payloadStart + 2) continue
                    val fuHeader = packet[payloadStart + 1].toInt() and 0xFF
                    val start = (fuHeader and 0x80) != 0
                    val end = (fuHeader and 0x40) != 0
                    val innerType = fuHeader and 0x1F
                    if (innerType == 5) {
                        if (start) {
                            fuBuffer = ByteArrayOutputStream()
                            val rebuilt = (nalHeader and 0xE0) or innerType
                            fuBuffer.write(rebuilt)
                            collectingIdr = true
                        }
                        fuBuffer?.write(
                            packet, payloadStart + 2,
                            packet.size - payloadStart - 2
                        )
                        if (end && fuBuffer != null) {
                            idr.write(fuBuffer.toByteArray())
                            fuBuffer = null
                        }
                    }
                }
                5 -> {
                    idr.write(packet, payloadStart, packet.size - payloadStart)
                    collectingIdr = true
                }
                1 -> {
                    // A non-IDR slice: any partial keyframe state is
                    // stale; wait for the next IDR.
                    if (!collectingIdr) {
                        idr = ByteArrayOutputStream()
                    }
                }
            }
            if (marker && collectingIdr && idr.size() > 0 &&
                sps != null && pps != null
            ) {
                val au = ByteArrayOutputStream()
                au.write(byteArrayOf(0, 0, 0, 1))
                au.write(sps)
                au.write(byteArrayOf(0, 0, 0, 1))
                au.write(pps)
                au.write(byteArrayOf(0, 0, 0, 1))
                au.write(idr.toByteArray())
                return au.toByteArray()
            }
        }
        return null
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

    // --- decode ------------------------------------------------------------

    private fun decodeToJpeg(accessUnit: ByteArray, track: VideoTrack): ByteArray {
        val format = MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720
        )
        track.sps?.let {
            format.setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(it))
        }
        track.pps?.let {
            format.setByteBuffer("csd-1", java.nio.ByteBuffer.wrap(it))
        }
        val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val deadline = System.currentTimeMillis() + 6_000
            var fed = false
            while (System.currentTimeMillis() < deadline) {
                if (!fed) {
                    val index = codec.dequeueInputBuffer(500_000)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index)
                            ?: throw IllegalStateException("decoder buffer missing")
                        buffer.clear()
                        buffer.put(accessUnit)
                        codec.queueInputBuffer(
                            index, 0, accessUnit.size, 0, 0
                        )
                        fed = true
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(
                    MediaCodec.BufferInfo(), 500_000
                )
                if (outIndex >= 0) {
                    val image = codec.getOutputImage(outIndex)
                    val jpeg = image?.let { imageToJpeg(it) }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (jpeg != null) return jpeg
                }
            }
            throw IllegalStateException("the decoder produced no frame")
        } finally {
            try {
                codec.stop()
            } catch (e: Exception) {
                // Already stopped.
            }
            codec.release()
        }
    }

    private fun imageToJpeg(image: android.media.Image): ByteArray {
        val width = image.width
        val height = image.height
        val planes = image.planes
        val nv21 = ByteArray(width * height * 3 / 2)
        // Y plane.
        val yBuffer = planes[0].buffer
        val yRowStride = planes[0].rowStride
        val yPixelStride = planes[0].pixelStride
        var pos = 0
        for (row in 0 until height) {
            for (col in 0 until width) {
                nv21[pos++] = yBuffer.get(row * yRowStride + col * yPixelStride)
            }
        }
        // Interleaved VU from the U and V planes (NV21 order).
        val uBuffer = planes[1].buffer
        val vBuffer = planes[2].buffer
        val uRowStride = planes[1].rowStride
        val uPixelStride = planes[1].pixelStride
        val vRowStride = planes[2].rowStride
        val vPixelStride = planes[2].pixelStride
        for (row in 0 until height / 2) {
            for (col in 0 until width / 2) {
                nv21[pos++] = vBuffer.get(row * vRowStride + col * vPixelStride)
                nv21[pos++] = uBuffer.get(row * uRowStride + col * uPixelStride)
            }
        }
        val out = ByteArrayOutputStream()
        YuvImage(nv21, ImageFormat.NV21, width, height, null)
            .compressToJpeg(Rect(0, 0, width, height), 85, out)
        return out.toByteArray()
    }
}

/**
 * The TV viewer: while running, grabs a frame every few seconds,
 * serves it through MediaServer and loads it on the TV's Cast
 * receiver. One viewer at a time; stop tears the loop down and
 * stops the Cast session.
 */
object CameraViewer {

    @Volatile private var running = false
    @Volatile private var thread: Thread? = null

    fun isRunning(): Boolean = running

    fun start(context: Context, rtspUrl: String): JSONObject {
        if (running) {
            return JSONObject().put("ok", true).put("already", true)
        }
        running = true
        val appContext = context.applicationContext
        thread = Thread {
            var lastError: String? = null
            while (running) {
                val cycleStart = System.currentTimeMillis()
                try {
                    val jpeg = RtspClient.grabJpeg(rtspUrl)
                    val file = File(appContext.cacheDir, "camera-frame.jpg")
                    file.writeBytes(jpeg)
                    val url = MediaServer.serveFile(appContext, file, "image/jpeg")
                    CastClient.execute(
                        appContext,
                        JSONObject()
                            .put("action", "load")
                            .put("content_id", url)
                            .put("content_type", "image/jpeg")
                    )
                    lastError = null
                } catch (e: Exception) {
                    lastError = e.message
                }
                val elapsed = System.currentTimeMillis() - cycleStart
                val wait = 5_000 - elapsed
                if (wait > 0) {
                    try {
                        Thread.sleep(wait)
                    } catch (e: InterruptedException) {
                        break
                    }
                }
            }
            if (lastError != null) {
                // The loop only exits via stop(); nothing to report to.
            }
        }.apply { isDaemon = true; start() }
        return JSONObject().put("ok", true).put("refresh_s", 5)
    }

    fun stop(context: Context): JSONObject {
        running = false
        thread?.interrupt()
        thread = null
        MediaServer.stop()
        CastClient.execute(context, JSONObject().put("action", "stop"))
        return JSONObject().put("ok", true)
    }
}
