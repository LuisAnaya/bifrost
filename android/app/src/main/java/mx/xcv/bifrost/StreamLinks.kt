package mx.xcv.bifrost

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Layer 9: serial links. Byte-stream sessions to paired targets over
 * two transports that share one shape: Wi-Fi TCP sockets and classic
 * Bluetooth (RFCOMM/SPP). The motivating device class is OBD-II
 * adapters (ELM327 speaks the same text protocol over all three of
 * Wi-Fi, classic Bluetooth and BLE), but the surface is generic: any
 * paired target that speaks over a stream.
 *
 * Pairing is the security boundary, exactly like Cast being locked
 * to the paired TV: a session can only be opened against a target
 * the user paired in the app (or through the pair action, which the
 * audit log records). There is no way to open a socket to an
 * arbitrary host or Bluetooth address through this surface.
 *
 * Actions: status, targets, pair, unpair, scan_classic, open,
 * send, close. Targets are referenced by id, name or list index
 * through the "target" parameter.
 */
object StreamLinks {

    private const val SPP_UUID = "00001101-0000-1000-8000-00805F9B34FB"
    private const val MAX_READ = 65_536

    private class Session(
        val targetId: String,
        val tcp: Socket? = null,
        val bt: BluetoothSocket? = null,
        val cm: ConnectivityManager? = null,
        val callback: ConnectivityManager.NetworkCallback? = null
    ) {
        private val input: InputStream =
            tcp?.getInputStream() ?: bt!!.inputStream
        val output: OutputStream =
            tcp?.getOutputStream() ?: bt!!.outputStream
        private val buffer = ByteArrayOutputStream()
        private val lock = Object()

        @Volatile
        var pumpAlive = true
            private set

        init {
            thread(name = "bifrost-stream-pump") {
                val chunk = ByteArray(4096)
                try {
                    while (true) {
                        val n = input.read(chunk)
                        if (n < 0) break
                        synchronized(lock) { buffer.write(chunk, 0, n) }
                    }
                } catch (e: Exception) {
                    // Closed or broken; pumpAlive reports it.
                } finally {
                    pumpAlive = false
                }
            }
        }

        fun size(): Int = synchronized(lock) { buffer.size() }

        fun snapshot(from: Int): ByteArray = synchronized(lock) {
            val all = buffer.toByteArray()
            if (from >= all.size) ByteArray(0)
            else all.copyOfRange(from, all.size)
        }

        fun close() {
            try {
                bt?.close()
            } catch (e: Exception) {
            }
            try {
                tcp?.close()
            } catch (e: Exception) {
            }
            if (cm != null && callback != null) {
                try {
                    cm.unregisterNetworkCallback(callback)
                } catch (e: Exception) {
                }
            }
        }
    }

    private val sessions = ConcurrentHashMap<String, Session>()

    @Volatile
    private var lastFailedId: String? = null

    fun isOpen(targetId: String): Boolean {
        val s = sessions[targetId] ?: return false
        return s.pumpAlive
    }

    fun connectFailed(targetId: String): Boolean =
        lastFailedId?.equals(targetId, ignoreCase = true) == true &&
            !isOpen(targetId)

    fun statusSummary(context: Context): JSONObject {
        val open = JSONArray()
        for (id in sessions.keys) if (isOpen(id)) open.put(id)
        return JSONObject()
            .put("targets", Connections.linkTargets(context).length())
            .put("open", open)
    }

    // ------------------------------------------------------------------
    // The command.
    // ------------------------------------------------------------------

    fun command(context: Context, body: JSONObject): JSONObject {
        return when (val action = body.optString("action")) {
            "status" -> JSONObject().put("ok", true)
                .put("status", statusSummary(context))
            "targets" -> JSONObject().put("ok", true)
                .put("targets", Connections.linkTargets(context))
            "pair" -> pair(context, body)
            "unpair" -> unpair(context, body)
            "scan_classic" -> scanClassic(context, body)
            "open" -> open(context, body)
            "send" -> send(context, body)
            "close" -> closeCommand(context, body)
            "profiles" -> JSONObject().put("ok", true)
                .put("profiles", LinkProfiles.summaries(context))
            "profile_store" -> storeProfile(context, body)
            else -> Actions.fail(
                "invalid_param", "unknown stream action '$action'", "action"
            )
        }
    }

    private fun resolve(context: Context, body: JSONObject): JSONObject? {
        val ref = body.optString("target")
        if (ref.isBlank()) return null
        return Connections.linkTarget(context, ref)
    }

