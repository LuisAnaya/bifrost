package mx.xcv.bifrost

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Layer 9 diagnostic profiles: the scripts the on-device diagnostic
 * runs over a serial link. A profile is DATA, not code: a JSON file
 * with a schema version, an id, a detection probe and a list of
 * steps (command, decoder, timeout). Bundled profiles live in
 * assets/profiles/; profiles delivered later (by the agent over the
 * relay, or created by the user) are stored in filesDir/profiles/
 * in the same format and override bundled ones by id, so new
 * scripts never need an app update. The engine below is generic;
 * everything device-specific lives in the profile and in the named
 * decoders (text, pidmap, vin, dtc).
 */
object LinkProfiles {

    private const val SCHEMA = 1

    fun all(context: Context): List<JSONObject> {
        val byId = LinkedHashMap<String, JSONObject>()
        try {
            val names = context.assets.list("profiles") ?: emptyArray()
            for (n in names) {
                if (!n.endsWith(".json")) continue
                val text = context.assets.open("profiles/$n")
                    .bufferedReader().readText()
                val p = parse(text) ?: continue
                byId[p.optString("id")] = p
            }
        } catch (e: Exception) {
            // No bundled profiles: stored ones may still exist.
        }
        try {
            val dir = File(context.filesDir, "profiles")
            dir.listFiles()?.forEach { f ->
                if (f.extension == "json") {
                    val p = parse(f.readText()) ?: return@forEach
                    byId[p.optString("id")] = p
                }
            }
        } catch (e: Exception) {
            // Stored profiles are an enhancement, never a blocker.
        }
        return byId.values.toList()
    }

    fun summaries(context: Context): JSONArray {
        val out = JSONArray()
        for (p in all(context)) {
            out.put(
                JSONObject()
                    .put("id", p.optString("id"))
                    .put("version", p.optInt("version"))
                    .put("name", p.optString("name"))
            )
        }
        return out
    }

