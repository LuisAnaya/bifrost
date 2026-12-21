package mx.xcv.bifrost

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * Agent-first layer 3: the typed action registry. Above the raw shell,
 * every capability of every managed device is declared once, with typed
 * parameters, and invoked through a single validated entry point (the
 * `act` command). describe (registry api 2) publishes these declarations,
 * so an agent learns names, parameters and allowed values from the bridge
 * itself. Calls that fail validation never reach a device, and every
 * failure is a structured error with a stable code instead of free text.
 *
 * The Cast and camera actions wrap the existing clients under cast.* and
 * camera.* names, translating the parameter body one to one, so the typed
 * surface and the raw commands cannot drift apart. The camera's configure
 * action is deliberately not typed: pairing carries a password and stays
 * a UI flow.
 */
object Actions {

    class Param(
        val name: String,
        val type: String, // string | int | number | bool | enum
        val required: Boolean = false,
        val values: List<String>? = null,
        val description: String = ""
    ) {
        fun toJson(): JSONObject {
            val o = JSONObject()
                .put("name", name)
                .put("type", type)
                .put("required", required)
            if (values != null) o.put("values", JSONArray(values))
            if (description.isNotEmpty()) o.put("description", description)
            return o
        }
    }

    class Def(
        val name: String,
        val device: String, // tv | phone | camera
        val params: List<Param>,
        val destructive: Boolean = false,
        val run: (Context, JSONObject) -> JSONObject
    ) {
        fun toJson(): JSONObject {
            val arr = JSONArray()
            for (p in params) arr.put(p.toJson())
            return JSONObject().put("name", name).put("params", arr)
        }
    }

    private val DEVICES = listOf("tv", "phone", "camera")

    fun fail(code: String, message: String, param: String? = null): JSONObject {
        val e = JSONObject().put("code", code).put("message", message)
        if (param != null) e.put("param", param)
        return JSONObject().put("ok", false).put("error", e)
    }

    fun ok(result: JSONObject): JSONObject =
        JSONObject().put("ok", true).put("result", result)