    private fun pair(context: Context, body: JSONObject): JSONObject {
        val transport = body.optString("transport")
        val target = JSONObject()
            .put("name", body.optString("name"))
        when (transport) {
            "tcp" -> {
                val host = body.optString("host").trim()
                val port = body.optInt("port", 35000)
                if (host.isBlank()) {
                    return Actions.fail(
                        "invalid_param", "host is required", "host"
                    )
                }
                if (port !in 1..65535) {
                    return Actions.fail(
                        "invalid_param", "port out of range", "port"
                    )
                }
                target.put("transport", "tcp")
                    .put("host", host)
                    .put("port", port)
                    .put("ssid", body.optString("ssid").trim())
                if (target.optString("name").isBlank()) {
                    target.put("name", "$host:$port")
                }
            }
            "spp" -> {
                val address = body.optString("address").trim()
                if (!BluetoothAdapter.checkBluetoothAddress(address)) {
                    return Actions.fail(
                        "invalid_param",
                        "invalid Bluetooth address", "address"
                    )
                }
                target.put("transport", "spp")
                    .put("address", address)
                    .put(
                        "uuid",
                        body.optString("uuid").ifBlank { SPP_UUID }
                    )
                if (target.optString("name").isBlank()) {
                    target.put("name", address)
                }
            }
            else -> return Actions.fail(
                "invalid_param",
                "transport must be 'tcp' or 'spp'", "transport"
            )
        }
        val saved = Connections.addLinkTarget(context, target)
        val wpa = body.optString("wpa")
        if (wpa.isNotBlank()) {
            Connections.setLinkWpa(context, saved.optString("id"), wpa)
        }
        EventOutbox.emit(
            context, "link.paired",
            device = saved.optString("name"),
            data = JSONObject()
                .put("transport", saved.optString("transport"))
        )
        return JSONObject().put("ok", true).put("target", saved)
    }

    private fun storeProfile(context: Context, body: JSONObject): JSONObject {
        val profile = body.optJSONObject("profile") ?: return Actions.fail(
            "invalid_param", "profile is required", "profile"
        )
        if (!LinkProfiles.store(context, profile)) {
            return Actions.fail(
                "invalid_param",
                "profile does not match the schema", "profile"
            )
        }
        return JSONObject().put("ok", true)
            .put("id", profile.optString("id"))
    }

    private fun unpair(context: Context, body: JSONObject): JSONObject {
        val target = resolve(context, body) ?: return Actions.fail(
            "device_unavailable", "no paired serial link matches the target"
        )
        val id = target.optString("id")
        closeSession(id)
        Connections.removeLinkTarget(context, id)
        return JSONObject().put("ok", true).put("unpaired", id)
    }

    private fun btGuard(context: Context): JSONObject? {
        val adapter = adapter(context)
            ?: return Actions.fail(
                "device_unavailable", "this phone has no Bluetooth adapter"
            )
        if (!BleClient.hasPermissions(context)) {
            return Actions.fail(
                "device_unavailable",
                "Bluetooth permissions are not granted; grant them " +
                    "in the app (More, Permissions, Bluetooth)"
            )
        }
        if (!adapter.isEnabled) {
            return Actions.fail(
                "device_unavailable", "Bluetooth is off on the phone"
            )
        }
        return null
    }

    private fun adapter(context: Context): BluetoothAdapter? =
        context.getSystemService(BluetoothManager::class.java)?.adapter

