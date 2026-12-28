package mx.xcv.bifrost

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.Os
import java.io.InputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Serves ONE shared media file to the TV over the LAN so the Cast
 * receiver can fetch it, the same pattern local-cast apps use.
 *
 * A share-sheet video lives behind a content:// URI that only this
 * app may read; the receiver cannot. serve() registers the file
 * under an unguessable token path and returns an http:// URL on the
 * phone's LAN address pointing at a minimal built-in server. The
 * server supports HEAD and ranged GET (the receiver seeks with
 * ranges), reads positionally with Os.pread so concurrent
 * connections never share a file offset, and serves nothing
 * without the current token. A new share replaces the previous
 * file (and token); the server stops after 30 idle minutes.
 */
object MediaServer {

    private class Registration(
        val token: String,
        val pfd: ParcelFileDescriptor,
        val size: Long,
        val mime: String,
        val fileName: String
    )

    @Volatile private var registration: Registration? = null
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var lastRequestAt: Long = 0
    @Volatile private var requestPool = newRequestPool()

    private fun newRequestPool() = ThreadPoolExecutor(
        4, 8, 30, TimeUnit.SECONDS,
        ArrayBlockingQueue(32),
        { runnable -> Thread(runnable, "bifrost-media-req").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()
    ).apply { allowCoreThreadTimeOut(true) }

    /**
     * Register the shared file and return the URL the receiver
     * should load. Throws with a readable message when the file
     * cannot be opened or the phone has no LAN address.
     */
    fun serve(context: Context, uri: Uri): String {
        val resolver = context.contentResolver
        val pfd = resolver.openFileDescriptor(uri, "r")
            ?: error("the shared file could not be opened")
        var name = "video"
        var size = -1L
        try {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0) {
                        name = cursor.getString(nameIdx) ?: name
                    }
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        size = cursor.getLong(sizeIdx)
                    }
                }
            }
        } catch (e: Exception) {
            pfd.close()
            throw e
        }
        if (size < 0) size = pfd.statSize
        val mime = resolver.getType(uri) ?: mimeFromName(name)
        val token = randomToken()
        val ip = lanAddress(context)
            ?: run {
                pfd.close()
                error("no LAN address (is Wi-Fi on?)")
            }
        synchronized(this) {
            registration?.pfd?.close()
            registration = Registration(token, pfd, size, mime, name)
        }
        val port = ensureServer(ip)
        val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return "http://$ip:$port/$token/$safeName"
    }

    /**
     * Register a plain file (the camera viewer's latest frame)
     * under a fresh token and return its URL, like serve() but
     * with an explicit mime type and no content resolver involved.
     */
    fun serveFile(context: Context, file: java.io.File, mime: String): String {
        val pfd = ParcelFileDescriptor.open(
            file, ParcelFileDescriptor.MODE_READ_ONLY
        )
        val token = randomToken()
        val ip = lanAddress(context)
            ?: run {
                pfd.close()
                error("no LAN address (is Wi-Fi on?)")
            }
        synchronized(this) {
            registration?.pfd?.close()
            registration = Registration(
                token, pfd, file.length(), mime, file.name
            )
        }
        val port = ensureServer(ip)
        return "http://$ip:$port/$token/${file.name}"
    }

    /** Stop serving and release the shared file, if any. */
    fun stop() {
        synchronized(this) {
            registration?.pfd?.close()
            registration = null
        }
        try {
            serverSocket?.close()
        } catch (e: Exception) {
            // Already closed.
        }
        serverSocket = null
        requestPool.shutdown()
    }

    @Synchronized
    private fun ensureServer(ip: String): Int {
        serverSocket?.let {
            if (!it.isClosed && it.inetAddress.hostAddress == ip) return it.localPort
            try { it.close() } catch (_: Exception) { }
            serverSocket = null
        }
        if (requestPool.isShutdown) requestPool = newRequestPool()
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(InetAddress.getByName(ip), 0))
        serverSocket = socket
        lastRequestAt = System.currentTimeMillis()
        thread(isDaemon = true, name = "bifrost-media-server") {
            while (!socket.isClosed) {
                try {
                    val client = socket.accept()
                    try {
                        requestPool.execute { handle(client) }
                    } catch (_: RejectedExecutionException) {
                        try { client.close() } catch (_: Exception) { }
                    }
                } catch (e: Exception) {
                    break
                }
            }
        }
        thread(isDaemon = true, name = "bifrost-media-server-idle") {
            while (!socket.isClosed) {
                Thread.sleep(60_000)
                if (System.currentTimeMillis() - lastRequestAt > 30 * 60_000) {
                    stop()
                    break
                }
            }
        }
        return socket.localPort
    }

    private fun handle(client: Socket) {
        try {
            client.soTimeout = 30_000
            val input = client.getInputStream()
            val requestLine = readAsciiLine(input, 4096) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1]
            var range: String? = null
            var headerBytes = requestLine.length + 2
            var headerCount = 0
            while (true) {
                val line = readAsciiLine(input, 4096) ?: break
                headerBytes += line.length + 2
                headerCount++
                if (headerBytes > 16_384 || headerCount > 32) {
                    throw IllegalArgumentException("HTTP headers too large")
                }
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0 &&
                    line.substring(0, colon).trim()
                        .equals("Range", ignoreCase = true)
                ) {
                    range = line.substring(colon + 1).trim()
                }
            }
            val reg = registration
            val out = client.getOutputStream()
            val suppliedToken = path.split("/").getOrNull(1) ?: ""
            if (reg == null || !MessageDigest.isEqual(
                    suppliedToken.toByteArray(Charsets.US_ASCII),
                    reg.token.toByteArray(Charsets.US_ASCII)
                ) || path.split("/").size < 3
            ) {
                writeHead(out, 404, "Not Found", "text/plain", 0, null)
                return
            }
            lastRequestAt = System.currentTimeMillis()
            if (method != "GET" && method != "HEAD") {
                writeHead(out, 405, "Method Not Allowed", "text/plain", 0, null)
                return
            }
            var start = 0L
            var end = when {
                reg.size > 0 -> reg.size - 1
                reg.size < 0 -> Long.MAX_VALUE
                else -> -1L
            }
            var partial = false
            if (range != null && range.startsWith("bytes=") && reg.size > 0) {
                val spec = range.substring(6).split(",")[0].trim()
                val dash = spec.indexOf('-')
                if (dash >= 0) {
                    val startText = spec.substring(0, dash)
                    val endText = spec.substring(dash + 1)
                    if (startText.isEmpty()) {
                        val suffix = endText.toLongOrNull() ?: 0
                        start = maxOf(0, reg.size - suffix)
                    } else {
                        start = startText.toLongOrNull() ?: 0
                        if (endText.isNotEmpty()) {
                            end = minOf(
                                endText.toLongOrNull() ?: end, reg.size - 1
                            )
                        }
                    }
                    partial = start > 0 || end < reg.size - 1
                }
            }
            if (range != null &&
                (start < 0 || end < start || (reg.size >= 0 && start >= reg.size))
            ) {
                writeHead(
                    out, 416, "Range Not Satisfiable", "text/plain", 0,
                    "bytes */" + reg.size
                )
                return
            }
            val length = when {
                reg.size < 0 -> -1L
                reg.size == 0L -> 0L
                else -> end - start + 1
            }
            writeHead(
                out,
                if (partial) 206 else 200,
                if (partial) "Partial Content" else "OK",
                reg.mime,
                length,
                if (partial) "bytes $start-$end/" + reg.size else null
            )
            if (method == "GET") {
                stream(reg, out, start, length)
            }
            out.flush()
        } catch (e: Exception) {
            // The receiver went away mid-stream; nothing to report.
        } finally {
            try {
                client.close()
            } catch (e: Exception) {
                // Already closed.
            }
        }
    }

    private fun readAsciiLine(input: InputStream, maxBytes: Int): String? {
        val bytes = ByteArrayOutputStream()
        while (bytes.size() <= maxBytes) {
            val value = input.read()
            if (value < 0) return if (bytes.size() == 0) null
                else bytes.toString(Charsets.US_ASCII.name())
            if (value == 10) {
                val line = bytes.toByteArray()
                val length = if (line.isNotEmpty() && line.last() == 13.toByte()) {
                    line.size - 1
                } else line.size
                return String(line, 0, length, Charsets.US_ASCII)
            }
            bytes.write(value)
        }
        throw IllegalArgumentException("HTTP header line too long")
    }

    private fun writeHead(
        out: OutputStream,
        code: Int,
        text: String,
        mime: String,
        length: Long,
        contentRange: String?
    ) {
        val head = StringBuilder()
        head.append("HTTP/1.1 ").append(code).append(' ').append(text)
            .append("\r\n")
        val safeMime = mime.replace("\r", "").replace("\n", "")
        head.append("Content-Type: ").append(safeMime).append("\r\n")
        if (length >= 0) {
            head.append("Content-Length: ").append(length).append("\r\n")
        }
        head.append("Accept-Ranges: bytes\r\n")
        if (contentRange != null) {
            head.append("Content-Range: ").append(contentRange).append("\r\n")
        }
        head.append("Connection: close\r\n\r\n")
        out.write(head.toString().toByteArray(Charsets.US_ASCII))
    }

    private fun stream(
        reg: Registration, out: OutputStream, start: Long, length: Long
    ) {
        val duplicate = synchronized(this) {
            if (registration !== reg) {
                throw IllegalStateException("media registration changed")
            }
            ParcelFileDescriptor.dup(reg.pfd.fileDescriptor)
        }
        try {
            val buffer = ByteArray(64 * 1024)
            var position = start
            var remaining = if (length < 0) Long.MAX_VALUE else length
            while (remaining > 0) {
                val want = minOf(buffer.size.toLong(), remaining).toInt()
                val read = Os.pread(
                    duplicate.fileDescriptor, buffer, 0, want, position
                )
                if (read <= 0) break
                out.write(buffer, 0, read)
                position += read
                remaining -= read
            }
        } finally {
            duplicate.close()
        }
    }

    /**
     * The phone's LAN IPv4: prefer an address on the same /24 as the
     * TV's saved host (that is the network the receiver will use to
     * reach us), else the first site-local IPv4.
     */
    private fun lanAddress(context: Context): String? {
        val tvHost = Connections.tvEndpoint(context)
            .substringBefore(":", "")
        val tvPrefix = tvHost.substringBeforeLast(".", "")
        var fallback: String? = null
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) continue
            for (address in iface.inetAddresses) {
                if (address is Inet4Address && address.isSiteLocalAddress) {
                    val ip = address.hostAddress ?: continue
                    if (tvPrefix.isNotEmpty() &&
                        ip.substringBeforeLast(".", "") == tvPrefix
                    ) {
                        return ip
                    }
                    if (fallback == null) fallback = ip
                }
            }
        }
        return fallback
    }

    private fun mimeFromName(name: String): String =
        when (name.substringAfterLast(".", "").lowercase()) {
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "mp3" -> "audio/mpeg"
            "m3u8" -> "application/x-mpegURL"
            else -> "video/mp4"
        }

    private fun randomToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
