package mx.xcv.bifrost

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Agent-first layer 8: a generic BLE GATT surface. Scan lists nearby
 * peripherals with signal strength; connect holds one connection;
 * services enumerates the GATT tree; read, write and subscribe work
 * on any characteristic, addressed by service and characteristic UUID
 * (16-bit short forms accepted). Subscribed values arrive as
 * ble.value events through the layer-2 channel. Vendor protocols
 * stay the agent's business, driven through this surface; the bridge
 * knows nothing about any particular peripheral.
 */
object BleClient {

    private val operationInProgress = AtomicBoolean(false)

    private val CCCD: UUID =
        UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    @Volatile private var gatt: BluetoothGatt? = null

    @Volatile private var connectedAddress: String? = null

    @Volatile private var lastUsedMs = 0L

    /** The address of the live connection, if any. */
    fun currentConnection(): String? = connectedAddress

    // The last address whose connect attempt failed, for the red
    // status dot; cleared by the next successful connect.
    @Volatile private var lastFailedAddress: String? = null
    fun connectFailed(address: String): Boolean =
        lastFailedAddress?.equals(address, ignoreCase = true) == true

    /**
     * Watchdog tick: a connection the agent stops using is let go
     * after 90 idle seconds, so the peripheral's own app is never
     * blocked for long. Pairing records are unaffected.
     */
    fun tick() {
        // This watchdog runs on the main looper. Never wait for the
        // command lock: BLE scans and GATT callbacks can take seconds.
        if (!operationInProgress.compareAndSet(false, true)) return
        try {
            if (connectedAddress != null &&
                System.currentTimeMillis() - lastUsedMs > 90_000
            ) {
                disconnectInternal()
            }
        } finally {
            operationInProgress.set(false)
        }
    }

    private val subscribed = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var opLatch: CountDownLatch? = null
    @Volatile private var opOk = false
    @Volatile private var readValue: ByteArray? = null

    // The ATT MTU in effect for the current connection: 23 until the
    // negotiation at connect time raises it.
    @Volatile private var negotiatedMtu = 23

    // True only while a connect-time MTU request is awaiting its
    // callback, so an unsolicited MTU change cannot complete an
    // unrelated operation's latch.
    @Volatile private var mtuExchangePending = false

    private fun completeOp(ok: Boolean) {
        opOk = ok
        opLatch?.countDown()
    }

