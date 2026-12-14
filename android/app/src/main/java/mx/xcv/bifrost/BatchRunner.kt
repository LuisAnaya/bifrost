package mx.xcv.bifrost

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Shared batch executor: runs a list of steps against one device in a
 * single call, so a sequence that used to cost one bridge round trip per
 * action (dozens for something like counting volume keyevents) costs
 * exactly one, on both transports. BridgeServer exposes it as POST
 * /batch; RelayClient dispatches kind "batch" to the same code, so the
 * direct and relay paths can never drift apart.
 *
 * Body: {target, stop_on_error, timeout (seconds, direct) or timeout_ms
 * (relay), steps: [...]}. Step kinds:
 *   {"do":"key","code":24,"repeat":20,"delay_ms":120}
 *   {"do":"keys","codes":[24,24,23],"delay_ms":100}
 *   {"do":"shell","args":["shell","dumpsys","power"],"binary":false}
 *   {"do":"wait","ms":500}
 *   {"do":"wake"}
 *   {"do":"shot"}
 *   {"do":"cast","action":"volume_set","level":0.25}
 * Key repeats and delays run on the phone, inside one shell invocation.
 * The response carries one result per executed step, in order; text
 * stdout is truncated so a batch result always fits the relay's body
 * cap, and binary steps keep the full payload (the relay path shrinks
 * oversized screenshots afterwards, like single commands).
 */
object BatchRunner {

    private const val MAX_STEPS = 200
    private const val MAX_TEXT_OUT = 32 * 1024
    private const val MAX_WAIT_MS = 30_000L
    private const val MAX_REPEAT = 200
    private const val MAX_DELAY_MS = 5_000L

    fun run(context: Context, body: JSONObject): JSONObject {
        val stepsJson = body.optJSONArray("steps")
            ?: return JSONObject().put("ok", false)
                .put("error", "steps must be a list")
        if (stepsJson.length() == 0) {
            return JSONObject().put("ok", false).put("error", "steps is empty")
        }
        if (stepsJson.length() > MAX_STEPS) {
            return JSONObject().put("ok", false)
                .put("error", "too many steps (max $MAX_STEPS)")
        }
        val target = body.optString("target", "AUTO")
        val stopOnError = body.optBoolean("stop_on_error", false)
        val budgetSec = if (body.has("timeout")) {
            body.optInt("timeout", 120)
        } else {
            (body.optLong("timeout_ms", 120_000) / 1000).toInt()
        }.coerceIn(5, 300)
        val deadline = System.currentTimeMillis() + budgetSec * 1000L

        var resolved = Connections.resolve(context, target)
            ?: return JSONObject().put("ok", false)
                .put("error", "device not connected for target $target")
        var conn = resolved.first
        val targetUsed = resolved.second

        val results = JSONArray()
        var allOk = true
        var stoppedAt: Any = JSONObject.NULL
        var fatal: String? = null

        for (i in 0 until stepsJson.length()) {
            if (System.currentTimeMillis() > deadline) {
                allOk = false
                stoppedAt = i
                fatal = "batch timeout"
                break
            }
            val step = stepsJson.optJSONObject(i) ?: JSONObject()
            val remaining = ((deadline - System.currentTimeMillis()) / 1000)
                .toInt().coerceIn(1, 300)
            val out = runStep(context, target, conn, step, remaining)
            conn = out.second
            results.put(out.first)
            if (!out.first.optBoolean("ok")) {
                allOk = false
                if (stopOnError) {
                    stoppedAt = i
                    break
                }
            }
        }

        val resp = JSONObject()
            .put("ok", allOk)
            .put("target_used", targetUsed)
            .put("results", results)
            .put("stopped_at", stoppedAt)
        if (fatal != null) resp.put("error", fatal)
        return resp
    }