    private fun scanClassic(context: Context, body: JSONObject): JSONObject {
        btGuard(context)?.let { return it }
        val adapter = adapter(context)!!
        val found = LinkedHashMap<String, JSONObject>()
        fun note(device: BluetoothDevice, bonded: Boolean) {
            val address = try {
                device.address
            } catch (e: Exception) {
                return
            }
            val name = try {
                device.name
            } catch (e: Exception) {
                null
            }
            val prev = found[address]
            found[address] = JSONObject()
                .put("address", address)
                .put("name", name ?: JSONObject.NULL)
                .put("bonded", bonded || (prev?.optBoolean("bonded") ?: false))
        }
        try {
            adapter.bondedDevices?.forEach { note(it, true) }
        } catch (e: Exception) {
            // Permission already checked; a failure here just means
            // the bonded list stays empty.
        }
        if (body.optBoolean("discover", true)) {
            val seconds = body.optInt("seconds", 8).coerceIn(2, 12)
            val done = CountDownLatch(1)
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    when (intent.action) {
                        BluetoothDevice.ACTION_FOUND -> {
                            @Suppress("DEPRECATION")
                            val device =
                                intent.getParcelableExtra<BluetoothDevice>(
                                    BluetoothDevice.EXTRA_DEVICE
                                )
                            if (device != null) note(device, false)
                        }
                        BluetoothAdapter.ACTION_DISCOVERY_FINISHED ->
                            done.countDown()
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_FOUND)
                addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(
                    receiver, filter, Context.RECEIVER_NOT_EXPORTED
                )
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(receiver, filter)
            }
            try {
                if (adapter.startDiscovery()) {
                    done.await(seconds.toLong() + 2, TimeUnit.SECONDS)
                }
            } catch (e: Exception) {
                // Discovery is best-effort; bonded results still stand.
            } finally {
                try {
                    adapter.cancelDiscovery()
                } catch (e: Exception) {
                }
                try {
                    context.unregisterReceiver(receiver)
                } catch (e: Exception) {
                }
            }
        }
        val devices = JSONArray()
        found.values.sortedWith(
            compareByDescending<JSONObject> { it.optBoolean("bonded") }
                .thenBy { it.optString("name") }
        ).forEach { devices.put(it) }
        return JSONObject().put("ok", true).put("devices", devices)
    }

    private fun open(context: Context, body: JSONObject): JSONObject {
        val target = resolve(context, body) ?: return Actions.fail(
            "device_unavailable", "no paired serial link matches the target"
        )
        val id = target.optString("id")
        sessions[id]?.let {
            if (it.pumpAlive) {
                return JSONObject().put("ok", true)
                    .put("target", id).put("already_open", true)
            }
            sessions.remove(id)
        }
        return try {
            val session = when (target.optString("transport")) {
                "tcp" -> openTcp(context, target)
                "spp" -> openSpp(context, target)
                else -> return Actions.fail(
                    "invalid_param", "unknown transport", "transport"
                )
            }
            sessions[id] = session
            lastFailedId = null
            JSONObject().put("ok", true).put("target", id)
        } catch (e: Exception) {
            lastFailedId = id
            Actions.fail(
                "device_unavailable",
                "connect failed: ${e.message ?: e.javaClass.simpleName}"
            )
        }
    }

    private fun openTcp(context: Context, target: JSONObject): Session {
        val host = target.optString("host")
        val port = target.optInt("port", 35000)
        val ssid = target.optString("ssid")
        var cm: ConnectivityManager? = null
        var callback: ConnectivityManager.NetworkCallback? = null
        var network: Network? = null
        val socket: Socket
        if (ssid.isNotBlank() && Build.VERSION.SDK_INT >= 29) {
            // Bind the socket to the target's own Wi-Fi network (an
            // OBD adapter's access point, typically) without making
            // it the phone's default route: the rest of the phone
            // keeps its normal connectivity while the session lasts.
            if (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(
                    android.Manifest.permission.NEARBY_WIFI_DEVICES
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                throw SecurityException(
                    "nearby Wi-Fi permission is not granted; grant it " +
                        "in the app (More, Permissions)"
                )
            }
            val builder = WifiNetworkSpecifier.Builder().setSsid(ssid)
            val wpa = Connections.linkWpa(
                context, target.optString("id")
            )
            if (!wpa.isNullOrBlank()) builder.setWpa2Passphrase(wpa)
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .setNetworkSpecifier(builder.build())
                .build()
            cm = context.getSystemService(ConnectivityManager::class.java)
            val latch = CountDownLatch(1)
            callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(n: Network) {
                    network = n
                    latch.countDown()
                }

                override fun onUnavailable() {
                    latch.countDown()
                }
            }
            cm.requestNetwork(request, callback, 20_000)
            latch.await(21, TimeUnit.SECONDS)
            val bound = network ?: run {
                try {
                    cm.unregisterNetworkCallback(callback)
                } catch (e: Exception) {
                }
                throw java.io.IOException(
                    "the Wi-Fi network '$ssid' did not come up"
                )
            }
            socket = bound.socketFactory.createSocket()
        } else {
            socket = Socket()
        }
        socket.tcpNoDelay = true
        socket.connect(InetSocketAddress(host, port), 8_000)
        return Session(
            target.optString("id"), tcp = socket,
            cm = cm, callback = callback
        )
    }

    private fun openSpp(context: Context, target: JSONObject): Session {
        btGuard(context)?.let {
            throw IllegalStateException(
                it.optJSONObject("error")?.optString("message")
                    ?: "Bluetooth is not available"
            )
        }
        val adapter = adapter(context)!!
        val address = target.optString("address")
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (e: Exception) {
            throw IllegalArgumentException("invalid Bluetooth address")
        }
        val uuid = try {
            UUID.fromString(
                target.optString("uuid").ifBlank { SPP_UUID }
            )
        } catch (e: Exception) {
            UUID.fromString(SPP_UUID)
        }
        try {
            adapter.cancelDiscovery()
        } catch (e: Exception) {
        }
        val socket = device.createRfcommSocketToServiceRecord(uuid)
        socket.connect()
        return Session(target.optString("id"), bt = socket)
    }

    private fun send(context: Context, body: JSONObject): JSONObject {
        val target = resolve(context, body) ?: return Actions.fail(
            "device_unavailable", "no paired serial link matches the target"
        )
        val id = target.optString("id")
        val session = sessions[id]
        if (session == null || !session.pumpAlive) {
            return Actions.fail(
                "device_unavailable",
                "no open session for this target; open it first"
            )
        }
        val dataHex = body.optString("data_hex")
        val data: ByteArray = if (dataHex.isNotBlank()) {
            hexToBytes(dataHex) ?: return Actions.fail(
                "invalid_param", "data_hex is not valid hex", "data_hex"
            )
        } else {
            body.optString("data").toByteArray(Charsets.UTF_8)
        }
        val until = body.optString("until", ">")
        val quietMs = body.optLong("quiet_ms", 300).coerceIn(50, 5_000)
        val timeoutMs = body.optLong("timeout_ms", 4_000)
            .coerceIn(200, 20_000)
        val started = System.currentTimeMillis()
        val mark = session.size()
        try {
            session.output.write(data)
            session.output.flush()
        } catch (e: Exception) {
            lastFailedId = id
            closeSession(id)
            return Actions.fail(
                "device_unavailable", "write failed: ${e.message}"
            )
        }
        val untilBytes = until.toByteArray(Charsets.UTF_8)
        var lastGrowthAt = System.currentTimeMillis()
        var lastSize = mark
        var timedOut = false
        while (true) {
            val now = System.currentTimeMillis()
            val size = session.size()
            if (size != lastSize) {
                lastSize = size
                lastGrowthAt = now
            }
            val snap = session.snapshot(mark)
            if (untilBytes.isNotEmpty() &&
                containsBytes(snap, untilBytes)
            ) {
                break
            }
            if (snap.size >= MAX_READ) break
            if (size > mark && now - lastGrowthAt >= quietMs) break
            if (!session.pumpAlive && size == mark) {
                return Actions.fail(
                    "device_unavailable",
                    "the link closed while waiting for a reply"
                )
            }
            if (now - started >= timeoutMs) {
                timedOut = true
                break
            }
            Thread.sleep(25)
        }
        val bytes = session.snapshot(mark)
        val truncated = bytes.size >= MAX_READ
        val text = String(bytes, Charsets.UTF_8)
        return JSONObject()
            .put("ok", true)
            .put("target", id)
            .put("response", text)
            .put("response_b64", android.util.Base64.encodeToString(
                bytes, android.util.Base64.NO_WRAP
            ))
            .put("bytes", bytes.size)
            .put("timed_out", timedOut)
            .put("truncated", truncated)
            .put("duration_ms", System.currentTimeMillis() - started)
    }

    private fun closeCommand(context: Context, body: JSONObject): JSONObject {
        val target = resolve(context, body) ?: return Actions.fail(
            "device_unavailable", "no paired serial link matches the target"
        )
        val id = target.optString("id")
        val was = closeSession(id)
        return JSONObject().put("ok", true)
            .put("target", id).put("was_open", was)
    }

    private fun closeSession(id: String): Boolean {
        val s = sessions.remove(id) ?: return false
        s.close()
        return true
    }

    /** Close every session (service teardown, panic). */
    fun closeAll() {
        for (id in sessions.keys) closeSession(id)
    }

    private fun containsBytes(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return true
        }
        return false
    }

    private fun hexToBytes(hex: String): ByteArray? {
        val clean = hex.replace(" ", "").replace(":", "")
        if (clean.length % 2 != 0) return null
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val v = clean.substring(i * 2, i * 2 + 2).toIntOrNull(16)
                ?: return null
            out[i] = v.toByte()
        }
        return out
    }
}
