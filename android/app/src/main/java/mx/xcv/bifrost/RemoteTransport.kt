package mx.xcv.bifrost

import android.content.Context
import android.util.Base64
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.KeyPair
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.cert.CertificateException
import java.security.spec.PKCS8EncodedKeySpec
import java.security.interfaces.RSAPublicKey
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal
import kotlin.concurrent.thread

/**
 * The CONTROL tier of the hybrid TV transport (design doc
 * REMOTE-TRANSPORT-DESIGN.md): an Android TV Remote Service
 * v2 client. Pairing speaks the Polo protocol on port 6467
 * and the session speaks the remote protocol on port 6466,
 * both protobuf over TLS with varint length framing; the
 * protobuf codec is hand-rolled below (the app carries no
 * protobuf runtime) and covers only the messages these flows
 * exchange. The client key is a plain software key in
 * app-private storage (see the TLS identity note below).
 * Server authentication comes from the pairing exchange
 * itself: the secret the client sends is a hash over both
 * certificates and the code the TV displays, so a wrong
 * endpoint cannot complete pairing; the TLS layer therefore
 * accepts the TV's self-signed certificate as the reference
 * implementation does.
 *
 * Phase 0 (the spike that verified this protocol against the
 * real TV) passed its field test on 2026-12-21: pairing,
 * session and key delivery all work on the owner's firmware.
 * The session is opened on demand by the control routing in
 * Connections and kept alive by the server's pings; any
 * failure degrades the link to ADB-only behavior, never
 * below the pre-hybrid baseline.
 */
object RemoteTransport {

    private const val PAIRING_PORT = 6467
    private const val SESSION_PORT = 6466
    private const val TV_ON_FRESH_MS = 600_000L
    private const val PREFS = "bifrost_remote"
    private const val LEGACY_PREFS = "bifrost_remote_spike"

    // The pairing identity (key, certificate, paired flag)
    // started life under the spike's prefs file; it is copied
    // across once so an existing pairing survives the rename.
    @Volatile
    private var migrationDone = false

    private val migrationLock = Any()

    private fun prefs(context: Context):
        android.content.SharedPreferences {
        val p = context.getSharedPreferences(
            PREFS, Context.MODE_PRIVATE
        )
        if (!migrationDone) {
            synchronized(migrationLock) {
                if (!p.contains("key_pkcs8")) {
                    val legacy = context.getSharedPreferences(
                        LEGACY_PREFS, Context.MODE_PRIVATE
                    )
                    if (legacy.contains("key_pkcs8")) {
                        val e = p.edit()
                        for (k in listOf("key_pkcs8", "cert_der")) {
                            legacy.getString(k, null)?.let {
                                e.putString(k, it)
                            }
                        }
                        if (legacy.getBoolean("paired", false)) {
                            e.putBoolean("paired", true)
                        }
                        e.apply()
                    }
                    legacy.edit().clear().apply()
                }
            }
            migrationDone = true
        }
        return p
    }

    // Feature bits the session asks for, intersected with
    // what the TV offers: PING(1) | KEY(2) | IME(4) | POWER(32)
    // | VOLUME(64) | APP_LINK(512). Voice (8) is deliberately
    // not claimed: this client has no voice channel, and
    // claiming it would invite voice sessions it cannot serve.
    // The IME bit is what opens the text channel (spike-verified
    // 2026-12-24: without it the TV sends no IME messages).
    private const val FEATURES = 1 or 2 or 4 or 32 or 64 or 512

    const val KEY_HOME = 3
    const val KEY_BACK = 4
    const val KEY_DPAD_UP = 19
    const val KEY_DPAD_DOWN = 20
    const val KEY_DPAD_LEFT = 21
    const val KEY_DPAD_RIGHT = 22
    const val KEY_DPAD_CENTER = 23
    const val KEY_VOLUME_UP = 24
    const val KEY_VOLUME_DOWN = 25
    const val KEY_POWER = 26
    const val KEY_VOLUME_MUTE = 164
    const val KEY_ASSIST = 219
    const val KEY_DEL = 67

    @Volatile
    var status: String = "Idle"
        private set
    @Volatile
    var deviceInfo: String? = null
        private set
    @Volatile
    var volumeInfo: String? = null
        private set
    @Volatile
    var tvOn: Boolean? = null
        private set
    @Volatile
    var tvOnMs: Long = 0L
        private set

    @Volatile
    private var session: Session? = null
    val sessionReady: Boolean get() = session?.ready == true

    fun pairedFlag(context: Context): Boolean =
        prefs(context).getBoolean("paired", false)

    fun isPaired(context: Context): Boolean = pairedFlag(context)

    fun isLive(): Boolean {
        val s = session
        return s != null && s.ready && !s.dead
    }

