package mx.xcv.bifrost

import android.util.Base64
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Minimal RFC 6455 WebSocket client for the relay's push channel
 * (GET /api/socket), hand-rolled over SSLSocket in the same style
 * as the Cast and TV remote transports: no external dependency,
 * the system TLS stack validates the relay's certificate and
 * hostname, and the bridge token rides the upgrade request in
 * the X-Relay-Token header, never in the URL.
 *
 * Wire contract (relay side): commands arrive as text frames
 * carrying the same JSON a claim poll returns, one outstanding
 * at a time; the text message "ping" is answered with the text
 * message "pong" by the relay's auto-response, without waking
 * its state owner. Results keep travelling over plain HTTPS.
 *
 * Liveness: the reader ticks every 30 s of silence; after 60 s
 * without an inbound frame it sends "ping", and after 150 s it
 * declares the socket dead so the owner can reconnect.
 */
class RelaySocket(
    private val host: String,
    private val port: Int,
    private val path: String,
    private val token: String,
    private val onText: (String) -> Unit,
    private val onPong: () -> Unit
) {

    @Volatile
    private var sock: SSLSocket? = null

    @Volatile
    private var closed = false

    private var out: OutputStream? = null
    private val random = SecureRandom()
    private val MAX_MESSAGE_BYTES = 4 * 1024 * 1024

    @Volatile
    var lastInboundAt: Long = 0L
        private set

    private var lastPingSentAt: Long = 0L

    /** Connect and upgrade. Null on success, else the failure. */
    fun connect(): String? {
        closed = false
        val keyBytes = ByteArray(16)
        random.nextBytes(keyBytes)
        val key = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
        var raw: Socket? = null
        try {
            require(listOf(path, host, token).none { it.contains('\r') || it.contains('\n') }) {
                "invalid WebSocket handshake value"
            }
            val connectedRaw = Socket()
            raw = connectedRaw
            connectedRaw.connect(InetSocketAddress(host, port), 10_000)
            // getDefault() is declared as SocketFactory on the JDK;
            // cast to SSLSocketFactory so Kotlin sees the layered-socket overload.
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            val s = factory.createSocket(connectedRaw, host, port, true) as SSLSocket
            raw = null
            sock = s
            val params = s.sslParameters
            params.serverNames = listOf(SNIHostName(host))
            params.endpointIdentificationAlgorithm = "HTTPS"
            s.sslParameters = params
            s.soTimeout = 30_000
            s.startHandshake()
            val o = s.outputStream
            out = o
            val req = StringBuilder()
                .append("GET ").append(path).append(" HTTP/1.1\r\n")
                .append("Host: ").append(host).append("\r\n")
                .append("Upgrade: websocket\r\n")
                .append("Connection: Upgrade\r\n")
                .append("Sec-WebSocket-Key: ").append(key)
                .append("\r\n")
                .append("Sec-WebSocket-Version: 13\r\n")
                .append("X-Relay-Token: ").append(token)
                .append("\r\n\r\n")
            o.write(req.toString().toByteArray(Charsets.US_ASCII))
            o.flush()
            val head = readHead(s.inputStream)
                ?: return "socket: no handshake answer"
            val lines = head.split("\r\n")
            val statusLine = lines.firstOrNull() ?: ""
            if (!Regex("^HTTP/1\\.1 101\\b").containsMatchIn(statusLine)) {
                close()
                return "socket: upgrade refused ($statusLine)"
            }
            val accept = lines.firstOrNull {
                it.startsWith("Sec-WebSocket-Accept:", true)
            }?.substringAfter(':')?.trim()
            val expected = Base64.encodeToString(
                MessageDigest.getInstance("SHA-1").digest(
                    (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                        .toByteArray(Charsets.US_ASCII)
                ),
                Base64.NO_WRAP
            )
            if (accept == null || !MessageDigest.isEqual(
                    expected.toByteArray(Charsets.US_ASCII),
                    accept.toByteArray(Charsets.US_ASCII)
                )
            ) {
                close()
                return "socket: bad accept key"
            }
            lastInboundAt = System.currentTimeMillis()
            lastPingSentAt = 0L
            return null
        } catch (e: Exception) {
            try { raw?.close() } catch (_: Exception) { }
            close()
            return "socket: ${e.message?.take(80) ?: "connect failed"}"
        }
    }

    /** Read the HTTP head byte by byte so no frame byte is lost. */
    private fun readHead(input: InputStream): String? {
        val buf = StringBuilder()
        var matched = 0
        val tail = "\r\n\r\n"
        while (buf.length < 16384) {
            val b = input.read()
            if (b < 0) return null
            buf.append(b.toChar())
            matched = if (b.toChar() == tail[matched]) matched + 1
                else if (b.toChar() == tail[0]) 1 else 0
            if (matched == 4) return buf.toString()
        }
        return null
    }

    /**
     * Blocking frame loop. Returns when the socket closes or
     * dies; the owner decides about reconnecting.
     */
    fun runReader() {
        val s = sock ?: return
        val input = s.inputStream
        var fragOpcode = -1
        var frag = java.io.ByteArrayOutputStream()
        try {
            while (!closed) {
                val frame = try {
                    readFrame(input)
                } catch (e: SocketTimeoutException) {
                    tick()
                    continue
                } ?: break
                lastInboundAt = System.currentTimeMillis()
                val (fin, opcode, payload) = frame
                when {
                    opcode >= 8 -> {
                        if (!fin || payload.size > 125) {
                            throw RuntimeException("invalid fragmented/oversized control frame")
                        }
                        when (opcode) {
                            8 -> break
                            9 -> writeFrame(10, payload)
                            10 -> onPong()
                            else -> throw RuntimeException("unknown control opcode")
                        }
                    }
                    opcode == 0 || opcode == 1 || opcode == 2 -> {
                        if (opcode == 0) {
                            if (fragOpcode == -1) throw RuntimeException("unexpected continuation frame")
                        } else {
                            if (fragOpcode != -1) throw RuntimeException("new data frame during fragmented message")
                            fragOpcode = opcode
                            frag = java.io.ByteArrayOutputStream()
                        }
                        if (frag.size().toLong() + payload.size > MAX_MESSAGE_BYTES) {
                            throw RuntimeException("fragmented message too large")
                        }
                        frag.write(payload)
                        if (fin) {
                            if (fragOpcode == 1) {
                                val text = frag.toString("UTF-8")
                                if (text == "pong") onPong()
                                else onText(text)
                            }
                            fragOpcode = -1
                        }
                    }
                    else -> throw RuntimeException("unknown frame opcode")
                }
            }
        } catch (e: Exception) {
            // The socket died; the owner reconnects.
        } finally {
            close()
        }
    }

    /** Silence bookkeeping on the reader's 30 s tick. */
    private fun tick() {
        val now = System.currentTimeMillis()
        if (now - lastInboundAt > 150_000L) {
            throw RuntimeException("socket silent for 150 s")
        }
        if (now - lastInboundAt >= 60_000L &&
            now - lastPingSentAt >= 60_000L
        ) {
            sendText("ping")
            lastPingSentAt = now
        }
    }

    private data class Frame(
        val fin: Boolean,
        val opcode: Int,
        val payload: ByteArray
    )

    private fun readFrame(input: InputStream): Frame? {
        val b0 = input.read()
        if (b0 < 0) return null
        val b1 = readByte(input)
        val fin = b0 and 0x80 != 0
        val opcode = b0 and 0x0F
        val masked = b1 and 0x80 != 0
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) {
            len = ((readByte(input) shl 8) or readByte(input)).toLong()
        } else if (len == 127L) {
            len = 0
            repeat(8) { len = (len shl 8) or readByte(input).toLong() }
        }
        if (len < 0 || len > 4_194_304L) {
            throw RuntimeException("frame too large: $len")
        }
        val maskKey = if (masked) readFully(input, 4) else null
        val payload = readFully(input, len.toInt())
        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor
                    maskKey[i % 4].toInt()).toByte()
            }
        }
        return Frame(fin, opcode, payload)
    }

    private fun readByte(input: InputStream): Int {
        val b = input.read()
        if (b < 0) throw EOFException("socket eof")
        return b
    }

    private fun readFully(input: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) throw EOFException("socket eof")
            off += r
        }
        return buf
    }

    fun sendText(text: String) {
        writeFrame(1, text.toByteArray(Charsets.UTF_8))
    }

    /** Client frames are masked, as RFC 6455 requires. */
    @Synchronized
    private fun writeFrame(opcode: Int, payload: ByteArray) {
        val o = out ?: throw RuntimeException("socket not connected")
        val mask = ByteArray(4)
        random.nextBytes(mask)
        val head = java.io.ByteArrayOutputStream()
        head.write(0x80 or opcode)
        when {
            payload.size < 126 -> head.write(0x80 or payload.size)
            payload.size <= 0xFFFF -> {
                head.write(0x80 or 126)
                head.write((payload.size ushr 8) and 0xFF)
                head.write(payload.size and 0xFF)
            }
            else -> {
                head.write(0x80 or 127)
                var shift = 56
                while (shift >= 0) {
                    head.write(
                        ((payload.size.toLong() ushr shift) and 0xFF)
                            .toInt()
                    )
                    shift -= 8
                }
            }
        }
        head.write(mask)
        o.write(head.toByteArray())
        val masked = ByteArray(payload.size)
        for (i in payload.indices) {
            masked[i] = (payload[i].toInt() xor mask[i % 4].toInt())
                .toByte()
        }
        o.write(masked)
        o.flush()
    }

    fun close() {
        closed = true
        try {
            if (sock?.isClosed == false) writeFrame(8, ByteArray(0))
        } catch (e: Exception) {
            // Already gone.
        }
        try {
            sock?.close()
        } catch (e: Exception) {
            // Already gone.
        }
        sock = null
        out = null
    }
}
