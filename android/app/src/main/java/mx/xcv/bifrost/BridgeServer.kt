package mx.xcv.bifrost

import android.content.Context
import android.util.Base64
import io.github.muntashirakon.adb.android.AdbMdns
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The bridge HTTP server: the same protocol the Python/Termux server spoke,
 * so the existing agent-side client (bridge.py) works unchanged apart from
 * the token. Endpoints: GET /ping, POST /adb, POST /batch, POST /cast,
 * POST /wake, POST /discover.
 * Auth: X-Bridge-Token header, constant-time comparison.
 */
class BridgeServer(private val context: Context) {

    @Volatile
    var isRunning: Boolean = false
        private set

    private var serverSocket: ServerSocket? = null
    @Volatile private var requestPool = newRequestPool()

    private fun newRequestPool() = ThreadPoolExecutor(
        4, 8, 30, TimeUnit.SECONDS,
        ArrayBlockingQueue(32),
        { runnable -> Thread(runnable, "bifrost-req").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()
    ).apply { allowCoreThreadTimeOut(true) }

    fun start() {
        if (isRunning) return
        if (requestPool.isShutdown) requestPool = newRequestPool()
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress("0.0.0.0", PORT))
        serverSocket = socket
        isRunning = true
        thread(name = "bifrost-http") {
            while (isRunning) {
                try {
                    val client = socket.accept()
                    client.soTimeout = 5_000
                    try {
                        requestPool.execute { handle(client) }
                    } catch (_: RejectedExecutionException) {
                        try {
                            reply(client, 503, JSONObject().put("ok", false).put("error", "server busy"))
                        } catch (_: Exception) {
                            // Client disconnected.
                        } finally {
                            client.close()
                        }
                    }
                } catch (e: Exception) {
                    if (isRunning) {
                        // transient accept failure; keep serving
                    }
                }
            }
        }
    }

    fun stop() {
        isRunning = false
        try {
            serverSocket?.close()
        } catch (e: Exception) {
            // already closed
        }
        serverSocket = null
        requestPool.shutdownNow()
    }

    private fun handle(client: Socket) {
        try {
            client.soTimeout = 5_000
            val input = BufferedInputStream(client.getInputStream())
            val head = readHead(input) ?: run {
                client.close()
                return
            }
            val lines = head.split("\r\n")
            val requestParts = lines[0].split(" ")
            if (requestParts.size < 2) {
                reply(client, 400, JSONObject().put("ok", false).put("error", "bad request"))
                return
            }
            val method = requestParts[0]
            val path = requestParts[1]
            val headers = mutableMapOf<String, String>()
            for (line in lines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
            }
            val givenToken = headers["x-bridge-token"] ?: ""
            val expectedToken = Connections.token(context)
            if (expectedToken.isNullOrEmpty()) {
                reply(client, 503, JSONObject().put("ok", false).put("error", "authentication unavailable"))
                return
            }
            if (!MessageDigest.isEqual(givenToken.toByteArray(), expectedToken.toByteArray())) {
                reply(client, 403, JSONObject().put("ok", false).put("error", "bad token"))
                return
            }
            client.soTimeout = 120_000
            var body = JSONObject()
            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            if (contentLength > 0) {
                val raw = ByteArray(contentLength.coerceAtMost(MAX_BODY))
                var read = 0
                while (read < raw.size) {
                    val n = input.read(raw, read, raw.size - read)
                    if (n == -1) break
                    read += n
                }
                body = try {
                    JSONObject(String(raw, 0, read, Charsets.UTF_8))
                } catch (e: Exception) {
                    JSONObject()
                }
            }
            val response = route(method, path, body)
            reply(client, 200, response)
        } catch (e: Exception) {
            try {
                reply(client, 500, JSONObject().put("ok", false).put("error", "internal server error"))
            } catch (ignored: Exception) {
                // socket already gone
            }
        } finally {
            try {
                client.close()
            } catch (e: Exception) {
                // already closed
            }
        }
    }