    /** Returns the step result and the connection to keep using. */
    private fun runStep(
        context: Context,
        target: String,
        conn: DeviceConnection,
        step: JSONObject,
        timeoutSec: Int
    ): Pair<JSONObject, DeviceConnection> {
        val kind = step.optString("do")
        val res = JSONObject().put("do", kind)
        return when (kind) {
            "key", "keys" -> {
                val codes = mutableListOf<Int>()
                if (kind == "key") {
                    if (!step.has("code")) {
                        res.put("ok", false).put("error", "key step needs a code")
                        return res to conn
                    }
                    codes.add(step.optInt("code"))
                } else {
                    val arr = step.optJSONArray("codes")
                    if (arr == null || arr.length() == 0) {
                        res.put("ok", false).put("error", "keys step needs codes")
                        return res to conn
                    }
                    for (j in 0 until arr.length()) codes.add(arr.optInt(j))
                }
                val repeat = step.optInt("repeat", 1).coerceIn(1, MAX_REPEAT)
                val delayMs = step.optLong("delay_ms", 0)
                    .coerceIn(0, MAX_DELAY_MS)
                // One shell invocation for the whole sequence: the phone
                // runs the repeats and sleeps locally.
                val parts = mutableListOf<String>()
                var first = true
                for (code in codes) {
                    repeat(repeat) {
                        if (!first && delayMs > 0) {
                            parts.add(
                                "sleep " + String.format(
                                    Locale.US, "%.3f", delayMs / 1000.0
                                )
                            )
                        }
                        parts.add("input keyevent $code")
                        first = false
                    }
                }
                val (r, used) = execOn(
                    context, target, conn,
                    listOf("shell", parts.joinToString("; ")), false, timeoutSec
                )
                res.put("ok", r.rc == 0).put("rc", r.rc)
                if (r.stderr.isNotEmpty()) res.put("stderr", r.stderr)
                res to used
            }
            "shell" -> {
                val argsJson = step.optJSONArray("args")
                if (argsJson == null || argsJson.length() == 0) {
                    res.put("ok", false).put("error", "shell step needs args")
                    return res to conn
                }
                val args = (0 until argsJson.length()).map { argsJson.optString(it) }
                val binary = step.optBoolean("binary", false)
                val (r, used) = execOn(context, target, conn, args, binary, timeoutSec)
                res.put("ok", r.rc == 0).put("rc", r.rc)
                if (r.stderr.isNotEmpty()) res.put("stderr", r.stderr)
                if (binary) {
                    res.put(
                        "stdout_b64",
                        Base64.encodeToString(r.stdout, Base64.NO_WRAP)
                    )
                } else {
                    val text = String(r.stdout, Charsets.UTF_8)
                    if (text.length > MAX_TEXT_OUT) {
                        res.put("stdout", text.substring(0, MAX_TEXT_OUT))
                            .put("truncated", true)
                    } else {
                        res.put("stdout", text)
                    }
                }
                res to used
            }
            "shot" -> {
                val (r, used) = execOn(
                    context, target, conn,
                    listOf("exec-out", "screencap", "-p"), true, timeoutSec
                )
                res.put("ok", r.rc == 0 && r.stdout.isNotEmpty()).put("rc", r.rc)
                if (r.stderr.isNotEmpty()) res.put("stderr", r.stderr)
                res.put(
                    "stdout_b64",
                    Base64.encodeToString(r.stdout, Base64.NO_WRAP)
                )
                res to used
            }
            "wait" -> {
                val ms = step.optLong("ms", 0).coerceIn(0, MAX_WAIT_MS)
                try {
                    Thread.sleep(ms)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                res.put("ok", true) to conn
            }
            "wake" -> {
                val (ok, info) = Connections.wakeTv(context)
                res.put("ok", ok)
                if (ok) res.put("woke_via", info) else res.put("error", info)
                res to conn
            }
            "cast" -> {
                // A Cast command as a batch step: the step body IS the
                // cast body (action plus its fields), and the cast
                // result fields merge into the step result. No device
                // connection is consumed; Cast talks to the TV's
                // receiver over the LAN.
                val r = CastClient.execute(context, step)
                val keys = r.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    res.put(k, r.get(k))
                }
                res to conn
            }
            else -> res.put("ok", false)
                .put("error", "unknown step: $kind") to conn
        }
    }

    /**
     * Connections.exec with the same stale-connection recovery the single
     * command handlers use: if the connection died, re-resolve once and
     * retry, and hand back the connection that actually ran.
     */
    private fun execOn(
        context: Context,
        target: String,
        conn: DeviceConnection,
        args: List<String>,
        binary: Boolean,
        timeoutSec: Int
    ): Pair<Connections.ExecResult, DeviceConnection> {
        var result = Connections.exec(conn, args, binary, timeoutSec)
        var used = conn
        if (result.rc == -1 && !Connections.isUp(conn)) {
            val re = Connections.resolve(context, target)
            if (re != null) {
                used = re.first
                result = Connections.exec(used, args, binary, timeoutSec)
            }
        }
        return result to used
    }
}
