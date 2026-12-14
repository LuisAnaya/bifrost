package mx.xcv.bifrost

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Cloud relay client. When enabled, the app dials OUT to the relay and
 * polls for commands, so the agent can reach the bridge on any internet
 * connection (mobile data included) with no VPN and no inbound path.
 * Commands execute through the same Connections engine as the local HTTP
 * server and results are posted back verbatim.
 *
 * Relay protocol (see relay/ in the repo):
 *   GET  /api/pending          -> 204, or { id, kind, target, args, binary, timeout_ms }
 *   POST /api/result?id=<uuid> -> the bridge result JSON
 * Auth: X-Relay-Token header with the bridge token; the relay stores only
 * its SHA-256 hash.
 */
object RelayClient {

    private val running = AtomicBoolean(false)
    private var worker: Thread? = null
    private var idleCycles = 0

    @Volatile
    var status: String = "off"
        private set

    /** Last successful relay poll, for the connection watchdog. */
    @Volatile
    var lastPollOkAt: Long = 0L
        private set

    fun healthy(): Boolean =
        running.get() && System.currentTimeMillis() - lastPollOkAt < 20_000L

    /**
     * Direct Boot restricted mode: while the device is locked after a
     * reboot, only payload-free plaintext commands (ping, panic) run and
     * results are posted unencrypted, because the E2E key lives in
     * credential-protected storage. Set by BridgeService.
     */
    @Volatile
    var restricted: Boolean = false

    fun isEnabled(context: Context): Boolean = Connections.relayEnabled(context)

    fun relayUrl(context: Context): String = Connections.relayUrl(context)

    fun setEnabled(context: Context, enabled: Boolean) {
        Connections.setRelayEnabled(context, enabled)
        if (enabled) start(context) else stop()
    }

    fun setUrl(context: Context, url: String) {
        Connections.setRelayUrl(context, url)
    }

    fun start(context: Context) {
        if (!isEnabled(context)) return
        if (running.getAndSet(true)) return
        val appContext = context.applicationContext
        worker = thread(name = "bifrost-relay") { loop(appContext) }
    }

    fun stop() {
        running.set(false)
        worker?.interrupt()
        worker = null
        status = "off"
    }

    private fun loop(context: Context) {
        status = "polling"
        while (running.get()) {
            try {
                var command = poll(context)
                lastPollOkAt = System.currentTimeMillis()
                if (command == null) {
                    // Idle cycle: sync the instruction inbox (statuses,
                    // replies, announcements) on EVERY cycle so a reply is
                    // picked up within one poll interval (~3 s) instead of
                    // ~15 s. The fetch is small; commands keep priority.
                    idleCycles++
                    if (!restricted) {
                        try {
                            Inbox.sync(context)
                        } catch (e: Exception) {
                            // Inbox sync is best-effort; commands keep flowing.
                        }
                        try {
                            EventOutbox.flush(context)
                        } catch (e: Exception) {
                            // Events are best-effort; commands keep flowing.
                        }
                    }
                    sleep(3000)
                    continue
                }
                val id = command.getString("id")
                val enc = command.optJSONObject("enc")
                if (restricted) {
                    // Direct Boot restricted mode (pre-unlock): the E2E key
                    // and ADB identity live in credential-protected storage
                    // and are unavailable. Only payload-free plaintext
                    // commands (ping, panic) are accepted; a forged one can
                    // cost availability, never data or control.
                    if (enc != null) {
                        postResult(
                            context, id,
                            JSONObject().put("ok", false)
                                .put("error", "device locked (direct boot): only plaintext ping/panic accepted")
                        )
                        status = "polling (locked)"
                        continue
                    }
                    val kind = command.optString("kind")
                    if (kind != "ping" && kind != "panic") {
                        postResult(
                            context, id,
                            JSONObject().put("ok", false)
                                .put("error", "device locked (direct boot): command refused")
                        )
                        status = "polling (locked)"
                        continue
                    }
                } else if (enc == null && RelayCrypto.hasKey(context) &&
                    command.optString("kind") != "panic"
                ) {
                    // With an E2E key configured, plaintext relay commands
                    // are refused: a database-level injection must not be
                    // able to make the phone execute anything. Panic is the
                    // single exception: it carries no payload and a forged
                    // one can only cost availability.
                    postResult(
                        context, id,
                        JSONObject().put("ok", false)
                            .put("error", "plaintext relay command refused (E2E key configured)")
                    )
                    status = "polling"
                    continue
                }
                if (enc != null && !restricted) {
                    val plain = RelayCrypto.decrypt(context, enc)
                    if (plain == null) {
                        postResult(
                            context, id,
                            JSONObject().put("ok", false)
                                .put("error", "e2e decrypt failed (key missing or wrong)")
                        )
                        status = "polling"
                        continue
                    }
                    command = JSONObject(plain).put("id", id)
                }
                status = "executing ${command.optString("kind")}"
                val result = execute(context, command)
                postResult(context, id, result)
                if (command.optString("kind") == "panic") {
                    // Result is posted first so the agent gets confirmation;
                    // then the bridge destroys itself.
                    Panic.execute(context)
                }
                status = "polling"
            } catch (e: InterruptedException) {
                break
            } catch (e: Exception) {
                status = "error: ${e.message?.take(60)}"
                sleep(10000)
            }
        }
        status = "off"
    }