    /** The power reading is trusted only while fresh:
     *  this firmware does not re-report the power state
     *  when it changes mid-session, so an old reading is
     *  history, not current state. The keeper recycles
     *  the session past the window so a fresh
     *  remote_start replaces the reading. */
    fun tvOnFresh(): Boolean {
        if (tvOn == null) return false
        return System.currentTimeMillis() - tvOnMs <
            TV_ON_FRESH_MS
    }

    @Volatile
    var pairingLost: Boolean = false
        private set

    @Volatile
    private var lastError: String? = null

    @Volatile
    private var lastAttemptMs: Long = 0L

    private val sessionLock = Any()

    /** One line for the TV sheet: where the control tier
     *  stands, in the homologated short vocabulary. */
    fun stateLine(context: Context): String = when {
        pairingLost ->
            "Remote \u00b7 Pairing lost"
        !isPaired(context) ->
            "Remote \u00b7 Not paired"
        isLive() ->
            "Remote \u00b7 Connected" +
                (deviceInfo?.let { " \u00b7 $it" } ?: "")
        else ->
            "Remote \u00b7 Paired"
    }

    // ---------------------------------------------------------------
    // TLS identity
    //
    // The client key lives in app-private storage, NOT in the
    // Android Keystore. Two field builds died inside Conscrypt's
    // RSA routines while signing with a Keystore-backed key
    // (error 04000044, 2026-12-20; authorizing RSA-PSS for
    // TLS 1.3 did not cure it), and every working implementation
    // of this protocol keeps a plain software key, so the spike
    // does the same. The certificate is built by hand (DER
    // below) with the extensions the reference implementation
    // emits: basic constraints, key usage, subject and
    // authority key identifiers.
    // ---------------------------------------------------------------

    private data class KeyMaterial(
        val privateKey: PrivateKey,
        val certificate: X509Certificate
    )

    @Volatile
    private var material: KeyMaterial? = null

    @Volatile
    var tlsInfo: String = ""
        private set

    private fun keyMaterial(context: Context): KeyMaterial {
        material?.let { return it }
        synchronized(this) {
            material?.let { return it }
            val prefs = prefs(context)
            val loaded = try {
                val keyB64 = prefs.getString("key_pkcs8", null)
                val certB64 = prefs.getString("cert_der", null)
                if (keyB64 != null && certB64 != null) {
                    val priv = KeyFactory.getInstance("RSA")
                        .generatePrivate(
                            PKCS8EncodedKeySpec(
                                Base64.decode(keyB64, Base64.NO_WRAP)
                            )
                        )
                    val cert = CertificateFactory
                        .getInstance("X.509")
                        .generateCertificate(
                            ByteArrayInputStream(
                                Base64.decode(
                                    certB64, Base64.NO_WRAP
                                )
                            )
                        ) as X509Certificate
                    KeyMaterial(priv, cert)
                } else {
                    null
                }
            } catch (e: Exception) {
                null
            }
            val km = loaded ?: generateKeyMaterial().also { fresh ->
                prefs.edit()
                    .putString(
                        "key_pkcs8",
                        Base64.encodeToString(
                            fresh.privateKey.encoded, Base64.NO_WRAP
                        )
                    )
                    .putString(
                        "cert_der",
                        Base64.encodeToString(
                            fresh.certificate.encoded, Base64.NO_WRAP
                        )
                    )
                    .remove("paired")
                    .apply()
            }
            material = km
            return km
        }
    }

    private fun generateKeyMaterial(): KeyMaterial {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val kp = kpg.generateKeyPair()
        return KeyMaterial(kp.private, buildSelfSignedCert(kp))
    }

    private fun derLength(len: Int): ByteArray =
        if (len < 0x80) {
            byteArrayOf(len.toByte())
        } else {
            val bytes = mutableListOf<Byte>()
            var v = len
            while (v > 0) {
                bytes.add(0, (v and 0xFF).toByte())
                v = v shr 8
            }
            byteArrayOf(
                (0x80 or bytes.size).toByte(),
                *bytes.toByteArray()
            )
        }

    private fun der(tag: Int, content: ByteArray): ByteArray =
        byteArrayOf(tag.toByte()) + derLength(content.size) + content

    private fun derSequence(content: ByteArray): ByteArray =
        der(0x30, content)

    private fun derInteger(v: BigInteger): ByteArray =
        der(0x02, v.toByteArray())

    private fun derUtcTime(d: Date): ByteArray {
        val f = java.text.SimpleDateFormat(
            "yyMMddHHmmss'Z'", java.util.Locale.US
        )
        f.timeZone = java.util.TimeZone.getTimeZone("UTC")
        return der(0x17, f.format(d).toByteArray(Charsets.US_ASCII))
    }

    // AlgorithmIdentifier for rsaEncryption (OID
    // 1.2.840.113549.1.1.1) with NULL parameters.
    private fun rsaAlgId(): ByteArray = byteArrayOf(
        0x30, 0x0D, 0x06, 0x09, 0x2A, 0x86.toByte(), 0x48,
        0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x01,
        0x05, 0x00
    )

