package mx.xcv.bifrost

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Agent-first layer 7: the on-device audit log. Every command the
 * bridge executes, on either transport and including scheduled and
 * watcher executions, is appended here as one JSON line: timestamp,
 * transport, a short command label and the outcome. The log lives in
 * the app's private storage, keeps the newest 500 entries, and is
 * readable and clearable through the `audit` command. Recording never
 * breaks a command: any failure here is swallowed.
 */
object Audit {

    private const val MAX_ENTRIES = 500
    private const val TRIM_BYTES = 96_000L
    private val lock = Any()

    private fun file(context: Context): File =
        File(context.filesDir, "audit.jsonl")

    fun clear(context: Context) {
        try {
            synchronized(lock) {
                file(context).delete()
            }
        } catch (e: Exception) {
            // Clearing the audit log must never break the caller.
        }
    }

    fun record(
        context: Context, transport: String, label: String, ok: Boolean
    ) {
        try {
            synchronized(lock) {
                val f = file(context)
                val entry = JSONObject()
                    .put("at", System.currentTimeMillis())
                    .put("transport", transport)
                    .put("label", label)
                    .put("ok", ok)
                f.appendText(entry.toString() + "\n")
                if (f.length() > TRIM_BYTES) {
                    val lines = f.readLines().filter { it.isNotBlank() }
                    f.writeText(
                        lines.takeLast(MAX_ENTRIES)
                            .joinToString("\n") + "\n"
                    )
                }
            }
        } catch (e: Exception) {
            // The audit log must never break the command it records.
        }
    }

    fun count(context: Context): Int = try {
        val f = file(context)
        if (f.exists()) f.readLines().count { it.isNotBlank() } else 0
    } catch (e: Exception) {
        0
    }

    fun list(context: Context, limit: Int): JSONObject {
        val entries = JSONArray()
        var total = 0
        try {
            val f = file(context)
            val lines = if (f.exists()) {
                f.readLines().filter { it.isNotBlank() }
            } else {
                emptyList()
            }
            total = lines.size
            for (line in lines.takeLast(limit.coerceIn(1, MAX_ENTRIES))) {
                try {
                    entries.put(JSONObject(line))
                } catch (e: Exception) {
                    // Skip a corrupt line rather than fail the read.
                }
            }
        } catch (e: Exception) {
            // Answer with what we have.
        }
        return JSONObject()
            .put("ok", true)
            .put("entries", entries)
            .put("count", total)
    }

    fun command(context: Context, body: JSONObject): JSONObject {
        return when (body.optString("action")) {
            "list" -> list(context, body.optInt("limit", 50))
            "clear" -> {
                clear(context)
                JSONObject().put("ok", true)
            }
            else -> Actions.fail(
                "unknown_action", "audit action must be list or clear"
            )
        }
    }
}