    fun store(context: Context, profile: JSONObject): Boolean {
        if (parse(profile.toString()) == null) return false
        return try {
            val dir = File(context.filesDir, "profiles")
            dir.mkdirs()
            File(dir, profile.optString("id") + ".json")
                .writeText(profile.toString())
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun parse(text: String): JSONObject? = try {
        val p = JSONObject(text)
        if (p.optInt("schema", -1) != SCHEMA) null
        else if (p.optString("id").isBlank()) null
        else if (p.optJSONArray("steps") == null) null
        else p
    } catch (e: Exception) {
        null
    }
}

/**
 * The diagnostic engine: opens the link session if needed, picks a
 * profile (probing each profile's detect rule in order, falling
 * back to the first), runs its steps over the Layer 9 session API,
 * decodes each reply, and emits the structured report as a
 * link.diagnostic event, so it reaches the agent through the outbox
 * whenever delivery works again. Transport-agnostic by
 * construction: the same profile runs over Wi-Fi TCP and classic
 * Bluetooth because both are just sessions underneath.
 */
object LinkDiagnostic {

    fun diagnose(
        context: Context,
        targetId: String,
        emit: (String, Int) -> Unit
    ): JSONObject {
        fun log(msg: String, tone: Int) {
            DeviceLog.add("link:$targetId", msg, tone)
            emit(msg, tone)
        }
        val report = JSONObject().put("target_id", targetId)
        val target = Connections.linkTarget(context, targetId) ?: run {
            log("The paired link is gone.", 2)
            return report.put("ok", false)
        }
        report.put("target", target.optString("name"))
            .put("transport", target.optString("transport"))
        val profiles = LinkProfiles.all(context)
        if (profiles.isEmpty()) {
            log("No diagnostic profiles installed.", 2)
            return report.put("ok", false)
        }
        val wasOpen = StreamLinks.isOpen(targetId)
        if (!wasOpen) {
            log("Opening the link\u2026", 0)
            val r = StreamLinks.command(
                context,
                JSONObject().put("action", "open").put("target", targetId)
            )
            if (!r.optBoolean("ok")) {
                log("Open failed: ${errorOf(r)}", 2)
                return report.put("ok", false)
            }
            log("Link open.", 1)
        }
        try {
            var chosen: JSONObject? = null
            for (p in profiles) {
                val detect = p.optJSONObject("detect")
                if (detect == null) {
                    if (chosen == null) chosen = p
                    continue
                }
                val cmd = detect.optString("command")
                val needle = detect.optString("contains")
                if (cmd.isBlank() || needle.isBlank()) {
                    if (chosen == null) chosen = p
                    continue
                }
                val reply = send(context, targetId, cmd, 6_000)
                if (reply != null &&
                    reply.contains(needle, ignoreCase = true)
                ) {
                    chosen = p
                    break
                }
                if (chosen == null) chosen = p
            }
            val profile = chosen ?: profiles.first()
            report.put("profile", profile.optString("id"))
            log("Profile: ${profile.optString("name")}", 0)
            val steps = profile.optJSONArray("steps") ?: JSONArray()
            val results = JSONArray()
            for (k in 0 until steps.length()) {
                val step = steps.optJSONObject(k) ?: continue
                val cmd = step.optString("command")
                if (cmd.isBlank()) continue
                val label = step.optString("label").ifBlank { cmd }
                log("> $cmd", 0)
                val raw = send(
                    context, targetId, cmd,
                    step.optLong("timeout_ms", 8_000)
                )
                val res = JSONObject()
                    .put("id", step.optString("id"))
                    .put("command", cmd)
                if (raw == null) {
                    log("$label: no reply", 2)
                    res.put("ok", false)
                    results.put(res)
                    continue
                }
                when (step.optString("decoder")) {
                    "vin" -> {
                        val vin = decodeVin(raw)
                        if (vin != null) {
                            report.put("vin", vin)
                            log("VIN: $vin", 1)
                            res.put("ok", true).put("value", vin)
                        } else {
                            log("VIN: could not be read", 3)
                            log(
                                "Reply: " +
                                    raw.replace('\n', ' ').take(120), 3
                            )
                            res.put("ok", false).put("raw", raw.take(240))
                        }
                    }
                    "dtc" -> {
                        if (raw.contains("NO DATA", ignoreCase = true)) {
                            log("Fault codes: the vehicle did not answer", 3)
                            res.put("ok", false)
                        } else {
                            val codes = decodeDtc(raw)
                            if (codes == null) {
                                log("Fault codes: unreadable reply", 2)
                                res.put("ok", false).put("raw", raw.take(240))
                            } else {
                                val arr = JSONArray()
                                codes.forEach { arr.put(it) }
                                report.put("dtc", arr)
                                if (codes.isEmpty()) {
                                    log("Fault codes: none stored", 1)
                                } else {
                                    log(
                                        "Fault codes: " +
                                            codes.joinToString(", "), 3
                                    )
                                }
                                res.put("ok", true).put("value", arr)
                            }
                        }
                    }
                    "pidmap" -> {
                        val pids = decodePidmap(raw)
                        if (pids != null) {
                            val arr = JSONArray()
                            pids.forEach { arr.put(it) }
                            report.put("supported_pids", arr)
                            log(
                                "Supported PIDs: ${pids.size} (" +
                                    pids.joinToString(" ") {
                                        "%02X".format(it)
                                    } + ")", 1
                            )
                            res.put("ok", true).put("value", arr)
                        } else {
                            log("Supported PIDs: unreadable reply", 3)
                            res.put("ok", false).put("raw", raw.take(240))
                        }
                    }
                    else -> {
                        val text = cleanText(raw)
                        log("$label: $text", 1)
                        res.put("ok", true).put("value", text)
                        if (step.optString("id") == "version") {
                            report.put("adapter", text)
                        }
                    }
                }
                results.put(res)
                val settle = step.optLong("settle_ms", 0)
                if (settle > 0) Thread.sleep(settle)
            }
            report.put("steps", results).put("ok", true)
        } finally {
            if (!wasOpen) {
                StreamLinks.command(
                    context,
                    JSONObject().put("action", "close")
                        .put("target", targetId)
                )
                log("Link closed.", 0)
            }
        }
        report.put("finished_at", System.currentTimeMillis())
        EventOutbox.emit(
            context, "link.diagnostic",
            device = "link:$targetId", data = report
        )
        return report
    }

    private fun errorOf(r: JSONObject): String =
        r.optJSONObject("error")?.optString("message")
            ?: r.optString("error").ifBlank { "unknown error" }

    private fun send(
        context: Context,
        targetId: String,
        command: String,
        timeoutMs: Long
    ): String? {
        val r = StreamLinks.command(
            context,
            JSONObject()
                .put("action", "send")
                .put("target", targetId)
                .put("data", command + "\r")
                .put("timeout_ms", timeoutMs)
        )
        if (!r.optBoolean("ok")) return null
        return r.optString("response")
    }

    private fun cleanText(raw: String): String =
        raw.replace('\r', '\n').split('\n')
            .map { it.trim().trim('>').trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" ")
            .take(120)

    /**
     * Byte extraction for the hex decoders: line by line, dropping
     * banners and status words (a line only counts when it is
     * entirely hex pairs, optionally behind a frame index like
     * "0:"), so echoed commands and SEARCHING notices never reach
     * the byte stream.
     */
    private fun hexBytes(raw: String): List<Int> {
        val out = ArrayList<Int>()
        for (line in raw.replace('\r', '\n').split('\n')) {
            var t = line.trim().trim('>').trim()
            if (t.isEmpty()) continue
            if (t.uppercase().startsWith("SEARCHING")) continue
            val colon = t.indexOf(':')
            if (colon in 1..2 &&
                t.substring(0, colon).all { it.isDigit() }
            ) {
                t = t.substring(colon + 1).trim()
            }
            if (t.isEmpty() || !t.all {
                    it in '0'..'9' || it in 'a'..'f' ||
                        it in 'A'..'F' || it == ' '
                }
            ) {
                continue
            }
            val clean = t.replace(" ", "")
            if (clean.isEmpty() || clean.length % 2 != 0) continue
            for (i in clean.indices step 2) {
                out.add(clean.substring(i, i + 2).toInt(16))
            }
        }
        return out
    }

    /** Mode 09 PID 02: frames of 49 02 <n> followed by ASCII bytes. */
    private fun decodeVin(raw: String): String? {
        val b = hexBytes(raw)
        val sb = StringBuilder()
        var seen = false
        var i = 0
        while (i < b.size) {
            if (i + 2 < b.size && b[i] == 0x49 && b[i + 1] == 0x02) {
                seen = true
                i += 3
                continue
            }
            val c = b[i]
            if (seen && c in 0x20..0x7E && sb.length < 17) {
                sb.append(c.toChar())
            }
            i++
        }
        val vin = sb.toString()
        if (seen && vin.length >= 11) return vin
        // Some adapters answer mode 09 with the VIN as plain text
        // instead of hex frames. The lookarounds keep a long hex
        // dump from matching by accident.
        val m = Regex(
            "(?<![A-Z0-9])[A-HJ-NPR-Z0-9]{17}(?![A-Z0-9])"
        ).find(raw.uppercase())
        return m?.value
    }

    /** Mode 03: 43 followed by two-byte codes, zero pairs are padding. */
    private fun decodeDtc(raw: String): List<String>? {
        val b = hexBytes(raw)
        val idx = b.indexOf(0x43)
        if (idx < 0) return null
        val out = ArrayList<String>()
        var i = idx + 1
        while (i + 1 <= b.lastIndex) {
            val hi = b[i]
            val lo = b[i + 1]
            if (hi != 0 || lo != 0) {
                val system = when (hi shr 6) {
                    0 -> 'P'
                    1 -> 'C'
                    2 -> 'B'
                    else -> 'U'
                }
                out.add(
                    "%c%d%X%X%X".format(
                        system, (hi shr 4) and 3, hi and 0xF,
                        (lo shr 4) and 0xF, lo and 0xF
                    )
                )
            }
            i += 2
        }
        return out
    }

    /** Mode 01 PID 00: 41 00 plus a four-byte support bitmask. */
    private fun decodePidmap(raw: String): List<Int>? {
        val b = hexBytes(raw)
        for (i in 0 until b.size - 1) {
            if (b[i] == 0x41 && b[i + 1] == 0x00) {
                if (i + 5 > b.lastIndex) return null
                val supported = ArrayList<Int>()
                for (bit in 0 until 32) {
                    val byte = b[i + 2 + bit / 8]
                    if (byte and (0x80 shr (bit % 8)) != 0) {
                        supported.add(bit + 1)
                    }
                }
                return supported
            }
        }
        return null
    }
}