    private fun sleep(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            throw e
        }
    }

    private fun open(context: Context, path: String, method: String): HttpURLConnection {
        val base = relayUrl(context).trimEnd('/')
        val conn = URL(base + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.setRequestProperty("X-Relay-Token", Connections.token(context))
        conn.connectTimeout = 15000
        return conn
    }

    private fun poll(context: Context): JSONObject? {
        val conn = open(context, "/api/pending", "GET")
        conn.readTimeout = 35000
        val code = conn.responseCode
        if (code == 204) return null
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.readBytes()?.toString(Charsets.UTF_8) ?: ""
        if (code !in 200..299) throw RuntimeException("pending HTTP $code: ${text.take(120)}")
        return JSONObject(text)
    }

    private fun postResult(context: Context, id: String, result: JSONObject) {
        val envelope = if (restricted) null else RelayCrypto.encrypt(context, result.toString())
        val payload = if (envelope != null) {
            JSONObject().put("enc", envelope)
        } else {
            result
        }
        val body = payload.toString().toByteArray(Charsets.UTF_8)
        val conn = open(context, "/api/result?id=$id", "POST")
        conn.doOutput = true
        conn.readTimeout = 60000
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(body) }
        val code = conn.responseCode
        if (code !in 200..299) {
            val text = conn.errorStream?.readBytes()?.toString(Charsets.UTF_8) ?: ""
            throw RuntimeException("result HTTP $code: ${text.take(120)}")
        }
    }

    // --- Agent instruction inbox (Phase 1) ----------------------------------
    // Instructions and replies are always E2E envelopes; the relay stores
    // ciphertext only and refuses plaintext bodies for this resource.

    /** POST /api/instructions with an encrypted envelope; returns the id. */
    fun postInstruction(context: Context, envelope: JSONObject): String {
        val body = JSONObject().put("enc", envelope).toString()
            .toByteArray(Charsets.UTF_8)
        val conn = open(context, "/api/instructions", "POST")
        conn.doOutput = true
        conn.readTimeout = 30000
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(body) }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.readBytes()?.toString(Charsets.UTF_8) ?: ""
        if (code !in 200..299) {
            throw RuntimeException("instructions HTTP $code: ${text.take(120)}")
        }
        return JSONObject(text).getString("id")
    }

    /** POST /api/events with an encrypted envelope; returns the id. */
    fun postEvent(context: Context, envelope: JSONObject): String {
        val body = JSONObject().put("enc", envelope).toString()
            .toByteArray(Charsets.UTF_8)
        val conn = open(context, "/api/events", "POST")
        conn.doOutput = true
        conn.readTimeout = 30000
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(body) }
        val code = conn.responseCode
        val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
            ?.readBytes()?.toString(Charsets.UTF_8) ?: ""
        if (code !in 200..299) {
            throw RuntimeException("events HTTP $code: ${text.take(120)}")
        }
        return JSONObject(text).getString("id")
    }

    /** GET /api/instructions; returns the instructions array, or null. */
    fun fetchInstructions(context: Context): JSONArray? {
        return try {
            val conn = open(context, "/api/instructions?limit=50", "GET")
            conn.readTimeout = 30000
            val code = conn.responseCode
            if (code !in 200..299) return null
            val text = conn.inputStream?.readBytes()?.toString(Charsets.UTF_8) ?: ""
            JSONObject(text).optJSONArray("instructions")
        } catch (e: Exception) {
            null
        }
    }

    private fun execute(context: Context, command: JSONObject): JSONObject {
        val resp = executeInner(context, command)
        // Layer 7: every executed command lands in the audit log.
        val kind = command.optString("kind")
        Audit.record(
            context, "relay",
            if (kind.isBlank()) "adb" else Automation.labelOf(command),
            resp.optBoolean("ok")
        )
        return resp
    }

    private fun executeInner(
        context: Context, command: JSONObject
    ): JSONObject {
        return when (command.optString("kind")) {
            "cast" -> CastClient.execute(context, command)
            "camera" -> CameraClient.execute(context, command)
            "describe" -> Describe.build(context)
            "files" -> Transfers.command(context, command)
            "automation" -> Automation.command(context, command)
            "audit" -> Audit.command(context, command)
            "ble" -> BleClient.command(context, command)
            "act" -> {
                val resp = Actions.execute(context, command)
                val result = resp.optJSONObject("result")
                if (result != null && result.has("stdout_b64")) {
                    shrinkScreenshot(result)
                }
                resp
            }
            "ui" -> UiTree.command(context, command)
            "batch" -> {
                val resp = BatchRunner.run(context, command)
                // Oversized binary step results (screenshots) get the
                // same shrink single binary commands get, so the batch
                // result stays under the relay's body cap.
                val steps = resp.optJSONArray("results")
                if (steps != null) {
                    for (i in 0 until steps.length()) {
                        val step = steps.optJSONObject(i) ?: continue
                        if (step.has("stdout_b64")) shrinkScreenshot(step)
                    }
                }
                resp
            }
            "panic" -> JSONObject().put("ok", true).put("panic", "confirmed")
            "wake" -> {
                val (ok, info) = Connections.wakeTv(context)
                if (ok) JSONObject().put("ok", true).put("woke_via", info)
                else JSONObject().put("ok", false).put("error", info)
            }
            "ping" -> if (restricted) {
                JSONObject()
                    .put("ok", true)
                    .put("locked", true)
                    .put("direct_boot", true)
            } else {
                JSONObject()
                    .put("ok", true)
                    .put("tv_connected", Connections.tv.isConnected)
                    .put("tv_endpoint", Connections.tvEndpoint(context))
                    .put("phone_connected", Connections.phone.isConnected)
                    .put("phone_endpoint", Connections.phoneEndpoint ?: JSONObject.NULL)
            }
            else -> {
                val argsJson = command.optJSONArray("args") ?: JSONArray()
                val args = (0 until argsJson.length()).map { argsJson.optString(it) }
                val target = command.optString("target", "AUTO")
                val binary = command.optBoolean("binary", false)
                val timeoutSec = (command.optLong("timeout_ms", 60000) / 1000)
                    .toInt().coerceIn(5, 300)
                var resolved = Connections.resolve(context, target)
                    ?: return JSONObject().put("ok", false)
                        .put("error", "device not connected for target $target")
                var result = Connections.exec(resolved.first, args, binary, timeoutSec)
                if (result.rc == -1 && !resolved.first.isConnected) {
                    resolved = Connections.resolve(context, target)
                        ?: return JSONObject().put("ok", false)
                            .put("error", "device not connected for target $target")
                    result = Connections.exec(resolved.first, args, binary, timeoutSec)
                }
                val resp = JSONObject()
                    .put("ok", result.rc == 0)
                    .put("rc", result.rc)
                    .put("stderr", result.stderr)
                    .put("target_used", resolved.second)
                if (binary) {
                    resp.put(
                        "stdout_b64",
                        Base64.encodeToString(result.stdout, Base64.NO_WRAP)
                    )
                    shrinkScreenshot(resp)
                } else {
                    resp.put("stdout", String(result.stdout, Charsets.UTF_8))
                }
                resp
            }
        }
    }

    /**
     * Serverless relays cap request bodies (Vercel: about 4.5 MB). A full
     * resolution PNG screenshot can exceed that once base64 encoded, so an
     * oversized image is transcoded to a 1080-wide JPEG before upload and
     * flagged with stdout_format so the client saves it with the right
     * extension.
     */
    private fun shrinkScreenshot(result: JSONObject) {
        val b64 = result.optString("stdout_b64", "")
        if (b64.length <= 3_000_000) return
        try {
            val png = Base64.decode(b64, Base64.NO_WRAP)
            val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size) ?: return
            val scaled = if (bitmap.width > 1080) {
                val h = bitmap.height * 1080 / bitmap.width
                Bitmap.createScaledBitmap(bitmap, 1080, h, true)
            } else bitmap
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 80, out)
            result.put("stdout_b64", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
            result.put("stdout_format", "jpeg")
        } catch (e: Exception) {
            // Keep the original payload if transcoding fails.
        }
    }
}