    /** Rewrap an existing client's {ok, ...} answer into the act shape. */
    private fun wrapClient(inner: JSONObject): JSONObject {
        if (inner.optBoolean("ok")) {
            val result = JSONObject()
            val keys = inner.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (k != "ok") result.put(k, inner.get(k))
            }
            return ok(result)
        }
        return fail(
            "exec_failed",
            inner.optString("error", "the action failed")
        )
    }

    fun execute(context: Context, body: JSONObject): JSONObject {
        val device = body.optString("device", "")
        if (device !in DEVICES) {
            return fail(
                "unknown_device",
                "device must be one of: ${DEVICES.joinToString(", ")}"
            )
        }
        val action = body.optString("action", "")
        val def = ALL.firstOrNull { it.device == device && it.name == action }
            ?: return fail(
                "unknown_action",
                "no action '$action' on device '$device'; see describe"
            )
        val params = body.optJSONObject("params") ?: JSONObject()
        validate(def, params)?.let { return it }
        // Layer 7: destructive actions pass the approval gate before
        // anything runs; a denial or a timeout is a structured error.
        if (def.destructive &&
            !ApprovalGate.await(context, "$action on $device")
        ) {
            return fail(
                "approval_denied",
                "the phone's user did not approve '$action' on '$device'"
            )
        }
        val resp = try {
            def.run(context, params)
        } catch (e: Exception) {
            fail("internal", e.message ?: "internal error")
        }
        if (resp.optBoolean("ok")) {
            resp.put("action", action).put("device", device)
        }
        return resp
    }

    private fun validate(def: Def, params: JSONObject): JSONObject? {
        for (p in def.params) {
            if (!params.has(p.name) || params.isNull(p.name)) {
                if (p.required) {
                    return fail(
                        "missing_param",
                        "action '${def.name}' needs param '${p.name}'",
                        p.name
                    )
                }
                continue
            }
            val v = params.get(p.name)
            val valid = when (p.type) {
                "string" -> v is String
                "int" -> v is Int || v is Long ||
                    (v is Double && v == Math.floor(v))
                "number" -> v is Number
                "bool" -> v is Boolean
                "enum" -> v is String && p.values?.contains(v) == true
                else -> true
            }
            if (!valid) {
                val want = if (p.type == "enum") {
                    "one of: ${p.values?.joinToString(", ")}"
                } else {
                    "a ${p.type}"
                }
                return fail(
                    "invalid_param",
                    "param '${p.name}' must be $want",
                    p.name
                )
            }
        }
        return null
    }

    fun forDevice(device: String): List<Def> = ALL.filter { it.device == device }

    // ------------------------------------------------------------------
    // ADB-backed input actions (tv and phone share the implementation).
    // ------------------------------------------------------------------

    private val KEY_CODES = mapOf(
        "HOME" to 3, "BACK" to 4, "UP" to 19, "DOWN" to 20,
        "LEFT" to 21, "RIGHT" to 22, "CENTER" to 23, "VOLUME_UP" to 24,
        "VOLUME_DOWN" to 25, "POWER" to 26, "DEL" to 67, "ENTER" to 66,
        "TAB" to 61, "MENU" to 82, "SEARCH" to 84, "PLAY_PAUSE" to 85,
        "NEXT" to 87, "PREVIOUS" to 88, "MUTE" to 164,
        "CHANNEL_UP" to 166, "CHANNEL_DOWN" to 167, "WAKEUP" to 224,
        "SLEEP" to 223
    )

    private fun targetOf(device: String): String =
        if (device == "phone") "PHONE" else "AUTO"

    private fun shell(
        context: Context, device: String, command: String,
        timeoutSec: Int = 60
    ): JSONObject {
        val resolved = Connections.resolve(context, targetOf(device))
            ?: return fail(
                "device_unavailable",
                "device '$device' is not connected"
            )
        val result = Connections.exec(
            resolved.first, listOf("shell", command), false, timeoutSec
        )
        if (result.rc != 0) {
            val msg = result.stderr.ifBlank {
                "command failed (rc ${result.rc})"
            }
            return fail("exec_failed", msg)
        }
        // The connection layer appends an rc marker line to shell output;
        // it is plumbing, not command output, so it never reaches the
        // typed result.
        val cleaned = String(result.stdout, Charsets.UTF_8)
            .replace(Regex("\\n?__BIFROST_RC_\\d+\\s*$"), "")
            .trim()
        return ok(JSONObject().put("stdout", cleaned))
    }

    private fun isSafeToken(s: String): Boolean =
        s.matches(Regex("[A-Za-z0-9_.\\-]+"))

    private fun adbDefs(device: String): List<Def> {
        val defs = mutableListOf<Def>()
        defs += Def(
            "key", device,
            listOf(
                Param(
                    "key", "enum", values = KEY_CODES.keys.toList(),
                    description = "key name; or pass code instead"
                ),
                Param(
                    "code", "int",
                    description = "raw Android keycode; or pass key instead"
                )
            )
        ) { ctx, params ->
            val code = if (params.has("code")) {
                params.optInt("code")
            } else {
                val name = params.optString("key", "").uppercase()
                KEY_CODES[name]
                    ?: return@Def fail(
                        "missing_param",
                        "action 'key' needs param 'key' (a name) or 'code'",
                        "key"
                    )
            }
            // CONTROL tier (hybrid transport design): TV keys
            // route through the seam in Connections, which
            // prefers the remote transport and falls back to
            // the debug link; other devices keep the shell.
            if (device == "tv" && Connections.tvKey(ctx, code)) {
                ok(JSONObject().put("stdout", ""))
            } else {
                shell(ctx, device, "input keyevent $code")
            }
        }
        defs += Def(
            "tap", device,
            listOf(Param("x", "int", required = true),
                Param("y", "int", required = true))
        ) { ctx, params ->
            shell(ctx, device, "input tap ${params.getInt("x")} ${params.getInt("y")}")
        }
        defs += Def(
            "swipe", device,
            listOf(
                Param("x1", "int", required = true),
                Param("y1", "int", required = true),
                Param("x2", "int", required = true),
                Param("y2", "int", required = true),
                Param("duration_ms", "int")
            )
        ) { ctx, params ->
            val d = params.optInt("duration_ms", 300)
            shell(
                ctx, device,
                "input swipe ${params.getInt("x1")} ${params.getInt("y1")} " +
                    "${params.getInt("x2")} ${params.getInt("y2")} $d"
            )
        }
        defs += Def(
            "text", device,
            listOf(Param("text", "string", required = true))
        ) { ctx, params ->
            val quoted = "'" + params.getString("text")
                .replace("'", "'\\''") + "'"
            shell(ctx, device, "input text $quoted")
        }
        defs += Def(
            "launch", device,
            listOf(
                Param("package", "string", required = true),
                Param(
                    "category", "enum",
                    values = listOf("launcher", "leanback")
                )
            )
        ) { ctx, params ->
            val pkg = params.getString("package")
            if (!isSafeToken(pkg)) {
                return@Def fail("invalid_param", "invalid package name", "package")
            }
            val cat = when (params.optString("category", "")) {
                "launcher" -> "android.intent.category.LAUNCHER"
                "leanback" -> "android.intent.category.LEANBACK_LAUNCHER"
                else -> if (device == "tv") {
                    "android.intent.category.LEANBACK_LAUNCHER"
                } else {
                    "android.intent.category.LAUNCHER"
                }
            }
            shell(ctx, device, "monkey -p $pkg -c $cat 1")
        }
        defs += Def(
            "app_stop", device,
            listOf(Param("package", "string", required = true)),
            destructive = true
        ) { ctx, params ->
            val pkg = params.getString("package")
            if (!isSafeToken(pkg)) {
                return@Def fail("invalid_param", "invalid package name", "package")
            }
            shell(ctx, device, "am force-stop $pkg")
        }
        defs += Def("screenshot", device, emptyList()) { ctx, _ ->
            val resolved = Connections.resolve(ctx, targetOf(device))
                ?: return@Def fail(
                    "device_unavailable",
                    "device '$device' is not connected"
                )
            val result = Connections.exec(
                resolved.first, listOf("exec-out", "screencap", "-p"),
                true, 60
            )
            if (result.rc != 0 || result.stdout.isEmpty()) {
                return@Def fail(
                    "exec_failed",
                    "screencap failed (protected surface or device busy)"
                )
            }
            ok(
                JSONObject()
                    .put(
                        "stdout_b64",
                        Base64.encodeToString(result.stdout, Base64.NO_WRAP)
                    )
                    .put("stdout_format", "png")
            )
        }
        defs += Def(
            "ui_tree", device,
            listOf(
                Param(
                    "mode", "enum",
                    values = listOf("tree", "interactive")
                ),
                Param("max_nodes", "int")
            )
        ) { ctx, params ->
            UiTree.actResult(
                ctx, device,
                params.optString("mode", "interactive"),
                params.optInt("max_nodes", 400)
            )
        }
        defs += Def(
            "ui_tap", device,
            listOf(
                Param("text", "string"),
                Param("desc", "string"),
                Param("id", "string"),
                Param("index", "int")
            )
        ) { ctx, params ->
            UiTree.tapResult(ctx, device, params)
        }
        if (device == "tv") {
            // Layer 8: a pragmatic HDMI-CEC surface. Android TV does
            // not expose CEC frames to apps; what exists is the
            // platform state (dumpsys hdmi_control) and the wake /
            // sleep key paths that CEC one-touch play and standby
            // ride on, which is what these three actions wrap.
            defs += Def("cec.info", device, emptyList()) { ctx, _ ->
                val r = shell(ctx, device, "dumpsys hdmi_control")
                if (!r.optBoolean("ok")) {
                    r
                } else {
                    val raw = r.getJSONObject("result")
                        .optString("stdout")
                    val lines = raw.lines()
                        .map { it.trim() }
                        .filter {
                            it.contains("CEC", ignoreCase = true) ||
                                it.contains("version", true) ||
                                it.contains("address", true) ||
                                it.contains("enabled", true)
                        }
                        .take(30)
                    ok(
                        JSONObject()
                            .put("summary", lines.joinToString("\n"))
                            .put(
                                "available",
                                raw.contains("hdmi", ignoreCase = true)
                            )
                    )
                }
            }
            defs += Def("cec.on", device, emptyList()) { ctx, _ ->
                if (Connections.tvKey(ctx, 224)) {
                    ok(JSONObject().put("stdout", ""))
                } else {
                    shell(ctx, device, "input keyevent 224")
                }
            }
            defs += Def("cec.off", device, emptyList()) { ctx, _ ->
                if (Connections.tvKey(ctx, 223)) {
                    ok(JSONObject().put("stdout", ""))
                } else {
                    shell(ctx, device, "input keyevent 223")
                }
            }
        }
        return defs
    }

    // ------------------------------------------------------------------
    // Cast actions: thin typed wrappers over CastClient.
    // ------------------------------------------------------------------

    private fun castDef(
        action: String, params: List<Param>, copy: List<String>
    ): Def = Def("cast.$action", "tv", params) { ctx, p ->
        val body = JSONObject().put("action", action)
        for (k in copy) if (p.has(k)) body.put(k, p.get(k))
        wrapClient(CastClient.execute(ctx, body))
    }

    private fun castDefs(): List<Def> = listOf(
        castDef("volume_set",
            listOf(Param("level", "number", required = true)),
            listOf("level")),
        castDef("volume_get", emptyList(), emptyList()),
        castDef("status", emptyList(), emptyList()),
        castDef("media_status", emptyList(), emptyList()),
        castDef("launch",
            listOf(Param("app_id", "string", required = true)),
            listOf("app_id")),
        castDef("load",
            listOf(
                Param("content_id", "string", required = true),
                Param("content_type", "string")
            ),
            listOf("content_id", "content_type")),
        castDef("youtube",
            listOf(Param("video_id", "string", required = true)),
            listOf("video_id")),
        castDef("play", emptyList(), emptyList()),
        castDef("pause", emptyList(), emptyList()),
        castDef("stop", emptyList(), emptyList()),
        castDef("seek",
            listOf(Param("position_s", "number", required = true)),
            listOf("position_s"))
    )

    // ------------------------------------------------------------------
    // Camera actions: thin typed wrappers over CameraClient.
    // ------------------------------------------------------------------

    private fun camDef(
        action: String, params: List<Param> = emptyList(),
        copy: List<String> = emptyList(), destructive: Boolean = false
    ): Def = Def("camera.$action", "camera", params, destructive) { ctx, p ->
        val body = JSONObject().put("action", action)
        for (k in copy) if (p.has(k)) body.put(k, p.get(k))
        wrapClient(CameraClient.execute(ctx, body))
    }

    private fun camDefs(): List<Def> = listOf(
        camDef("info"),
        camDef("profiles"),
        camDef("snapshot"),
        camDef("stream_url"),
        camDef("live_url"),
        camDef("live_start",
            listOf(Param("target", "string")), listOf("target")),
        camDef("show_tv"),
        camDef("show_tv_stills"),
        camDef("stop_tv"),
        camDef("ptz_move",
            listOf(
                Param(
                    "direction", "enum", required = true,
                    values = listOf(
                        "left", "right", "up", "down",
                        "zoom_in", "zoom_out"
                    )
                ),
                Param("speed", "number"),
                Param("seconds", "number")
            ),
            listOf("direction", "speed", "seconds")),
        camDef("ptz_stop"),
        camDef("presets"),
        camDef("goto_preset",
            listOf(Param("preset", "string", required = true)),
            listOf("preset")),
        camDef("imaging_get"),
        camDef("imaging_set",
            listOf(
                Param("brightness", "number"),
                Param("saturation", "number"),
                Param("contrast", "number"),
                Param("sharpness", "number")
            ),
            listOf("brightness", "saturation", "contrast", "sharpness")),
        camDef("device_time"),
        camDef("device_reboot", destructive = true),
        camDef("events_start"),
        camDef("events_stop"),
        camDef("events_status"),
        camDef("events_topics")
    )

    private val ALL: List<Def> by lazy {
        adbDefs("tv") + adbDefs("phone") + castDefs() + camDefs()
    }
}
