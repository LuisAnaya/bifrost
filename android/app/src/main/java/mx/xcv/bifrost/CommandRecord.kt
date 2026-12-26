package mx.xcv.bifrost

import org.json.JSONObject

/** One local snapshot of a command's lifecycle and bounded data. */
data class CommandRecord(
    val id: String,
    val kind: String? = null,
    val lane: String? = null,
    val source: String? = null,
    val status: String? = null,
    val created_at_ms: Long? = null,
    val offered_at_ms: Long? = null,
    val claimed_at_ms: Long? = null,
    val decrypted_at_ms: Long? = null,
    val started_at_ms: Long? = null,
    val finished_at_ms: Long? = null,
    val returned_at_ms: Long? = null,
    val spans_ms: JSONObject? = null,
    val payload: JSONObject? = null,
    val result: JSONObject? = null,
    val ok: Boolean? = null,
    val budget_exceeded: Boolean = false,
    val error: String? = null,
    val payload_truncated: Boolean = false,
    val result_truncated: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .putNullable("kind", kind)
        .putNullable("lane", lane)
        .putNullable("source", source)
        .putNullable("status", status)
        .putNullable("created_at_ms", created_at_ms)
        .putNullable("offered_at_ms", offered_at_ms)
        .putNullable("claimed_at_ms", claimed_at_ms)
        .putNullable("decrypted_at_ms", decrypted_at_ms)
        .putNullable("started_at_ms", started_at_ms)
        .putNullable("finished_at_ms", finished_at_ms)
        .putNullable("returned_at_ms", returned_at_ms)
        .putNullable("spans_ms", spans_ms)
        .putNullable("payload", payload)
        .putNullable("result", result)
        .putNullable("ok", ok)
        .put("budget_exceeded", budget_exceeded)
        .putNullable("error", error)
        .put("truncated", JSONObject()
            .put("payload", payload_truncated)
            .put("result", result_truncated))

    companion object {
        fun fromJson(json: JSONObject): CommandRecord = CommandRecord(
            id = json.optString("id", ""),
            kind = json.optNullableString("kind"),
            lane = json.optNullableString("lane"),
            source = json.optNullableString("source"),
            status = json.optNullableString("status"),
            created_at_ms = json.optNullableLong("created_at_ms"),
            offered_at_ms = json.optNullableLong("offered_at_ms"),
            claimed_at_ms = json.optNullableLong("claimed_at_ms"),
            decrypted_at_ms = json.optNullableLong("decrypted_at_ms"),
            started_at_ms = json.optNullableLong("started_at_ms"),
            finished_at_ms = json.optNullableLong("finished_at_ms"),
            returned_at_ms = json.optNullableLong("returned_at_ms"),
            spans_ms = json.optJSONObject("spans_ms"),
            payload = json.optJSONObject("payload"),
            result = json.optJSONObject("result"),
            ok = json.optNullableBoolean("ok"),
            budget_exceeded = json.optBoolean("budget_exceeded", false),
            error = json.optNullableString("error"),
            payload_truncated = json.optJSONObject("truncated")
                ?.optBoolean("payload", false) ?: false,
            result_truncated = json.optJSONObject("truncated")
                ?.optBoolean("result", false) ?: false
        )
    }
}

private fun JSONObject.putNullable(key: String, value: Any?): JSONObject =
    put(key, value ?: JSONObject.NULL)

private fun JSONObject.optNullableString(key: String): String? =
    if (isNull(key)) null else optString(key, null)

private fun JSONObject.optNullableLong(key: String): Long? =
    if (isNull(key) || !has(key)) null else optLong(key)

private fun JSONObject.optNullableBoolean(key: String): Boolean? =
    if (isNull(key) || !has(key)) null else optBoolean(key)

/** Produces a redacted JSON copy suitable for the local record store. */
object Sanitizer {
    data class Metadata(val truncated: Boolean, val originalBytes: Int?)
    data class Result(val value: JSONObject, val metadata: Metadata)

    private const val MAX_DEPTH = 12
    private const val MAX_STRING = 4096
    private const val BINARY_MARKER = "[binary omitted; %d bytes]"
    private val secretParts = listOf(
        "token", "secret", "password", "passwd", "authorization", "cookie",
        "session", "api_key", "apikey", "private_key", "credential"
    )

    fun sanitize(input: JSONObject, byteCap: Int): Result {
        val cap = byteCap.coerceAtLeast(2)
        val clean = walkObject(input, 0)
        val originalBytes = clean.toString().toByteArray(Charsets.UTF_8).size
        if (originalBytes <= cap) return Result(clean, Metadata(false, null))

        // Keep small top-level fields first; an omitted object remains valid JSON.
        val bounded = JSONObject()
        val keys = clean.keys().asSequence().toList()
        for (key in keys) {
            val value = clean.opt(key)
            val candidate = JSONObject(bounded.toString()).put(key, value)
            if (candidate.toString().toByteArray(Charsets.UTF_8).size <= cap) {
                bounded.put(key, value)
            } else {
                val marker = "[omitted; original_bytes=$originalBytes]"
                bounded.put(key, marker)
            }
        }
        // Even unusually small caps get a valid, compact object.
        while (bounded.toString().toByteArray(Charsets.UTF_8).size > cap && bounded.length() > 0) {
            val last = bounded.keys().asSequence().last()
            bounded.remove(last)
        }
        return Result(bounded, Metadata(true, originalBytes))
    }

    private fun walkObject(input: JSONObject, depth: Int): JSONObject {
        val out = JSONObject()
        val keys = input.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = input.opt(key)
            out.put(key, if (isSecret(key)) "[redacted]" else walkValue(key, value, depth + 1))
        }
        return out
    }

    private fun walkValue(key: String, value: Any?, depth: Int): Any? {
        if (value == null || value === JSONObject.NULL) return JSONObject.NULL
        if (depth > MAX_DEPTH) return "[omitted; maximum depth]"
        if (key.endsWith("_b64", ignoreCase = true) && value is String) {
            return binaryMarker(value)
        }
        return when (value) {
            is JSONObject -> walkObject(value, depth)
            is org.json.JSONArray -> {
                val out = org.json.JSONArray()
                for (i in 0 until value.length()) {
                    val item = value.opt(i)
                    out.put(if (item is JSONObject) walkObject(item, depth + 1)
                        else walkValue("", item, depth + 1))
                }
                out
            }
            is String -> {
                if (value.length > 512 && isBase64(value)) binaryMarker(value)
                else if (value.length > MAX_STRING) value.take(MAX_STRING) + "…[truncated]"
                else value
            }
            else -> value
        }
    }

    private fun isSecret(key: String): Boolean {
        val lower = key.lowercase()
        return lower == "key" || lower == "enc" || secretParts.any { lower.contains(it) }
    }

    private fun isBase64(value: String): Boolean {
        val compact = value.filterNot { it.isWhitespace() }
        if (compact.isEmpty()) return false
        val shaped = compact.count { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '/' || it == '=' }
        return shaped.toDouble() / compact.length >= 0.95
    }

    private fun binaryMarker(value: String): String {
        val length = value.count { !it.isWhitespace() }
        return BINARY_MARKER.format((length * 3L / 4L).coerceAtLeast(0L))
    }
}
