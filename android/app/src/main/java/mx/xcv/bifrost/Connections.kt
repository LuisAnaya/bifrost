package mx.xcv.bifrost

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.github.muntashirakon.adb.android.AdbMdns
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import kotlin.concurrent.thread

/**
 * Registry of the bridge's device connections (this phone, the TV, and any
 * ad-hoc endpoint), plus the shell execution engine behind POST /adb.
 * Mirrors the semantics of the Python bridge server it replaces.
 */
object Connections {

    private const val PREFS = "bifrost"
    private const val DEFAULT_TV_ENDPOINT = "192.168.1.100:5555"
    private const val DEFAULT_RELAY_URL =
        "https://bifrost.xcv-cloud.workers.dev"
    private const val MAX_OUT = 8 * 1024 * 1024

    val phone = DeviceConnection("bifrost")
    val tv = DeviceConnection("bifrost")
    private val adhoc = mutableMapOf<String, DeviceConnection>()

    @Volatile
    var phoneEndpoint: String? = null
        private set

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // --- Keystore-backed secrets -------------------------------------------
    //
    // The bridge token and the relay E2E key are stored encrypted with a
    // per-device AES-256 key held by the Android Keystore (hardware-backed
    // where available), so a plain preferences dump yields only ciphertext.
    // Values written by older versions in plaintext are migrated on first
    // read. If the Keystore is unavailable, storage falls back to plaintext
    // rather than breaking the app.

    private const val KEYSTORE_ALIAS = "bifrost_secrets_v1"