    private fun readHead(input: BufferedInputStream): String? {
        val buffer = ByteArrayOutputStream()
        var matched = 0
        val terminator = byteArrayOf(13, 10, 13, 10)
        val failure = intArrayOf(0, 0, 1, 2)
        while (buffer.size() < 16384) {
            val b = input.read()
            if (b == -1) return if (buffer.size() == 0) null else buffer.toString(Charsets.UTF_8.name())
            buffer.write(b)
            while (matched > 0 && b.toByte() != terminator[matched]) {
                matched = failure[matched - 1]
            }
            if (b.toByte() == terminator[matched]) matched++
            if (matched == terminator.size) break
        }
        return buffer.toString(Charsets.UTF_8.name())
    }

    private fun reply(client: Socket, code: Int, obj: JSONObject) {
        val body = obj.toString().toByteArray(Charsets.UTF_8)
        val reason = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            403 -> "Forbidden"
            503 -> "Service Unavailable"
            else -> "Internal Server Error"
        }
        val head = "HTTP/1.1 $code $reason\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        val out = client.getOutputStream()
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(body)
        out.flush()
    }

    private fun route(method: String, path: String, body: JSONObject): JSONObject {
        val captureLocalCommand = method == "POST" && path in setOf(
            "/wake", "/adb", "/batch", "/cast", "/camera", "/act", "/ui",
            "/files", "/automation", "/ble", "/stream"
        )
        val dispatchStartedAtMs = if (captureLocalCommand) System.currentTimeMillis() else null
        val resp = when {
            method == "GET" && path == "/ping" -> JSONObject()
                .put("ok", true)
                .put("tv_connected", Connections.tvIsUp())
                .put("tv_endpoint", Connections.tvEndpoint(context))
                .put("phone_connected", Connections.phoneIsUp())
                .put("phone_endpoint", Connections.phoneEndpoint ?: JSONObject.NULL)
            method == "POST" && path == "/wake" -> {
                val (ok, info) = Connections.wakeTv(context)
                if (ok) JSONObject().put("ok", true).put("woke_via", info)
                else JSONObject().put("ok", false).put("error", info)
            }
            method == "POST" && path == "/discover" -> discover()
            method == "POST" && path == "/adb" -> adb(body)
            method == "POST" && path == "/batch" -> BatchRunner.run(context, body)
            method == "POST" && path == "/cast" -> CastClient.execute(context, body)
            method == "POST" && path == "/camera" -> CameraClient.execute(context, body)
            method == "POST" && path == "/describe" -> Describe.build(context)
            method == "POST" && path == "/act" -> Actions.execute(context, body)
            method == "POST" && path == "/ui" -> UiTree.command(context, body)
            method == "POST" && path == "/files" -> Transfers.command(context, body)
            method == "POST" && path == "/automation" -> Automation.command(context, body)
            method == "POST" && path == "/audit" -> Audit.command(context, body)
            method == "POST" && path == "/ble" -> BleClient.command(context, body)
            method == "POST" && path == "/stream" -> StreamLinks.command(context, body)
            method == "POST" && path == "/panic" -> {
                // Confirmation is returned first; Panic runs on its own
                // thread and tears everything down.
                Panic.execute(context)
                JSONObject().put("ok", true).put("panic", "confirmed")
            }
            else -> JSONObject().put("ok", false).put("error", "not found")
        }
        if (captureLocalCommand) {
            try {
                val finishedAtMs = System.currentTimeMillis()
                val elapsedMs = (finishedAtMs - (dispatchStartedAtMs ?: finishedAtMs)).coerceAtLeast(0L)
                val payloadSnapshot = Sanitizer.sanitize(body, CommandRecordStore.PAYLOAD_CAP_BYTES)
                val resultSnapshot = Sanitizer.sanitize(resp, CommandRecordStore.RESULT_CAP_BYTES)
                CommandRecordStore.upsert(
                    context,
                    CommandRecord(
                        id = UUID.randomUUID().toString(),
                        kind = path.removePrefix("/"),
                        lane = "local",
                        source = "local_http",
                        status = if (resp.optBoolean("ok")) "done" else "failed",
                        created_at_ms = dispatchStartedAtMs,
                        finished_at_ms = finishedAtMs,
                        returned_at_ms = finishedAtMs,
                        spans_ms = JSONObject().put("exec", elapsedMs).put("total", elapsedMs),
                        payload = payloadSnapshot.value,
                        result = resultSnapshot.value,
                        ok = resp.optBoolean("ok"),
                        payload_truncated = payloadSnapshot.metadata.truncated,
                        result_truncated = resultSnapshot.metadata.truncated
                    )
                )
            } catch (_: Exception) {
                // Local command capture is diagnostic only and must not affect its response.
            }
        }
        // Layer 7: every executed command lands in the audit log.
        if (method == "POST") {
            Audit.record(
                context, "local", auditLabel(path, body),
                resp.optBoolean("ok")
            )
        }
        return resp
    }

    private fun auditLabel(path: String, body: JSONObject): String =
        when (path) {
            "/act" -> "act ${body.optString("device")} " +
                body.optString("action")
            "/cast", "/camera", "/files", "/ble", "/stream",
            "/automation", "/audit" ->
                "${path.removePrefix("/")} ${body.optString("action")}"
            "/ui" -> "ui ${body.optString("device")}"
            else -> path.removePrefix("/")
        }.trim()

    private fun adb(body: JSONObject): JSONObject {
        val argsJson = body.optJSONArray("args") ?: return JSONObject().put("ok", false).put("error", "args must be a list of strings")
        val args = (0 until argsJson.length()).map { argsJson.optString(it) }
        val target = body.optString("target", "AUTO")
        val binary = body.optBoolean("binary", false)
        val timeout = body.optInt("timeout", 60).coerceIn(5, 300)

        var resolved = Connections.resolve(context, target)
            ?: return JSONObject().put("ok", false).put("error", notFoundMessage(target))
        var result = Connections.exec(resolved.first, args, binary, timeout)
        if (result.rc == -1 && !Connections.isUp(resolved.first)) {
            // Stale connection: re-resolve once and retry, like the old server
            // re-ran adb connect on every request.
            resolved = Connections.resolve(context, target)
                ?: return JSONObject().put("ok", false).put("error", notFoundMessage(target))
            result = Connections.exec(resolved.first, args, binary, timeout)
        }
        val resp = JSONObject()
            .put("ok", result.rc == 0)
            .put("rc", result.rc)
            .put("stderr", result.stderr)
            .put("target_used", resolved.second)
        if (binary) {
            resp.put("stdout_b64", Base64.encodeToString(result.stdout, Base64.NO_WRAP))
        } else {
            resp.put("stdout", String(result.stdout, Charsets.UTF_8))
        }
        return resp
    }

    private fun notFoundMessage(target: String): String = when (target) {
        "PHONE" -> "phone not found via mDNS discovery or cached port"
        "AUTO" -> "TV not found at cached endpoint"
        else -> "device not connected at $target"
    }

    private fun discover(): JSONObject {
        val services = JSONArray()
        val latch = CountDownLatch(2)
        val scanners = listOf(AdbMdns.SERVICE_TYPE_TLS_CONNECT, AdbMdns.SERVICE_TYPE_TLS_PAIRING).map { type ->
            AdbMdns(context, type) { address, port ->
                val entry = JSONObject()
                    .put("type", type)
                    .put("host", address?.hostAddress ?: "")
                    .put("port", port)
                synchronized(services) { services.put(entry) }
            }
        }
        scanners.forEach { it.start() }
        // Discovery is best-effort: give NSD a few seconds, then answer with
        // whatever was heard. The latch is not awaited per service because
        // listeners fire zero or more times; use a timed wait instead.
        Thread.sleep(4000)
        scanners.forEach {
            try {
                it.stop()
            } catch (e: Exception) {
                // already stopped
            }
        }
        latch.countDown()
        latch.countDown()
        return JSONObject().put("ok", true).put("services", services)
    }

    companion object {
        const val PORT = 8377
        private const val MAX_BODY = 64 * 1024
    }
}