    private fun awaitOp(seconds: Long): Boolean {
        val latch = CountDownLatch(1)
        opLatch = latch
        opOk = false
        val done = try {
            latch.await(seconds, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        opLatch = null
        return done && opOk
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(
            g: BluetoothGatt, status: Int, newState: Int
        ) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connectedAddress = g.device.address
                lastUsedMs = System.currentTimeMillis()
                try {
                    g.discoverServices()
                } catch (e: Exception) {
                    completeOp(false)
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connectedAddress = null
                negotiatedMtu = 23
                subscribed.clear()
                completeOp(false)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            completeOp(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onMtuChanged(
            g: BluetoothGatt, mtu: Int, status: Int
        ) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                negotiatedMtu = mtu
            }
            if (mtuExchangePending) {
                mtuExchangePending = false
                completeOp(status == BluetoothGatt.GATT_SUCCESS)
            }
        }

        @Deprecated("pre-33 callback")
        override fun onCharacteristicRead(
            g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int
        ) {
            @Suppress("DEPRECATION")
            readValue = ch.value
            completeOp(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt, ch: BluetoothGattCharacteristic,
            value: ByteArray, status: Int
        ) {
            readValue = value
            completeOp(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int
        ) {
            completeOp(status == BluetoothGatt.GATT_SUCCESS)
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int
        ) {
            completeOp(status == BluetoothGatt.GATT_SUCCESS)
        }

        @Deprecated("pre-33 callback")
        override fun onCharacteristicChanged(
            g: BluetoothGatt, ch: BluetoothGattCharacteristic
        ) {
            @Suppress("DEPRECATION")
            emitValue(g.device.address, ch, ch.value ?: ByteArray(0))
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt, ch: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            emitValue(g.device.address, ch, value)
        }
    }

    private fun emitValue(
        address: String, ch: BluetoothGattCharacteristic, value: ByteArray
    ) {
        // The listener runs on a binder thread without a context; the
        // app context is recovered from the live gatt's device via the
        // stored application context holder.
        val context = appContext ?: return
        EventOutbox.emit(
            context, "ble.value", "ble",
            JSONObject()
                .put("address", address)
                .put("service", ch.service.uuid.toString())
                .put("characteristic", ch.uuid.toString())
                .put(
                    "value_b64",
                    Base64.encodeToString(value, Base64.NO_WRAP)
                )
                .put("value_hex", value.joinToString("") {
                    "%02x".format(it)
                })
        )
    }

    @Volatile private var appContext: Context? = null

    // ------------------------------------------------------------------
    // Guards and helpers.
    // ------------------------------------------------------------------

    fun hasPermissions(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= 31) {
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(
                    Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED
        } else {
            @Suppress("DEPRECATION")
            context.checkSelfPermission(Manifest.permission.BLUETOOTH) ==
                PackageManager.PERMISSION_GRANTED &&
                context.checkSelfPermission(
                    Manifest.permission.ACCESS_FINE_LOCATION
                ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun adapter(context: Context): BluetoothAdapter? =
        context.getSystemService(BluetoothManager::class.java)?.adapter

    private fun guard(context: Context): JSONObject? {
        appContext = context.applicationContext
        if (adapter(context) == null) {
            return Actions.fail(
                "device_unavailable", "this phone has no Bluetooth adapter"
            )
        }
        if (!hasPermissions(context)) {
            return Actions.fail(
                "device_unavailable",
                "Bluetooth permissions are not granted; grant them " +
                    "in the app (More, Permissions, Bluetooth)"
            )
        }
        if (adapter(context)?.isEnabled != true) {
            return Actions.fail(
                "device_unavailable", "Bluetooth is off on the phone"
            )
        }
        return null
    }

    private fun uuid(raw: String): UUID? = try {
        val s = raw.trim().lowercase()
        when (s.length) {
            4 -> UUID.fromString("0000$s-0000-1000-8000-00805f9b34fb")
            8 -> UUID.fromString("$s-0000-1000-8000-00805f9b34fb")
            else -> UUID.fromString(s)
        }
    } catch (e: Exception) {
        null
    }

    private fun propertiesOf(ch: BluetoothGattCharacteristic): JSONArray {
        val out = JSONArray()
        val p = ch.properties
        if (p and BluetoothGattCharacteristic.PROPERTY_READ != 0) {
            out.put("read")
        }
        if (p and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) {
            out.put("write")
        }
        if (p and BluetoothGattCharacteristic
                .PROPERTY_WRITE_NO_RESPONSE != 0
        ) {
            out.put("write_no_response")
        }
        if (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) {
            out.put("notify")
        }
        if (p and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0) {
            out.put("indicate")
        }
        return out
    }

    private fun findCharacteristic(
        body: JSONObject
    ): BluetoothGattCharacteristic? {
        val g = gatt ?: return null
        val serviceUuid = uuid(body.optString("service")) ?: return null
        val charUuid = uuid(body.optString("characteristic")) ?: return null
        return g.getService(serviceUuid)?.getCharacteristic(charUuid)
    }

    fun statusSummary(context: Context): JSONObject {
        appContext = context.applicationContext
        return JSONObject()
            .put("supported", adapter(context) != null)
            .put("permission", hasPermissions(context))
            .put("enabled", adapter(context)?.isEnabled == true)
            .put("connected", connectedAddress ?: JSONObject.NULL)
            .put("mtu", negotiatedMtu)
    }

    // ------------------------------------------------------------------
    // The command.
    // ------------------------------------------------------------------

    fun command(context: Context, body: JSONObject): JSONObject {
        if (!operationInProgress.compareAndSet(false, true)) {
            return Actions.fail("busy", "another BLE operation is in progress")
        }
        return try {
            commandInternal(context, body)
        } finally {
            operationInProgress.set(false)
        }
    }

    @Synchronized
    private fun commandInternal(context: Context, body: JSONObject): JSONObject {
        val action = body.optString("action")
        if (action == "status") {
            return JSONObject().put("ok", true)
                .put("status", statusSummary(context))
        }
        try {
            guard(context)?.let { return it }
        } catch (e: SecurityException) {
            return Actions.fail(
                "permission_denied",
                "Bluetooth permission was revoked or is unavailable"
            )
        }
        // A paired device may be referenced by name, index or address
        // through "device" instead of a raw "address".
        if (body.has("device") && !body.has("address")) {
            val ref = body.optString("device")
            val resolved = Connections.bleDeviceAddress(context, ref)
                ?: return Actions.fail(
                    "device_unavailable",
                    "no paired Bluetooth device matches '$ref'"
                )
            body.put("address", resolved)
        }
        if (connectedAddress != null) {
            lastUsedMs = System.currentTimeMillis()
        }
        val adapter = try {
            adapter(context) ?: return Actions.fail(
                "device_unavailable", "Bluetooth adapter is unavailable"
            )
        } catch (e: SecurityException) {
            return Actions.fail(
                "permission_denied",
                "Bluetooth permission was revoked or is unavailable"
            )
        }
        return try {
            when (action) {
            "scan" -> {
                val seconds = body.optInt("seconds", 6)
                    .coerceIn(1, 15)
                val found = mutableMapOf<String, JSONObject>()
                val scanner = adapter.bluetoothLeScanner
                    ?: return Actions.fail(
                        "device_unavailable", "no BLE scanner available"
                    )
                val scanCallback = object : ScanCallback() {
                    override fun onScanResult(
                        type: Int, result: ScanResult
                    ) {
                        val device = result.device ?: return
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
                        val entry = JSONObject()
                            .put("address", address)
                            .put("name", name ?: JSONObject.NULL)
                            .put("rssi", result.rssi)
                        val previous = found[address]
                        if (previous == null ||
                            result.rssi > previous.optInt("rssi")
                        ) {
                            found[address] = entry
                        }
                    }
                }
                try {
                    scanner.startScan(scanCallback)
                    Thread.sleep(seconds * 1000L)
                } finally {
                    try {
                        scanner.stopScan(scanCallback)
                    } catch (e: Exception) {
                        // Already stopped.
                    }
                }
                val devices = JSONArray()
                found.values.sortedByDescending { it.optInt("rssi") }
                    .forEach { devices.put(it) }
                JSONObject().put("ok", true).put("devices", devices)
            }
            "connect" -> {
                val address = body.optString("address")
                if (!BluetoothAdapter.checkBluetoothAddress(address)) {
                    return Actions.fail(
                        "invalid_param", "invalid Bluetooth address",
                        "address"
                    )
                }
                if (connectedAddress == address && gatt != null) {
                    return JSONObject().put("ok", true)
                        .put("address", address)
                        .put("mtu", negotiatedMtu)
                        .put("already", true)
                }
                disconnectInternal()
                val device = try {
                    adapter.getRemoteDevice(address)
                } catch (e: Exception) {
                    return Actions.fail(
                        "invalid_param", "invalid Bluetooth address",
                        "address"
                    )
                }
                // This surface is LE only: with the default transport,
                // Android may route GATT over BR/EDR on a dual-mode
                // device that holds an active classic link, where such
                // peripherals do not serve it, and discovery stalls.
                gatt = device.connectGatt(
                    context.applicationContext, false, callback,
                    BluetoothDevice.TRANSPORT_LE
                )
                if (gatt == null || !awaitOp(20)) {
                    lastFailedAddress = address
                    disconnectInternal()
                    return Actions.fail(
                        "exec_failed",
                        "could not connect or discover $address"
                    )
                }
                // Ask for the largest MTU the peripheral accepts:
                // long values (framed protocols) then travel as one
                // write instead of fragments the peer may not
                // reassemble. A refusal or silence is not fatal; the
                // default MTU simply stays in effect.
                try {
                    if (gatt?.requestMtu(517) == true) {
                        mtuExchangePending = true
                        awaitOp(5)
                    }
                } catch (e: Exception) {
                    // Keep the default MTU.
                } finally {
                    mtuExchangePending = false
                }
                if (lastFailedAddress?.equals(address, true) == true) {
                    lastFailedAddress = null
                }
                JSONObject().put("ok", true).put("address", address)
                    .put("mtu", negotiatedMtu)
            }
            "disconnect" -> {
                disconnectInternal()
                JSONObject().put("ok", true)
            }
            "services" -> {
                val g = gatt ?: return Actions.fail(
                    "device_unavailable", "no peripheral connected"
                )
                val services = JSONArray()
                for (service in g.services ?: emptyList()) {
                    val chars = JSONArray()
                    for (ch in service.characteristics ?: emptyList()) {
                        chars.put(
                            JSONObject()
                                .put("uuid", ch.uuid.toString())
                                .put("properties", propertiesOf(ch))
                        )
                    }
                    services.put(
                        JSONObject()
                            .put("uuid", service.uuid.toString())
                            .put("characteristics", chars)
                    )
                }
                JSONObject().put("ok", true).put("services", services)
            }
            "read" -> {
                val ch = findCharacteristic(body)
                    ?: return Actions.fail(
                        "not_found",
                        "characteristic not found on the connected " +
                            "peripheral"
                    )
                readValue = null
                if (gatt?.readCharacteristic(ch) != true) {
                    return Actions.fail(
                        "exec_failed", "the read did not start"
                    )
                }
                if (!awaitOp(10)) {
                    return Actions.fail(
                        "exec_failed", "the read timed out or failed"
                    )
                }
                val value = readValue ?: ByteArray(0)
                JSONObject().put("ok", true)
                    .put(
                        "value_b64",
                        Base64.encodeToString(value, Base64.NO_WRAP)
                    )
                    .put("value_hex", value.joinToString("") {
                        "%02x".format(it)
                    })
            }
            "write" -> {
                val ch = findCharacteristic(body)
                    ?: return Actions.fail(
                        "not_found",
                        "characteristic not found on the connected " +
                            "peripheral"
                    )
                val value = when {
                    body.has("value_b64") -> try {
                        Base64.decode(
                            body.optString("value_b64"), Base64.NO_WRAP
                        )
                    } catch (e: Exception) {
                        return Actions.fail(
                            "invalid_param", "value_b64 is not base64"
                        )
                    }
                    body.has("value_hex") -> {
                        val hex = body.optString("value_hex")
                            .replace(" ", "").replace(":", "")
                        if (hex.length % 2 != 0) {
                            return Actions.fail(
                                "invalid_param", "value_hex must be even"
                            )
                        }
                        try {
                            ByteArray(hex.length / 2) {
                                hex.substring(it * 2, it * 2 + 2)
                                    .toInt(16).toByte()
                            }
                        } catch (e: Exception) {
                            return Actions.fail(
                                "invalid_param", "value_hex is not hex"
                            )
                        }
                    }
                    body.has("value_text") ->
                        body.optString("value_text").toByteArray()
                    else -> return Actions.fail(
                        "missing_param",
                        "write needs value_b64, value_hex or value_text"
                    )
                }
                if (value.size > 512) {
                    return Actions.fail(
                        "invalid_param", "BLE write payload exceeds 512 bytes", "value"
                    )
                }
                // A caller that knows the peripheral can force the
                // write type: some characteristics offer both types,
                // and their owners never answer a with-response write.
                val forcedType = body.optString("write_type")
                if (forcedType.isNotEmpty() &&
                    forcedType != "default" &&
                    forcedType != "no_response"
                ) {
                    return Actions.fail(
                        "invalid_param",
                        "write_type must be 'default' or " +
                            "'no_response'",
                        "write_type"
                    )
                }
                val noResponse = when (forcedType) {
                    "no_response" -> true
                    "default" -> false
                    else -> ch.properties and
                        BluetoothGattCharacteristic
                            .PROPERTY_WRITE == 0 &&
                        ch.properties and BluetoothGattCharacteristic
                            .PROPERTY_WRITE_NO_RESPONSE != 0
                }
                if (noResponse && value.size > negotiatedMtu - 3) {
                    return Actions.fail(
                        "invalid_param",
                        "a no-response write is limited to " +
                            "${negotiatedMtu - 3} bytes at the " +
                            "current MTU",
                        "value"
                    )
                }
                val started = if (Build.VERSION.SDK_INT >= 33) {
                    gatt?.writeCharacteristic(
                        ch, value,
                        if (noResponse) {
                            BluetoothGattCharacteristic
                                .WRITE_TYPE_NO_RESPONSE
                        } else {
                            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                        }
                    ) == BluetoothStatusSuccess
                } else {
                    @Suppress("DEPRECATION")
                    ch.value = value
                    @Suppress("DEPRECATION")
                    ch.writeType = if (noResponse) {
                        BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    } else {
                        BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    }
                    @Suppress("DEPRECATION")
                    gatt?.writeCharacteristic(ch) == true
                }
                if (!started) {
                    return Actions.fail(
                        "exec_failed", "the write did not start"
                    )
                }
                if (!noResponse && !awaitOp(10)) {
                    return Actions.fail(
                        "exec_failed", "the write timed out or failed"
                    )
                }
                JSONObject().put("ok", true)
                    .put("written", value.size)
            }
            "subscribe" -> {
                val ch = findCharacteristic(body)
                    ?: return Actions.fail(
                        "not_found",
                        "characteristic not found on the connected " +
                            "peripheral"
                    )
                val on = body.optBoolean("on", true)
                val g = gatt!!
                if (g.setCharacteristicNotification(ch, on) != true) {
                    return Actions.fail(
                        "exec_failed",
                        "could not set the notification state"
                    )
                }
                val cccd = ch.getDescriptor(CCCD)
                if (cccd != null) {
                    val indicate = ch.properties and
                        BluetoothGattCharacteristic.PROPERTY_INDICATE != 0
                    val payload = when {
                        !on -> BluetoothGattDescriptor
                            .DISABLE_NOTIFICATION_VALUE
                        indicate -> BluetoothGattDescriptor
                            .ENABLE_INDICATION_VALUE
                        else -> BluetoothGattDescriptor
                            .ENABLE_NOTIFICATION_VALUE
                    }
                    val started = if (Build.VERSION.SDK_INT >= 33) {
                        g.writeDescriptor(cccd, payload) ==
                            BluetoothStatusSuccess
                    } else {
                        @Suppress("DEPRECATION")
                        cccd.value = payload
                        @Suppress("DEPRECATION")
                        g.writeDescriptor(cccd)
                    }
                    if (!started) {
                        return Actions.fail(
                            "exec_failed",
                            "the subscription descriptor write could not be started"
                        )
                    }
                    if (!awaitOp(10)) {
                        return Actions.fail(
                            "exec_failed",
                            "the subscription write timed out"
                        )
                    }
                }
                val key = "${ch.service.uuid}:${ch.uuid}"
                if (on) subscribed.add(key) else subscribed.remove(key)
                JSONObject().put("ok", true)
                    .put("subscribed", JSONArray(subscribed.toList()))
            }
            else -> Actions.fail(
                "unknown_action", "unknown ble action: $action"
            )
            }
        } catch (e: SecurityException) {
            Actions.fail(
                "permission_denied",
                "Bluetooth permission was revoked or is unavailable"
            )
        }
    }

    private const val BluetoothStatusSuccess = 0

    private fun disconnectInternal() {
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (e: Exception) {
            // Already gone.
        }
        gatt = null
        connectedAddress = null
        negotiatedMtu = 23
        subscribed.clear()
    }
}
