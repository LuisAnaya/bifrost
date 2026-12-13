package mx.xcv.bifrost

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream

/**
 * Shared RTSP wire helpers: response reading that tolerates
 * LF-only line endings and interleaved media frames racing a
 * response (see the PLAY race in CAMERA-SPEC.md). RtspClient
 * and HlsLive keep their own copies from before this existed;
 * new code uses this one.
 */
object RtspWire {

    fun readFully(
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

    /** (status, headers, body) of one RTSP response. */
    fun readResponse(
        input: BufferedInputStream
    ): Triple<Int, Map<String, String>, ByteArray> {
        val headerBytes = ByteArrayOutputStream()
        var last1 = -1
        var last2 = -1
        var last3 = -1
        while (true) {
            val b = input.read()
            if (b < 0) {
                throw IllegalStateException(
                    "the camera closed the RTSP connection"
                )
            }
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
            val crlfCrlf =
                last3 == 13 && last2 == 10 && last1 == 13 && b == 10
            val lfLf = last1 == 10 && b == 10
            last3 = last2
            last2 = last1
            last1 = b
            if (crlfCrlf || lfLf) break
            if (headerBytes.size() > 16_384) {
                throw IllegalStateException("RTSP response too large")
            }
        }
        val headerText = headerBytes.toByteArray()
            .toString(Charsets.UTF_8)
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
}