    private fun keystoreKey(alias: String = KEYSTORE_ALIAS): java.security.Key? {
        return try {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getEntry(alias, null) as? KeyStore.SecretKeyEntry)?.secretKey
                ?: run {
                    val gen = KeyGenerator.getInstance(
                        KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
                    )
                    gen.init(
                        KeyGenParameterSpec.Builder(
                            alias,
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                        )
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(256)
                            .build()
                    )
                    gen.generateKey()
                }
        } catch (e: Exception) {
            null
        }
    }

    private fun secretPut(
        p: SharedPreferences,
        alias: String,
        name: String,
        value: String
    ) {
        val key = keystoreKey(alias)
        if (key == null) {
            // No Keystore key: never fall back to a plaintext write.
            // The value is dropped and any stale plaintext copy is
            // removed, so the failure stays visible instead of
            // silently downgrading the secret store.
            p.edit().remove(name).apply()
            return
        }
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val blob = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            p.edit()
                .putString("sec_$name", Base64.encodeToString(blob, Base64.NO_WRAP))
                .remove(name)
                .apply()
        } catch (e: Exception) {
            // Encryption failed: no plaintext fallback (see above).
            p.edit().remove(name).apply()
        }
    }

    private fun secretGet(p: SharedPreferences, alias: String, name: String): String? {
        val enc = p.getString("sec_$name", null)
        if (enc != null) {
            val key = keystoreKey(alias) ?: return null
            return try {
                val blob = Base64.decode(enc, Base64.DEFAULT)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE, key,
                    GCMParameterSpec(128, blob.copyOfRange(0, 12))
                )
                String(cipher.doFinal(blob.copyOfRange(12, blob.size)), Charsets.UTF_8)
            } catch (e: Exception) {
                null
            }
        }
        val legacy = p.getString(name, null)
        if (legacy != null) secretPut(p, alias, name, legacy)
        return legacy
    }

    private fun secretPut(context: Context, name: String, value: String) =
        secretPut(prefs(context), KEYSTORE_ALIAS, name, value)

    private fun secretGet(context: Context, name: String): String? =
        secretGet(prefs(context), KEYSTORE_ALIAS, name)

    // --- camera settings --------------------------------------------------
    //
    // The paired ONVIF camera (CAMERA-SPEC.md): its host is a plain
    // preference like the TV endpoint; its password rides the same
    // Keystore-backed secret storage as the token.

    fun cameraHost(context: Context): String =
        prefs(context).getString("camera_host", "") ?: ""

    fun setCameraHost(context: Context, host: String) {
        prefs(context).edit().putString("camera_host", host).apply()
    }

    fun cameraPassword(context: Context): String =
        secretGet(context, "camera_password") ?: ""

    fun setCameraPassword(context: Context, password: String) =
        secretPut(context, "camera_password", password)

    // --- paired Bluetooth devices -----------------------------------------
    //
    // Layer 8 pairing: a stored list of {address, name} in plain
    // preferences (an address is not a secret). Pairing gives a BLE
    // peripheral an identity in Linked devices and in the registry;
    // the agent refers to it by address, by name, or by list index
    // through the ble command's "device" parameter.

    fun bleDevices(context: Context): JSONArray {
        val raw = prefs(context).getString("ble_devices", "") ?: ""
        if (raw.isBlank()) return JSONArray()
        return try {
            JSONArray(raw)
        } catch (e: Exception) {
            JSONArray()
        }
    }

    fun addBleDevice(context: Context, address: String, name: String) {
        val list = bleDevices(context)
        for (i in 0 until list.length()) {
            if (list.optJSONObject(i)?.optString("address")
                    .equals(address, ignoreCase = true)
            ) {
                return
            }
        }
        list.put(JSONObject().put("address", address).put("name", name))
        prefs(context).edit()
            .putString("ble_devices", list.toString()).apply()
    }

    fun removeBleDevice(context: Context, address: String) {
        val list = bleDevices(context)
        val kept = JSONArray()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            if (!item.optString("address")
                    .equals(address, ignoreCase = true)
            ) {
                kept.put(item)
            }
        }
        prefs(context).edit()
            .putString("ble_devices", kept.toString()).apply()
    }

    /** Resolve a paired-device reference: address, name, or index. */
    fun bleDeviceAddress(context: Context, ref: String): String? {
        val list = bleDevices(context)
        ref.trim().toIntOrNull()?.let { idx ->
            if (idx in 0 until list.length()) {
                return list.optJSONObject(idx)?.optString("address")
                    ?.ifBlank { null }
            }
            return null
        }
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            if (item.optString("address").equals(ref, ignoreCase = true) ||
                item.optString("name").equals(ref, ignoreCase = true)
            ) {
                return item.optString("address")
            }
        }
        return null
    }

    // --- paired serial links (Layer 9) --------------------------------------
    //
    // Stream targets for StreamLinks: {id, name, transport, host, port,
    // ssid} for Wi-Fi TCP or {id, name, transport, address, uuid} for
    // classic Bluetooth. Plain preferences like the BLE list (an
    // address or host is not a secret); a target's Wi-Fi passphrase,
    // when one is set, goes through the secret store below.

    fun linkTargets(context: Context): JSONArray {
        val raw = prefs(context).getString("link_targets", "") ?: ""
        if (raw.isBlank()) return JSONArray()
        return try {
            JSONArray(raw)
        } catch (e: Exception) {
            JSONArray()
        }
    }

    /** Save a target; an existing target with the same transport and
     *  endpoint is updated in place and keeps its id. Returns the
     *  stored record. */
    fun addLinkTarget(context: Context, target: JSONObject): JSONObject {
        val list = linkTargets(context)
        fun sameEndpoint(a: JSONObject, b: JSONObject): Boolean {
            if (a.optString("transport") != b.optString("transport")) {
                return false
            }
            return when (a.optString("transport")) {
                "tcp" -> a.optString("host").equals(
                    b.optString("host"), ignoreCase = true
                ) && a.optInt("port") == b.optInt("port")
                "spp" -> a.optString("address").equals(
                    b.optString("address"), ignoreCase = true
                )
                else -> false
            }
        }
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            if (sameEndpoint(item, target)) {
                val merged = JSONObject(item.toString())
                val keys = target.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    merged.put(k, target.get(k))
                }
                list.put(i, merged)
                prefs(context).edit()
                    .putString("link_targets", list.toString()).apply()
                return merged
            }
        }
        if (target.optString("id").isBlank()) {
            target.put(
                "id",
                java.util.UUID.randomUUID().toString().take(8)
            )
        }
        list.put(target)
        prefs(context).edit()
            .putString("link_targets", list.toString()).apply()
        return target
    }

    /**
     * Assign the diagnostic profile a link target uses, or clear
     * the assignment with a null or blank id. The choice lives on
     * the target's own record: it belongs to the device, persists
     * across restarts, and dies with the pairing.
     */
    fun setLinkProfile(
        context: Context, targetId: String, profileId: String?
    ) {
        val list = linkTargets(context)
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            if (item.optString("id") != targetId) continue
            if (profileId.isNullOrBlank()) item.remove("profile")
            else item.put("profile", profileId)
            prefs(context).edit()
                .putString("link_targets", list.toString()).apply()
            return
        }
    }

    fun removeLinkTarget(context: Context, id: String) {
        val list = linkTargets(context)
        val kept = JSONArray()
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            if (item.optString("id") != id) kept.put(item)
        }
        prefs(context).edit()
            .putString("link_targets", kept.toString()).apply()
    }

    /** Resolve a paired link target by id, name, or list index. */
    fun linkTarget(context: Context, ref: String): JSONObject? {
        val list = linkTargets(context)
        ref.trim().toIntOrNull()?.let { idx ->
            if (idx in 0 until list.length()) {
                return list.optJSONObject(idx)
            }
            return null
        }
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            if (item.optString("id").equals(ref, ignoreCase = true) ||
                item.optString("name").equals(ref, ignoreCase = true)
            ) {
                return item
            }
        }
        return null
    }

    fun linkWpa(context: Context, id: String): String? =
        secretGet(context, "link_wpa_$id")

    fun setLinkWpa(context: Context, id: String, wpa: String) =
        secretPut(context, "link_wpa_$id", wpa)

    // --- settings -----------------------------------------------------------

    fun token(context: Context): String {
        secretGet(context, "token")?.let { return it }
        val p = prefs(context)
        if (p.contains("sec_token") || p.contains("token")) {
            // A token exists but cannot be read (Keystore failure):
            // never rotate it silently, or every paired client and
            // the relay break without a trace. Fail closed with an
            // unusable value until the credentials are reset.
            return "!unreadable-token!"
        }
        val generated = newToken()
        secretPut(context, "token", generated)
        return generated
    }

    private fun newToken(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun regenerateToken(context: Context): String {
        prefs(context).edit().remove("token").remove("sec_token").apply()
        return token(context)
    }

    fun tvEndpoint(context: Context): String =
        prefs(context).getString("tv_endpoint", DEFAULT_TV_ENDPOINT) ?: DEFAULT_TV_ENDPOINT

    /** A TV is configured when an endpoint was saved (the
     *  key is removed on forget) or a remote pairing exists.
     *  The wake door needs only this, not a live link. */
    fun tvConfigured(context: Context): Boolean =
        prefs(context).contains("tv_endpoint") ||
            RemoteTransport.isPaired(context)

    /** The TV model learned and verified during endpoint self-healing. */
    fun tvModel(context: Context): String? =
        prefs(context).getString("tv_model", null)

    fun setTvEndpoint(context: Context, endpoint: String) {
        prefs(context).edit().putString("tv_endpoint", endpoint).apply()
    }


    // --- durable link state -------------------------------------------------
    // Like the server toggle: whether each device link was left on.
    // The service restores the links that were on when it starts
    // (boot, update, manual start), so nothing needs a tap to come
    // back (Luis, 2026-12-14).

    fun linkOn(context: Context, which: String): Boolean =
        context.getSharedPreferences("bifrost_links", Context.MODE_PRIVATE)
            .getBoolean(which + "_on", false)

    private fun setLinkOn(context: Context, which: String, on: Boolean) {
        context.getSharedPreferences("bifrost_links", Context.MODE_PRIVATE)
            .edit().putBoolean(which + "_on", on).apply()
    }

    /** Reconnect the links that were left on. Call from a worker. */
    fun restoreLinks(context: Context) {
        if (linkOn(context, "phone")) {
            try {
                ensurePhone(context)
            } catch (e: Exception) {
                // best effort; the next probe retries
            }
        }
        if (linkOn(context, "tv")) {
            try {
                ensureTv(context)
            } catch (e: Exception) {
                // best effort; the next probe retries
            }
        }
    }

    // --- connection management ----------------------------------------------

    private val connectPool = java.util.concurrent.Executors
        .newCachedThreadPool { r ->
            Thread(r, "bifrost-connect").apply { isDaemon = true }
        }

    /**
     * The library's connect can block for minutes on a powered-off
     * host: nothing refuses the TCP attempt and the ADB handshake
     * never answers. That, not the port scan, was the long pole in
     * the TV-off freeze (Luis, 2026-12-14): the attempt ran under
     * the Connections monitor and every other path queued behind
     * it. So every connect runs on a worker with a hard deadline,
     * and on timeout disconnect() force-closes the socket, which
     * is what unblocks the stuck attempt.
     */
    private fun connectWithDeadline(
        conn: DeviceConnection,
        host: String,
        port: Int,
        seconds: Long = 6
    ): Boolean {
        val future = connectPool.submit(
            java.util.concurrent.Callable {
                try {
                    val ok = conn.connect(host, port)
                    if (ok) lastConnectError = null
                    ok
                } catch (e: Exception) {
                    lastConnectError = e.javaClass.simpleName
                    false
                }
            }
        )
        return try {
            future.get(seconds, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: Exception) {
            lastConnectError = e.javaClass.simpleName
            try {
                conn.disconnect()
            } catch (e2: Exception) {
                // already closed
            }
            false
        }
    }

    @Synchronized
    fun ensurePhone(context: Context): String? {
        if (phone.isConnected) {
            phoneError = false
            phoneOutcome = "already_up"
            setPhoneUp(true)
            return phoneEndpoint ?: "127.0.0.1"
        }
        // Cached port first (fast, proven); mDNS discovery as fallback.
        val cached = prefs(context).getInt("phone_port", -1).takeIf { it > 0 }
        if (cached != null && connectPhone(context, cached)) {
            phoneError = false
            phoneOutcome = "cached"
            return phoneEndpoint
        }
        val discovered = discoverPhonePort(context)
        if (discovered != null && connectPhone(context, discovered)) {
            phoneError = false
            phoneOutcome = "discovered"
            return phoneEndpoint
        }
        phoneOutcome = if (discovered != null) "refused" else "no_port"
        phoneError = true
        setPhoneUp(false)
        return null
    }

    /** Connect the phone connection to a known port; caches it on success. */
    @Synchronized
    fun connectPhone(context: Context, port: Int): Boolean {
        if (phone.isConnected && phoneEndpoint == "127.0.0.1:$port") {
            setPhoneUp(true)
            return true
        }
        return try {
            if (connectWithDeadline(phone, "127.0.0.1", port)) {
                setPhoneUp(true)
                phoneEndpoint = "127.0.0.1:$port"
                prefs(context).edit().putInt("phone_port", port).apply()
                setLinkOn(context, "phone", true)
                true
            } else false
        } catch (e: Exception) {
            false
        }
    }

    private fun discoverPhonePort(context: Context): Int? {
        var foundPort: Int? = null
        val latch = CountDownLatch(1)
        // Samsung devices filter multicast unless the app holds a lock.
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
        val lock = wifi?.createMulticastLock("bifrost-mdns")?.apply { setReferenceCounted(false) }
        val mdns = AdbMdns(context, AdbMdns.SERVICE_TYPE_TLS_CONNECT) { _, port ->
            if (foundPort == null) {
                foundPort = port
                latch.countDown()
            }
        }
        return try {
            lock?.acquire()
            mdns.start()
            latch.await(6, TimeUnit.SECONDS)
            foundPort
        } catch (e: Exception) {
            null
        } finally {
            try {
                mdns.stop()
            } catch (e: Exception) {
                // already stopped
            }
            try {
                lock?.release()
            } catch (e: Exception) {
                // not held
            }
        }
    }

    // Last connect outcome per link, for the status dot: color
    // carries the state now (Luis, 2026-12-14), and a failed
    // attempt paints the device red until the next success.
    @Volatile private var tvError = false
    @Volatile private var phoneError = false

    // Last restore outcome per link, in the telemetry vocabulary
    // (LINK-RESTORE-DESIGN.md): already_up, cached, discovered,
    // no_port (no connectable port found), refused (a discovered
    // port would not connect), heal_pending (TV heal running),
    // error. Written by the ensure paths and the TV heal; read by
    // LinkRestore's reporting. lastConnectError keeps the most
    // recent connect failure's exception class as the detail.
    @Volatile
    var phoneOutcome: String = "error"
        private set

    @Volatile
    var tvOutcome: String = "error"
        private set

    @Volatile
    var lastConnectError: String? = null
        private set
    fun tvHadError(): Boolean = tvError
    fun phoneHadError(): Boolean = phoneError

    // Cached link state for readers that must never block. The
    // ADB library guards isConnected() and connect() with the
    // same monitor, so an isConnected() call made while a
    // connect is in flight waits out the whole attempt; on the
    // main thread (status refresh, the 15 s watchdog, a tap)
    // that was the TV-off ANR (Luis, 2026-12-14: exit-info
    // reason 6, input dispatching timed out, four times).
    // Only the background paths that own the connections
    // write these; everyone else reads the cache.
    @Volatile private var tvUpCache = false
    @Volatile private var phoneUpCache = false
    fun tvIsUp(): Boolean = tvUpCache
    fun phoneIsUp(): Boolean = phoneUpCache
    fun isUp(conn: DeviceConnection): Boolean = when (conn) {
        tv -> tvUpCache
        phone -> phoneUpCache
        else -> conn.isConnected
    }
    private fun setTvUp(up: Boolean) { tvUpCache = up }
    private fun setPhoneUp(up: Boolean) { phoneUpCache = up }
    private fun noteLinkDown(conn: DeviceConnection) {
        when (conn) {
            tv -> setTvUp(false)
            phone -> setPhoneUp(false)
        }
    }

    @Volatile
    private var lastTvScanAt = 0L

    private val tvHealRunning =
        java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * The direct connect stays under the monitor; the self-heal scan
     * does NOT. With the TV off, the scan can run long (every probe
     * times out instead of being refused), and holding the
     * Connections monitor for its whole duration wedged every other
     * connection path behind it, which froze the app (Luis,
     * 2026-12-14). One heal at a time; concurrent callers skip it.
     */
    fun ensureTv(context: Context): String? {
        val endpoint = tvEndpoint(context)
        if (tv.isConnected) {
            tvError = false
            tvOutcome = "already_up"
            setTvUp(true)
            setLinkOn(context, "tv", true)
            return endpoint
        }
        val parts = endpoint.split(":")
        if (parts.size != 2) { setTvUp(false); return null }
        val port = parts[1].toIntOrNull()
            ?: run { setTvUp(false); return null }
        if (connectWithDeadline(tv, parts[0], port)) {
            tvError = false
            tvOutcome = "cached"
            setTvUp(true)
            learnTvModel(context)
            setLinkOn(context, "tv", true)
            return endpoint
        }
        tvError = true
        setTvUp(false)
        tvOutcome = "heal_pending"
        kickTvHeal(context, parts[0], port)
        return null
    }

    /**
     * Background self-heal: after a failed direct connect, scan
     * for the TV's rotated port off the caller's thread and off
     * the UI's budget. On success the link is left open and the
     * cached state flips up, so the next tap (or command) goes
     * straight through. One heal at a time.
     */
    private fun kickTvHeal(context: Context, host: String, failedPort: Int) {
        if (!tvHealRunning.compareAndSet(false, true)) return
        val app = context.applicationContext
        Thread {
            try {
                val healed = healTvEndpoint(app, host, failedPort)
                if (healed != null) {
                    tvError = false
                    tvOutcome = "discovered"
                    setTvUp(true)
                    setLinkOn(app, "tv", true)
                } else {
                    tvOutcome = "no_port"
                }
            } catch (e: Exception) {
                // Heal is best-effort; the next attempt retries.
            } finally {
                tvHealRunning.set(false)
            }
        }.start()
    }

    /** Remember what the TV calls itself, for the heal identity check. */
    private fun learnTvModel(context: Context) {
        if (prefs(context).getString("tv_model", null) != null) return
        try {
            val r = exec(tv, listOf("shell", "getprop ro.product.model"), binary = false, timeoutSec = 10)
            val model = String(r.stdout, Charsets.UTF_8).trim()
            if (model.isNotEmpty()) {
                prefs(context).edit().putString("tv_model", model).apply()
            }
        } catch (e: Exception) {
            // best effort only
        }
    }

    /**
     * Self-heal after a reboot: the TV's wireless-debugging connect port
     * rotates on every boot and this firmware never announces it, so the
     * saved endpoint goes stale. Scan the TV's last known IP for the new
     * ADB port, verify the device is the TV (only devices paired with
     * this identity can complete the connection at all, and the model
     * must match when one is on record), then save and use the healed
     * endpoint. At most one scan per minute.
     */
    private fun healTvEndpoint(context: Context, host: String, failedPort: Int): String? {
        val now = System.currentTimeMillis()
        if (now - lastTvScanAt < 60_000) return null
        lastTvScanAt = now
        val expectedModel = prefs(context).getString("tv_model", null)
        for (candidate in scanOpenPorts(host, failedPort).take(6)) {
            val connected = connectWithDeadline(tv, host, candidate)
            if (!connected) continue
            val model = try {
                val r = exec(tv, listOf("shell", "getprop ro.product.model"), binary = false, timeoutSec = 10)
                String(r.stdout, Charsets.UTF_8).trim()
            } catch (e: Exception) {
                ""
            }
            if (model.isEmpty() || (expectedModel != null && model != expectedModel)) {
                try {
                    tv.disconnect()
                } catch (e: Exception) {
                    // already closed
                }
                continue
            }
            if (expectedModel == null) {
                prefs(context).edit().putString("tv_model", model).apply()
            }
            val healed = "$host:$candidate"
            setTvEndpoint(context, healed)
            return healed
        }
        return null
    }

    /**
     * Batched TCP probe of the ephemeral range on [host]. The band this
     * TV has used so far (37000-49000) is probed first and its hits are
     * tried first; LAN refusals are instant, so a full sweep is seconds.
     */
    private fun scanOpenPorts(host: String, excludePort: Int): List<Int> {
        val near = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val far = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val pool = java.util.concurrent.Executors.newFixedThreadPool(32)
        val startedAt = System.currentTimeMillis()
        try {
            val bands = listOf(
                (37000..49000) to near,
                (32768..36999) to far,
                (49001..60999) to far
            )
            for ((index, pair) in bands.withIndex()) {
                val (band, sink) = pair
                val jobs = band.filter { it != excludePort }.map { port ->
                    java.util.concurrent.Callable {
                        try {
                            java.net.Socket().use { s ->
                                s.connect(InetSocketAddress(host, port), 150)
                                sink.add(port)
                            }
                        } catch (e: Exception) {
                            // closed or filtered
                        }
                        null
                    }
                }
                // A live host refuses closed ports instantly and the
                // sweep is seconds; a powered-off host lets every
                // probe time out. Cap each band's wall clock, and if
                // the near band burned its whole budget in silence,
                // the host is off, not port-rotated: stop there
                // instead of sweeping the far bands for minutes.
                val budgetMs = if (index == 0) 12_000L else 6_000L
                try {
                    pool.invokeAll(
                        jobs, budgetMs,
                        java.util.concurrent.TimeUnit.MILLISECONDS
                    )
                } catch (e: Exception) {
                    // return whatever was found
                }
                if (index == 0 && near.isEmpty() &&
                    System.currentTimeMillis() - startedAt >= 10_000
                ) {
                    break
                }
            }
        } catch (e: Exception) {
            // return whatever was found
        } finally {
            pool.shutdown()
        }
        return near.sorted() + far.sorted()
    }

    @Synchronized
    fun ensureExplicit(endpoint: String): String? {
        val parts = endpoint.split(":")
        if (parts.size != 2) return null
        val port = parts[1].toIntOrNull() ?: return null
        val conn = adhoc.getOrPut(endpoint) { DeviceConnection("bifrost") }
        if (conn.isConnected) return endpoint
        return if (connectWithDeadline(conn, parts[0], port)) {
            endpoint
        } else {
            null
        }
    }

    /** Resolve a protocol target ("AUTO", "PHONE", or "host:port") to a live connection. */
    fun resolve(context: Context, target: String): Pair<DeviceConnection, String>? = when {
        target == "PHONE" -> ensurePhone(context)?.let { phone to it }
        target == "AUTO" -> ensureTv(context)?.let { tv to it }
        else -> ensureExplicit(target)?.let { adhoc[target]!! to it }
    }

    // --- cloud relay settings ----------------------------------------------

    fun relayEnabled(context: Context): Boolean =
        prefs(context).getBoolean("relay_enabled", false)

    fun setRelayEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("relay_enabled", enabled).apply()
    }

    fun relayUrl(context: Context): String =
        prefs(context).getString("relay_url", "")
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_RELAY_URL

    fun setRelayUrl(context: Context, url: String) {
        prefs(context).edit().putString("relay_url", url.trim()).apply()
    }

    fun relayKey(context: Context): String =
        secretGet(context, "relay_key") ?: ""

    fun setRelayKey(context: Context, key: String) {
        val value = key.trim()
        if (value.isEmpty()) {
            prefs(context).edit().remove("relay_key").remove("sec_relay_key").apply()
        } else {
            secretPut(context, "relay_key", value)
        }
    }

    fun disconnectPhone(context: Context) {
        setPhoneUp(false)
        setLinkOn(context, "phone", false)
        try {
            phone.disconnect()
        } catch (e: Exception) {
            // already closed
        }
        phoneEndpoint = null
    }

    fun disconnectTv(context: Context) {
        setTvUp(false)
        setLinkOn(context, "tv", false)
        try {
            tv.disconnect()
        } catch (e: Exception) {
            // already closed
        }
    }

    /**
     * Forget the TV on the app side: drop the connection and reset the saved
     * endpoint to the default. The authoritative revocation still lives on
     * the TV itself (Wireless debugging -> Paired devices -> Forget); ADB
     * gives a controller no way to remove its own enrollment remotely.
     */
    fun forgetTv(context: Context) {
        disconnectTv(context)
        prefs(context).edit().remove("tv_endpoint").remove("tv_model").apply()
    }

    fun disconnectAll() {
        setTvUp(false)
        setPhoneUp(false)
        listOf(phone, tv).forEach {
            try {
                it.disconnect()
            } catch (e: Exception) {
                // already closed
            }
        }
        adhoc.values.forEach {
            try {
                it.disconnect()
            } catch (e: Exception) {
                // already closed
            }
        }
        adhoc.clear()
        phoneEndpoint = null
    }

    // --- execution ------------------------------------------------------------

    data class ExecResult(val rc: Int, val stdout: ByteArray, val stderr: String)

    fun exec(conn: DeviceConnection, args: List<String>, binary: Boolean, timeoutSec: Int): ExecResult {
        if (args.isEmpty()) return ExecResult(-1, ByteArray(0), "no args")
        val command = args.drop(1).joinToString(" ")
        val destination: String
        val withMarker: Boolean
        when (args[0]) {
            "shell" -> {
                destination = if (binary) "shell:$command" else "shell:$command; echo __BIFROST_RC_\$?"
                withMarker = !binary
            }
            "exec-out" -> {
                destination = "shell:$command"
                withMarker = false
            }
            else -> return ExecResult(-1, ByteArray(0), "unsupported adb args in app bridge: ${args[0]}")
        }
        var timedOut = false
        val stream = try {
            conn.openStream(destination)
        } catch (e: Exception) {
            noteLinkDown(conn)
            return ExecResult(-1, ByteArray(0), "${e.javaClass.simpleName}: ${e.message}")
        }
        val watchdog = thread {
            try {
                Thread.sleep(timeoutSec * 1000L)
                timedOut = true
                stream.close()
            } catch (e: Exception) {
                // stream finished first
            }
        }
        val out = ByteArrayOutputStream()
        var rc = 0
        var markerSeen = false
        try {
            val input = stream.openInputStream()
            val buffer = ByteArray(16384)
            val startedAt = System.currentTimeMillis()
            var lastDataAt = startedAt
            // The device keeps the shell stream open after the command ends,
            // so completion is detected by the rc marker (text mode) or by
            // an idle gap after data (binary mode), never by EOF alone.
            while (true) {
                if (timedOut) break
                val available = try {
                    input.available()
                } catch (e: Exception) {
                    break
                }
                if (available > 0) {
                    val n = input.read(buffer, 0, minOf(buffer.size, available))
                    if (n == -1) break
                    out.write(buffer, 0, n)
                    lastDataAt = System.currentTimeMillis()
                    if (out.size() > MAX_OUT) break
                    if (withMarker) {
                        val text = String(out.toByteArray(), Charsets.UTF_8)
                        val match = Regex("__BIFROST_RC_(\\d+)").find(text)
                        if (match != null) {
                            rc = match.groupValues[1].toIntOrNull() ?: 0
                            markerSeen = true
                            break
                        }
                    }
                } else {
                    if (out.size() > 0 && System.currentTimeMillis() - lastDataAt > 3000) break
                    if (System.currentTimeMillis() - startedAt > timeoutSec * 1000L) {
                        timedOut = true
                        break
                    }
                    Thread.sleep(50)
                }
            }
        } catch (e: Exception) {
            if (!timedOut) {
                return ExecResult(-1, out.toByteArray(), "${e.javaClass.simpleName}: ${e.message}")
            }
        } finally {
            watchdog.interrupt()
            try {
                stream.close()
            } catch (e: Exception) {
                // already closed
            }
        }
        if (timedOut) return ExecResult(-1, out.toByteArray(), "timeout after ${timeoutSec}s")
        var bytes = out.toByteArray()
        if (withMarker && markerSeen) {
            val text = String(bytes, Charsets.UTF_8)
            val idx = text.lastIndexOf("\n__BIFROST_RC_")
            if (idx >= 0) {
                bytes = text.substring(0, idx + 1).toByteArray(Charsets.UTF_8)
            }
        }
        return ExecResult(rc, bytes, "")
    }

    // --- wake -------------------------------------------------------------------

    /** Wake the TV via its cached endpoint and confirm it reports Awake. */
    /**
     * CONTROL-tier key routing for the TV (design:
     * REMOTE-TRANSPORT-DESIGN.md section 3): the remote
     * transport delivers when its session is live, the debug
     * link otherwise. Returns true when either tier delivered.
     * Deep actions never come through here.
     */
    fun tvKey(context: Context, code: Int): Boolean {
        if (RemoteTransport.sendKey(context, code)) return true
        val r = exec(
            tv,
            listOf("shell", "input", "keyevent", code.toString()),
            binary = false, timeoutSec = 10
        )
        return r.rc == 0
    }


    /**
     * Text to the TV's focused field: the remote IME channel
     * first (it works on the CONTROL tier alone, before the
     * debug link heals), the debug tier's input text as
     * fallback. Returns the route used ("ime" or "adb"), or
     * null when neither tier could take it.
     */
    fun tvSendText(context: Context, text: String): String? {
        if (RemoteTransport.sendImeText(text)) return "ime"
        val quoted = "'" + text.replace("'", "'\\''") + "'"
        val r = exec(
            tv,
            listOf("shell", "input", "text", quoted),
            binary = false, timeoutSec = 15
        )
        return if (r.rc == 0) "adb" else null
    }

    fun wakeTv(context: Context): Pair<Boolean, String> {
        // One budget for the whole wake (field lesson
        // 2026-12-23): the unbounded version could run past
        // every caller's patience against a sleeping TV and
        // return no verdict at all; the tile logged nothing
        // and a relay wake was flagged stuck at 180 s. Every
        // step below spends from the same deadline.
        val deadline = System.currentTimeMillis() + 150_000L
        // Already on, per a fresh report from the remote
        // tier: nothing to do.
        if (RemoteTransport.isLive() && RemoteTransport.tvOnFresh() &&
            RemoteTransport.tvOn == true
        ) {
            return true to "remote"
        }
        // The tiers race (Luis's call, 2026-12-24). The
        // serial order burned each tier's window waiting for
        // the one before it: measured live that morning, the
        // Cast receiver dies within seconds of a commanded
        // off, so in that state the doorbell tier is dead
        // weight while the remote and debug tiers, the only
        // ones that can still land, wait behind it; and the
        // wakes that did land took 20-40 s through the stack.
        // Now all three fire at once and the first VERIFIED
        // wake wins: the doorbell verifies through the
        // receiver's own standby flip, the remote tier
        // through its power report, the debug tier through
        // the shell's wakefulness. Every tier leaves its
        // verdict in the result, so a failed wake names what
        // each channel found instead of returning silence.
        val winner = AtomicReference<String?>(null)
        val verdicts = ConcurrentHashMap<String, String>()
        val finished = CountDownLatch(3)
        val stop = AtomicBoolean(false)
        fun race(name: String, body: () -> Boolean) {
            thread(isDaemon = true) {
                try {
                    if (body()) {
                        if (winner.compareAndSet(null, name)) {
                            stop.set(true)
                        }
                    }
                } catch (e: Exception) {
                    verdicts.putIfAbsent(
                        name, "error: ${e.message ?: "unknown"}"
                    )
                } finally {
                    finished.countDown()
                }
            }
        }
        race("cast") {
            val d = castDoorbell(context) { stop.get() }
            verdicts["cast"] = when (d) {
                Doorbell.WOKEN -> "woke the TV"
                Doorbell.NO_ANSWER -> "answered, no wake"
                Doorbell.HOST_SILENT -> "host silent"
            }
            d == Doorbell.WOKEN
        }
        race("remote") {
            var sent = RemoteTransport.sendKey(context, 224)
            if (!sent && !stop.get()) {
                // One retry: the keeper may land a session a
                // few seconds into the race.
                Thread.sleep(5000)
                if (!stop.get()) {
                    sent = RemoteTransport.sendKey(context, 224)
                }
            }
            if (!sent) {
                verdicts["remote"] = "no session"
                false
            } else {
                var woke = false
                val pollEnd = minOf(
                    System.currentTimeMillis() + 45_000L, deadline
                )
                while (!stop.get() &&
                    System.currentTimeMillis() < pollEnd
                ) {
                    if (RemoteTransport.tvOn == true) {
                        woke = true
                        break
                    }
                    Thread.sleep(1500)
                }
                verdicts["remote"] = if (woke) {
                    "woke the TV"
                } else {
                    "key delivered, no wake report"
                }
                woke
            }
        }
        race("adb") {
            var endpoint = ensureTv(context)
            if (endpoint == null && tvHealRunning.get()) {
                // The heal kicked by the failed connect may
                // still land the link (field case 2026-12-19:
                // it connected two minutes after a serial wake
                // had given up, and no wake key was ever sent).
                // In the race the wait costs the other tiers
                // nothing, so it runs under the shared
                // deadline and the stop flag.
                while (endpoint == null && !stop.get() &&
                    System.currentTimeMillis() < deadline
                ) {
                    Thread.sleep(1000)
                    if (tvIsUp()) endpoint = tvEndpoint(context)
                }
            }
            if (endpoint == null) {
                verdicts["adb"] =
                    "TV unreachable at ${tvEndpoint(context)}"
                false
            } else {
                val r = wakeViaAdb(context, endpoint, deadline) {
                    stop.get()
                }
                verdicts["adb"] = r.second
                r.first
            }
        }
        while (winner.get() == null && finished.count > 0 &&
            System.currentTimeMillis() < deadline
        ) {
            finished.await(400, TimeUnit.MILLISECONDS)
        }
        stop.set(true)
        val won = winner.get()
        if (won != null) {
            if (won == "cast") {
                // Best effort, as before: leave the receiver
                // with HOME so a doorbell wake ends on the
                // launcher, not inside the launched app.
                val linkDeadline =
                    System.currentTimeMillis() + 15_000L
                while (System.currentTimeMillis() < linkDeadline) {
                    if (tvIsUp()) {
                        tvKey(context, 3)
                        break
                    }
                    Thread.sleep(2000)
                }
            }
            return true to won
        }
        val summary = listOf("cast", "remote", "adb")
            .joinToString("; ") {
                "$it: ${verdicts[it] ?: "no verdict"}"
            }
        return false to summary
    }

    // The Cast doorbell (field-verified 2026-12-23): the
    // TV's Cast receiver listens even in deep standby, when
    // the debug shell accepts connections and never answers
    // and the remote service takes no new sessions.
    // Launching a real receiver app (YouTube, 233637DE)
    // powers the set on; the backdrop receiver does not.
    // On a confirmed launch, the receiver's own status
    // flipping out of standby is the wake proof; the
    // caller's HOME cleanup afterwards is best effort. A TV
    // that is off rather than in standby refuses the
    // connection and this returns quickly.
    /** What the doorbell found: the TV woke, the receiver
     *  answered but did not wake it, or the host itself gave
     *  no answer at all. */
    private enum class Doorbell { WOKEN, NO_ANSWER, HOST_SILENT }

    private fun castDoorbell(
        context: Context,
        cancelled: () -> Boolean = { false }
    ): Doorbell {
        val res = CastClient.execute(
            context,
            JSONObject()
                .put("action", "launch")
                .put("app_id", "233637DE")
        )
        if (!res.optBoolean("ok")) {
            // A connect failure means the host's network stack
            // itself is silent (off, or gone from the address);
            // a refused or unanswered launch means the receiver
            // is alive and the TV is merely not waking for it.
            val err = res.optString("error")
            return if (err.contains("failed to connect")) {
                Doorbell.HOST_SILENT
            } else {
                Doorbell.NO_ANSWER
            }
        }
        // The launch is confirmed; the wake proof is the
        // receiver's own status, which answers in standby
        // and flips standby off as the set powers up. (The
        // first version waited for the debug link instead
        // and could sit out its whole window behind the
        // dead shell.)
        val deadline = System.currentTimeMillis() + 30_000L
        var awake = false
        while (!cancelled() &&
            System.currentTimeMillis() < deadline
        ) {
            val st = CastClient.execute(
                context,
                JSONObject().put("action", "status")
            )
            if (st.optBoolean("ok") &&
                !st.optBoolean("standby", true)
            ) {
                awake = true
                break
            }
            Thread.sleep(2000)
        }
        if (!awake) return Doorbell.NO_ANSWER
        return Doorbell.WOKEN
    }

    /** The ADB half of a wake: the wake key over the shell,
     *  then power polls, all bounded by the wake's deadline. */
    private fun wakeViaAdb(
        context: Context,
        endpoint: String,
        deadline: Long,
        cancelled: () -> Boolean = { false }
    ): Pair<Boolean, String> {
        if (cancelled()) {
            return false to "superseded"
        }
        exec(tv, listOf("shell", "input keyevent 224"), binary = false, timeoutSec = 10)
        // A sleeping TV's shell accepts the connection but
        // never answers (field-verified 2026-12-21: each poll
        // hung its full timeout and one wake ground through
        // ten of them for minutes). Two consecutive polls
        // with no answer at all mean the shell is not coming
        // back on this attempt; stop instead of holding the
        // wake (and the executor lane behind it) hostage.
        var silentPolls = 0
        repeat(10) {
            if (cancelled()) {
                return false to "superseded"
            }
            if (System.currentTimeMillis() > deadline) {
                return false to "wake budget exhausted"
            }
            Thread.sleep(3000)
            val r = exec(tv, listOf("shell", "dumpsys power"), binary = false, timeoutSec = 8)
            val text = if (r.rc == 0) {
                String(r.stdout, Charsets.UTF_8)
            } else {
                ""
            }
            if (text.contains("mWakefulness=Awake")) {
                return true to endpoint
            }
            if (text.isEmpty()) {
                silentPolls++
                if (silentPolls >= 2) {
                    return false to "wake sent via $endpoint but the TV shell is not answering"
                }
            } else {
                silentPolls = 0
            }
        }
        return false to "wake sent via $endpoint but TV did not report Awake"
    }
}