    // AlgorithmIdentifier for sha256WithRSAEncryption (OID
    // 1.2.840.113549.1.1.11) with NULL parameters.
    private fun sha256WithRsaAlgId(): ByteArray = byteArrayOf(
        0x30, 0x0D, 0x06, 0x09, 0x2A, 0x86.toByte(), 0x48,
        0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B,
        0x05, 0x00
    )

    private fun derExtension(
        oid: ByteArray, critical: Boolean, valueDer: ByteArray
    ): ByteArray {
        var body = der(0x06, oid)
        if (critical) body += byteArrayOf(0x01, 0x01, 0xFF.toByte())
        body += der(0x04, valueDer)
        return derSequence(body)
    }

    private fun buildSelfSignedCert(kp: KeyPair): X509Certificate {
        val pub = kp.public as RSAPublicKey
        val rsaPubDer = derSequence(
            derInteger(pub.modulus) + derInteger(pub.publicExponent)
        )
        val spki = derSequence(
            rsaAlgId() + der(0x03, byteArrayOf(0) + rsaPubDer)
        )
        // Subject key identifier, RFC 5280 method 1: SHA-1 of
        // the public key value (the RSAPublicKey bytes).
        val skid = MessageDigest.getInstance("SHA-1")
            .digest(rsaPubDer)
        val extensions = der(
            0xA3,
            derSequence(
                derExtension(
                    byteArrayOf(0x55, 0x1D, 0x13), true,
                    derSequence(ByteArray(0))
                ) + derExtension(
                    byteArrayOf(0x55, 0x1D, 0x0F), true,
                    byteArrayOf(0x03, 0x02, 0x05, 0xA0.toByte())
                ) + derExtension(
                    byteArrayOf(0x55, 0x1D, 0x0E), false,
                    der(0x04, skid)
                ) + derExtension(
                    byteArrayOf(0x55, 0x1D, 0x23), false,
                    derSequence(
                        byteArrayOf(0x80.toByte()) +
                            derLength(skid.size) + skid
                    )
                )
            )
        )
        val name = X500Principal("CN=Bifrost Remote").encoded
        val now = System.currentTimeMillis()
        val validity = derSequence(
            derUtcTime(Date(now - 86_400_000L)) +
                derUtcTime(Date(now + 315_360_000_000L))
        )
        val tbs = derSequence(
            der(0xA0, derInteger(BigInteger.valueOf(2))) +
                derInteger(BigInteger(128, SecureRandom())) +
                sha256WithRsaAlgId() +
                name +
                validity +
                name +
                spki +
                extensions
        )
        val sig = java.security.Signature.getInstance("SHA256withRSA")
        sig.initSign(kp.private)
        sig.update(tbs)
        val cert = derSequence(
            tbs + sha256WithRsaAlgId() + der(
                0x03,
                byteArrayOf(0) + sig.sign()
            )
        )
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(cert))
            as X509Certificate
    }

    private fun errorChain(e: Throwable): String {
        val parts = mutableListOf<String>()
        var cur: Throwable? = e
        while (cur != null && parts.size < 4) {
            parts += (cur.message ?: cur.javaClass.simpleName)
            cur = cur.cause
        }
        return parts.joinToString(" <- ")
    }

    private class SpikeKeyManager(
        private val km: KeyMaterial
    ) : X509KeyManager {
        override fun getClientAliases(
            keyType: String?,
            issuers: Array<out java.security.Principal>?
        ): Array<String> = arrayOf("bifrost")

        override fun chooseClientAlias(
            keyType: Array<out String>?,
            issuers: Array<out java.security.Principal>?,
            socket: java.net.Socket?
        ): String = "bifrost"

        override fun getServerAliases(
            keyType: String?,
            issuers: Array<out java.security.Principal>?
        ): Array<String>? = null

        override fun chooseServerAlias(
            keyType: String?,
            issuers: Array<out java.security.Principal>?,
            socket: java.net.Socket?
        ): String? = null

        override fun getCertificateChain(
            alias: String?
        ): Array<X509Certificate> = arrayOf(km.certificate)

        override fun getPrivateKey(alias: String?): PrivateKey =
            km.privateKey
    }

    private fun connectTls(
        context: Context, host: String, port: Int, timeoutMs: Int
    ): SSLSocket {
        val ctx = SSLContext.getInstance("TLS")
        val pinnedTrust = object : X509TrustManager {
            override fun checkClientTrusted(
                chain: Array<out X509Certificate>?, authType: String?
            ) = Unit

            override fun checkServerTrusted(
                chain: Array<out X509Certificate>?, authType: String?
            ) {
                if (port != SESSION_PORT) return
                val cert = chain?.firstOrNull()
                    ?: throw CertificateException("TV certificate missing")
                val store = prefs(context)
                val actual = MessageDigest.getInstance("SHA-256")
                    .digest(cert.encoded)
                    .joinToString("") { "%02x".format(it) }
                val expected = store.getString("tv_cert_sha256", null)
                if (expected == null) {
                    // Upgrade path for TVs paired before certificate pinning
                    // existed. Only an already-paired device may establish the
                    // first pin; persist synchronously before accepting TLS.
                    if (!store.getBoolean("paired", false) ||
                        !store.edit().putString("tv_cert_sha256", actual).commit()
                    ) {
                        throw CertificateException("TV certificate pin unavailable; pair again")
                    }
                } else if (!MessageDigest.isEqual(
                        expected.toByteArray(Charsets.US_ASCII),
                        actual.toByteArray(Charsets.US_ASCII)
                    )
                ) {
                    throw CertificateException("TV certificate pin mismatch")
                }
            }

            override fun getAcceptedIssuers():
                Array<X509Certificate> = emptyArray()
        }
        ctx.init(
            arrayOf(SpikeKeyManager(keyMaterial(context))),
            arrayOf(pinnedTrust),
            SecureRandom()
        )
        var rawSocket: java.net.Socket? = null
        var tlsSocket: SSLSocket? = null
        try {
            val connectedRaw = java.net.Socket()
            rawSocket = connectedRaw
            connectedRaw.connect(InetSocketAddress(host, port), timeoutMs)
            val wrapped = ctx.socketFactory.createSocket(
                connectedRaw, host, port, true
            ) as SSLSocket
            tlsSocket = wrapped
            rawSocket = null
            wrapped.soTimeout = timeoutMs
            wrapped.startHandshake()
        } catch (e: Exception) {
            try { tlsSocket?.close() } catch (_: Exception) { }
            try { rawSocket?.close() } catch (_: Exception) { }
            throw e
        }
        val sock = tlsSocket ?: throw IllegalStateException("TLS socket unavailable")
        tlsInfo = try {
            "${sock.session.protocol}/" +
                sock.session.cipherSuite
        } catch (e: Exception) {
            ""
        }
        return sock
    }

    // -----------------------------------------------------
    // TV address: the host part of the saved ADB endpoint,
    // private LAN only (same rule as the Cast client).
    // -----------------------------------------------------

    private fun tvHost(context: Context): String? {
        val host = Connections.tvEndpoint(context)
            .substringBefore(":")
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

    // -----------------------------------------------------
    // Minimal protobuf codec (varint + length-delimited)
    // -----------------------------------------------------

    private class ProtoWriter {
        private val buf = ByteArrayOutputStream()

        fun varint(v: Long): ProtoWriter {
            var x = v
            while (true) {
                val b = (x and 0x7F).toInt()
                x = x ushr 7
                if (x == 0L) {
                    buf.write(b)
                    break
                }
                buf.write(b or 0x80)
            }
            return this
        }

        private fun tag(field: Int, wire: Int): ProtoWriter =
            varint(((field shl 3) or wire).toLong())

        fun int(field: Int, v: Long): ProtoWriter {
            tag(field, 0)
            return varint(v)
        }

        fun bytes(field: Int, data: ByteArray): ProtoWriter {
            tag(field, 2)
            varint(data.size.toLong())
            buf.write(data)
            return this
        }

        fun str(field: Int, s: String): ProtoWriter =
            bytes(field, s.toByteArray(Charsets.UTF_8))

        fun msg(field: Int, payload: ByteArray): ProtoWriter =
            bytes(field, payload)

        fun build(): ByteArray = buf.toByteArray()
    }

    /** A parsed message: field number to values, in order. */
    private class ProtoMsg(data: ByteArray) {
        val fields = LinkedHashMap<Int, MutableList<Any>>()

        init {
            var i = 0
            fun readVarint(): Long {
                var result = 0L
                var shift = 0
                var terminated = false
                while (i < data.size) {
                    val b = data[i].toInt() and 0xFF
                    i++
                    result = result or
                        ((b and 0x7F).toLong() shl shift)
                    if (b and 0x80 == 0) {
                        terminated = true
                        break
                    }
                    shift += 7
                    if (shift >= 64) throw IllegalArgumentException("varint too long")
                }
                if (!terminated) throw IllegalArgumentException("truncated varint")
                return result
            }
            while (i < data.size) {
                val tagVal = readVarint()
                val field = (tagVal ushr 3).toInt()
                when (val wire = (tagVal and 0x7).toInt()) {
                    0 -> fields.getOrPut(field) { mutableListOf() }
                        .add(readVarint())
                    1 -> {
                        if (i < 0 || data.size - i < 8) {
                            throw IllegalArgumentException("truncated fixed64 field")
                        }
                        fields.getOrPut(field) { mutableListOf() }
                            .add(data.copyOfRange(i, i + 8))
                        i += 8
                    }
                    2 -> {
                        val lenLong = readVarint()
                        if (lenLong < 0 || lenLong > (data.size - i).toLong()) {
                            throw IllegalArgumentException("invalid length-delimited field")
                        }
                        val len = lenLong.toInt()
                        fields.getOrPut(field) { mutableListOf() }
                            .add(data.copyOfRange(i, i + len))
                        i += len
                    }
                    5 -> {
                        if (i < 0 || data.size - i < 4) {
                            throw IllegalArgumentException("truncated fixed32 field")
                        }
                        fields.getOrPut(field) { mutableListOf() }
                            .add(data.copyOfRange(i, i + 4))
                        i += 4
                    }
                    else -> throw IllegalArgumentException(
                        "bad wire type $wire"
                    )
                }
            }
        }

        fun has(field: Int): Boolean = fields.containsKey(field)

        fun long(field: Int): Long? =
            fields[field]?.firstOrNull() as? Long

        fun bytes(field: Int): ByteArray? =
            fields[field]?.firstOrNull() as? ByteArray

        fun msg(field: Int): ProtoMsg? =
            bytes(field)?.let { ProtoMsg(it) }

        fun str(field: Int): String? =
            bytes(field)?.toString(Charsets.UTF_8)
    }

    private fun writeDelimited(out: OutputStream, payload: ByteArray) {
        val w = ProtoWriter()
        w.varint(payload.size.toLong())
        out.write(w.build())
        out.write(payload)
        out.flush()
    }

    /** Null on a clean EOF before the first byte. */
    private fun readDelimited(input: InputStream): ByteArray? {
        var result = 0L
        var shift = 0
        var first = true
        while (true) {
            val b = input.read()
            if (b < 0) {
                if (first) return null
                throw EOFException("eof inside length")
            }
            first = false
            result = result or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) break
            shift += 7
            if (shift >= 35) throw EOFException("length varint too long")
        }
        // Validate before narrowing to Int: a 33–35 bit value
        // must not wrap into a small positive allocation.
        if (result < 0L || result > 1_048_576L) {
            throw EOFException("implausible message length $result")
        }
        val len = result.toInt()
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n < 0) throw EOFException("eof inside message")
            off += n
        }
        return buf
    }

    // -----------------------------------------------------
    // Pairing (Polo protocol, port 6467)
    // -----------------------------------------------------

    private fun minimalBytes(v: BigInteger): ByteArray {
        val b = v.toByteArray()
        return if (b.size > 1 && b[0] == 0.toByte()) {
            b.copyOfRange(1, b.size)
        } else {
            b
        }
    }

    private fun hexToBytes(s: String): ByteArray {
        require(s.length % 2 == 0) { "odd hex length" }
        return ByteArray(s.length / 2) { i ->
            val hi = Character.digit(s[2 * i], 16)
            val lo = Character.digit(s[2 * i + 1], 16)
            require(hi >= 0 && lo >= 0) { "not hex" }
            ((hi shl 4) + lo).toByte()
        }
    }

    /**
     * The Polo secret: SHA-256 over the RSA modulus and
     * exponent of both certificates (minimal big-endian)
     * and the last two bytes of the displayed code. The
     * digest's first byte must equal the code's first byte;
     * that check is what binds the code to the certificates.
     */
    private fun pairingSecret(
        client: X509Certificate,
        server: X509Certificate,
        codeTail: ByteArray
    ): ByteArray {
        fun parts(cert: X509Certificate): Pair<ByteArray, ByteArray> {
            val pk = cert.publicKey as RSAPublicKey
            return minimalBytes(pk.modulus) to
                minimalBytes(pk.publicExponent)
        }
        val (cm, ce) = parts(client)
        val (sm, se) = parts(server)
        val md = MessageDigest.getInstance("SHA-256")
        md.update(cm)
        md.update(ce)
        md.update(sm)
        md.update(se)
        md.update(codeTail)
        return md.digest()
    }

    /**
     * Runs the pairing handshake on the caller's thread.
     * [codeProvider] is invoked once the TV is showing the
     * code; it blocks until the user submits or cancels
     * (null). Returns a human-readable outcome.
     */
    fun pair(
        context: Context,
        codeProvider: () -> String?
    ): String {
        val host = tvHost(context) ?: return "No TV address: " +
            "the saved endpoint is not a private LAN address."
        var sock: SSLSocket? = null
        try {
            val km = keyMaterial(context)
            sock = connectTls(context, host, PAIRING_PORT, 12_000)
            val serverCert = sock.session.peerCertificates
                .firstOrNull() as? X509Certificate
                ?: return "The TV presented no certificate."
            val out = sock.outputStream
            val inp = sock.inputStream
            fun baseMsg(): ProtoWriter =
                ProtoWriter().int(1, 2).int(2, 200)
            val req = ProtoWriter()
                .str(1, "atvremote").str(2, "Bifröst").build()
            writeDelimited(out, baseMsg().msg(10, req).build())
            status = "Pairing requested"
            var sentSecret = false
            while (true) {
                val raw = readDelimited(inp)
                    ?: return "The TV closed the pairing connection."
                val m = try {
                    ProtoMsg(raw)
                } catch (e: Exception) {
                    continue
                }
                val st = m.long(2)
                if (st != null && st != 200L) {
                    return "The TV answered pairing status $st."
                }
                when {
                    m.has(11) -> {
                        val enc = ProtoWriter()
                            .int(1, 3).int(2, 6).build()
                        val opts = ProtoWriter()
                            .msg(1, enc).int(3, 1).build()
                        writeDelimited(
                            out, baseMsg().msg(20, opts).build()
                        )
                    }
                    m.has(20) -> {
                        val enc = ProtoWriter()
                            .int(1, 3).int(2, 6).build()
                        val cfg = ProtoWriter()
                            .msg(1, enc).int(2, 1).build()
                        writeDelimited(
                            out, baseMsg().msg(30, cfg).build()
                        )
                    }
                    m.has(31) -> {
                        status = "Waiting for the code on the TV"
                        val code = codeProvider()?.trim()
                            ?.uppercase()
                        if (code.isNullOrEmpty()) {
                            return "Pairing cancelled."
                        }
                        val codeBytes = try {
                            hexToBytes(code)
                        } catch (e: Exception) {
                            return "The code must be 6 hex characters."
                        }
                        if (codeBytes.size != 3) {
                            return "The code must be 6 hex characters."
                        }
                        val secret = pairingSecret(
                            km.certificate,
                            serverCert,
                            codeBytes.copyOfRange(1, 3)
                        )
                        if (secret[0] != codeBytes[0]) {
                            return "The code did not check out " +
                                "against the certificates."
                        }
                        val sec = ProtoWriter()
                            .bytes(1, secret).build()
                        writeDelimited(
                            out, baseMsg().msg(40, sec).build()
                        )
                        sentSecret = true
                        status = "Code sent, waiting for the TV"
                    }
                    m.has(41) -> {
                        prefs(context).edit()
                            .putString(
                                "tv_cert_sha256",
                                MessageDigest.getInstance("SHA-256")
                                    .digest(serverCert.encoded)
                                    .joinToString("") { "%02x".format(it) }
                            )
                            .putBoolean("paired", true).apply()
                        pairingLost = false
                        startKeeper(context)
                        status = "Paired"
                        return "Paired with the TV."
                    }
                    else -> {
                        if (sentSecret) {
                            return "The TV did not confirm the pairing."
                        }
                    }
                }
            }
        } catch (e: Exception) {
            status = "Pairing failed"
            return "Pairing failed: " +
                errorChain(e)
        } finally {
            try {
                sock?.close()
            } catch (e: Exception) {
            }
        }
    }

    // -----------------------------------------------------
    // Session (remote protocol, port 6466)
    // -----------------------------------------------------

    private class Session(val sock: SSLSocket) {
        val out: OutputStream = sock.outputStream

        @Volatile
        var ready = false

        @Volatile
        var dead = false
        var activeFeatures: Int = 0
        val startedLatch = CountDownLatch(1)

        fun send(payload: ByteArray) {
            synchronized(out) { writeDelimited(out, payload) }
        }

        fun close() {
            dead = true
            try {
                sock.close()
            } catch (e: Exception) {
            }
        }
    }

    @Volatile
    private var keeperStarted = false

    /**
     * Starts the session keeper (idempotent): a daemon
     * thread that keeps the remote session open whenever the
     * TV is reachable, reconnecting with backoff (15 s
     * doubling to 120 s). The design (section 7) counts on
     * the session surviving into standby, and the field test
     * of 2026-12-21 proved why: a fresh session cannot be
     * opened to a TV in deep standby (its remote service
     * stops accepting connections), while a session opened
     * while the TV was awake kept delivering keys inside
     * standby. The wake path therefore depends on the
     * session already being there when the TV falls asleep,
     * which only a maintained session guarantees.
     */
    fun startKeeper(context: Context) {
        synchronized(sessionLock) {
            if (keeperStarted) return
            keeperStarted = true
        }
        val app = context.applicationContext
        thread(name = "remote-transport-keeper", isDaemon = true) {
            var backoffMs = 15_000L
            while (true) {
                try {
                    if (!isPaired(app)) {
                        Thread.sleep(30_000L)
                        continue
                    }
                    if (isLive()) {
                        if (tvOn != null && !tvOnFresh()) {
                            // The power reading aged out;
                            // recycle the session so a
                            // fresh remote_start replaces
                            // it with the current state.
                            disconnect()
                            continue
                        }
                        backoffMs = 15_000L
                        Thread.sleep(5_000L)
                        continue
                    }
                    val ok = synchronized(sessionLock) {
                        if (isLive()) {
                            true
                        } else {
                            lastAttemptMs =
                                System.currentTimeMillis()
                            val err = openSession(app)
                            if (err == null) {
                                lastError = null
                                pairingLost = false
                                true
                            } else {
                                lastError = err
                                false
                            }
                        }
                    }
                    if (ok) {
                        backoffMs = 15_000L
                        Thread.sleep(5_000L)
                    } else {
                        Thread.sleep(backoffMs)
                        backoffMs =
                            (backoffMs * 2).coerceAtMost(120_000L)
                    }
                } catch (e: InterruptedException) {
                    return@thread
                } catch (e: Exception) {
                    try {
                        Thread.sleep(30_000L)
                    } catch (ie: InterruptedException) {
                        return@thread
                    }
                }
            }
        }
    }

    /**
     * Opens the session if it is not live. Blocking; callers
     * run on background threads. Attempts are throttled after
     * a failure so a dead remote service cannot tax every
     * control action: the ADB tier answers in the meantime
     * and the remote tier retries at most every 15 seconds.
     * Also starts the keeper, so the session stays up after
     * this first open.
     */
    fun ensureSession(context: Context): Boolean {
        startKeeper(context)
        if (isLive()) return true
        if (!isPaired(context)) return false
        synchronized(sessionLock) {
            if (isLive()) return true
            val nowMs = System.currentTimeMillis()
            if (lastError != null &&
                nowMs - lastAttemptMs < 15_000L
            ) {
                return false
            }
            lastAttemptMs = nowMs
            val err = openSession(context)
            if (err == null) {
                lastError = null
                pairingLost = false
                return true
            }
            lastError = err
            return false
        }
    }

    /** Returns null on success, an error line on failure. */
    private fun openSession(context: Context): String? {
        disconnect()
        val host = tvHost(context)
            ?: return "the saved endpoint is not a private " +
                "LAN address"
        return try {
            val sock = connectTls(context, host, SESSION_PORT, 6_000)
            sock.soTimeout = 20_000
            val s = Session(sock)
            session = s
            status = "Remote session connecting"
            thread(name = "remote-transport-session") {
                sessionLoop(s)
            }
            if (s.startedLatch.await(8, TimeUnit.SECONDS) &&
                s.ready
            ) {
                status = "Remote session live"
                null
            } else {
                disconnect()
                "the TV did not complete the remote handshake"
            }
        } catch (e: javax.net.ssl.SSLException) {
            // The handshake itself was refused: the TV no
            // longer trusts this certificate (factory reset
            // or a pairing removed on the TV side).
            pairingLost = true
            status = "Remote pairing lost"
            errorChain(e)
        } catch (e: Exception) {
            status = "Remote connect failed"
            errorChain(e)
        }
    }

    private fun sessionLoop(s: Session) {
        val inp = s.sock.inputStream
        try {
            while (!s.dead) {
                val raw = readDelimited(inp) ?: break
                val m = try {
                    ProtoMsg(raw)
                } catch (e: Exception) {
                    continue
                }
                when {
                    m.has(1) -> {
                        val cfg = m.msg(1)
                        val supported =
                            (cfg?.long(1) ?: 0).toInt()
                        val info = cfg?.msg(2)
                        val names = listOfNotNull(
                            info?.str(2)?.takeIf { it.isNotEmpty() },
                            info?.str(1)?.takeIf { it.isNotEmpty() }
                        )
                        val appV = info?.str(6)
                        deviceInfo = (
                            names.joinToString(" ") +
                                (appV?.let { " · Remote $it" }
                                    ?: "")
                            ).trim().ifEmpty { null }
                        s.activeFeatures = FEATURES and supported
                        val di = ProtoWriter()
                            .int(3, 1).str(4, "1")
                            .str(5, "atvremote").str(6, "1.0.0")
                            .build()
                        val cfgPayload = ProtoWriter()
                            .int(1, s.activeFeatures.toLong())
                            .msg(2, di).build()
                        s.send(
                            ProtoWriter().msg(1, cfgPayload).build()
                        )
                    }
                    m.has(2) -> {
                        val payload = ProtoWriter()
                            .int(1, s.activeFeatures.toLong())
                            .build()
                        s.send(
                            ProtoWriter().msg(2, payload).build()
                        )
                    }
                    m.has(8) -> {
                        val v = m.msg(8)?.long(1) ?: 0
                        val payload = ProtoWriter()
                            .int(1, v).build()
                        s.send(
                            ProtoWriter().msg(9, payload).build()
                        )
                    }
                    m.has(40) -> {
                        tvOn = (m.msg(40)?.long(1) ?: 0) != 0L
                        tvOnMs = System.currentTimeMillis()
                        s.ready = true
                        s.startedLatch.countDown()
                    }
                    m.has(50) -> {
                        val v = m.msg(50)
                        val level = v?.long(7)
                        val max = v?.long(6)
                        val muted = (v?.long(8) ?: 0) != 0L
                        if (level != null && max != null) {
                            volumeInfo = "Volume $level/$max" +
                                if (muted) " · Muted" else ""
                        }
                    }
                    m.has(20) -> {
                        val inject = m.msg(20)
                        inject?.msg(1)?.long(1)?.let {
                            imeCounter = it.toInt()
                            hasImeCounter = true
                        }
                        inject?.msg(2)?.let { noteImeField(it) }
                    }
                    m.has(22) -> {
                        m.msg(22)?.msg(2)?.let { noteImeField(it) }
                    }
                    m.has(21) -> {
                        val batch = m.msg(21)
                        if (!hasImeCounter) {
                            batch?.long(1)?.let {
                                imeCounter = it.toInt()
                                hasImeCounter = true
                            }
                        }
                        if (!hasImeFieldCounter) {
                            batch?.long(2)?.let {
                                imeFieldCounter = it.toInt()
                                hasImeFieldCounter = true
                            }
                        }
                    }
                    m.has(3) -> {
                        status = "The TV sent a remote error"
                    }
                }
            }
        } catch (e: Exception) {
            // The loop ends; the finally block reports it.
        } finally {
            s.dead = true
            if (session === s) {
                session = null
                imeState = null
                hasImeCounter = false
                hasImeFieldCounter = false
                // The power state belonged to this session;
                // a dead session knows nothing about the TV.
                tvOn = null
                tvOnMs = 0L
                status = "Remote session closed"
            }
        }
    }

    // --- IME (text) channel -----------------------------------
    // Once the IME feature is negotiated, the TV announces text
    // fields on this tier: message 20 carries the app info and
    // the field status, message 22 is the explicit
    // show-the-keyboard request carrying the field status, and
    // edits go back as message 21 batch edits echoing the
    // announced counters (layout per the public protocol
    // definition of the TV remote service).

    /** The TV's current text field, as last announced. */
    class ImeState(
        val label: String,
        val value: String,
        val selectionStart: Int,
        val selectionEnd: Int,
        val atMs: Long
    )

    @Volatile
    var imeState: ImeState? = null
        private set

    @Volatile
    private var imeCounter: Int = 0

    @Volatile
    private var imeFieldCounter: Int = 0

    @Volatile
    private var hasImeCounter: Boolean = false

    @Volatile
    private var hasImeFieldCounter: Boolean = false

    /**
     * Called on the session thread whenever the TV announces a
     * text field (messages 20 and 22). The remote sheet listens
     * while it is open so its keyboard area can open on its own.
     */
    @Volatile
    var imeListener: ((ImeState) -> Unit)? = null

    private fun noteImeField(st: ProtoMsg) {
        st.long(1)?.let {
            imeFieldCounter = it.toInt()
            hasImeFieldCounter = true
        }
        val state = ImeState(
            label = st.str(6) ?: "",
            value = st.str(2) ?: "",
            selectionStart = (st.long(3) ?: 0).toInt(),
            selectionEnd = (st.long(4) ?: 0).toInt(),
            atMs = System.currentTimeMillis()
        )
        imeState = state
        try {
            imeListener?.invoke(state)
        } catch (e: Exception) {
            // A listener's failure must not kill the session.
        }
    }

    /**
     * Send text over the CONTROL tier's IME channel, inserted at
     * the field's cursor. False when no session is live or the
     * TV has not announced a text field this session; the caller
     * falls back to the debug tier's input text. The edit object spans the announced value's full
     * range, so a send replaces the field's content
     * instead of appending behind it.
     */
    fun sendImeText(text: String): Boolean {
        val s = session ?: return false
        if (s.dead || !hasImeFieldCounter) return false
        // The edit spans the field's whole current content
        // (Luis, 2026-12-24): start 0, end at the length of
        // the value the TV last announced, the new text in
        // its place. The first version inserted at the end,
        // so correcting a text stacked the new copy behind
        // the old one.
        val oldLen = imeState?.value?.length ?: 0
        if (text.isEmpty() && oldLen == 0) return false
        val obj = ProtoWriter()
            .int(1, 0)
            .int(2, oldLen.toLong())
            .str(3, text)
            .build()
        val edit = ProtoWriter()
            .int(1, 1)
            .msg(2, obj)
            .build()
        val batch = ProtoWriter()
            .int(1, imeCounter.toLong())
            .int(2, imeFieldCounter.toLong())
            .msg(3, edit)
            .build()
        return try {
            s.send(ProtoWriter().msg(21, batch).build())
            // Keep the local mirror at what the TV now
            // holds, even before its echo status arrives.
            imeState?.let {
                imeState = ImeState(
                    it.label, text, text.length, text.length,
                    System.currentTimeMillis()
                )
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * CONTROL-tier key delivery. Returns true when the key
     * reached the TV over the remote session; false hands the
     * action to the ADB tier, per the design's routing rule.
     */
    fun sendKey(context: Context, keyCode: Int): Boolean {
        if (!ensureSession(context)) return false
        val s = session ?: return false
        return try {
            val inject = ProtoWriter()
                .int(1, keyCode.toLong()).int(2, 3).build()
            s.send(ProtoWriter().msg(10, inject).build())
            true
        } catch (e: Exception) {
            s.close()
            if (session === s) session = null
            false
        }
    }

    fun disconnect() {
        session?.close()
        session = null
        imeState = null
        hasImeCounter = false
        hasImeFieldCounter = false
        tvOn = null
        tvOnMs = 0L
    }
}
