package mx.xcv.bifrost

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Agent-first layer 5: a real data plane. Files move between the
 * agent and a transfer folder on the phone through a chunked,
 * hash-verified protocol small enough to travel over the relay:
 * put_start opens a transfer, put_chunk appends ordered 24 KB raw
 * chunks (base64 on the wire), put_finish verifies the size and the
 * SHA-256 before the file lands under its final name; get_start and
 * get_chunk read one back; list and delete manage the folder.
 * Deleting is destructive and passes the layer-7 approval gate.
 */
object Transfers {

    private const val CHUNK = 24 * 1024
    private const val MAX_TRANSFER_BYTES = 256L * 1024 * 1024

    private class Put(val size: Long, val sha256: String) {
        var nextSeq: Int = 0
        var written: Long = 0
        var finishing: Boolean = false
    }

    private val puts = mutableMapOf<String, Put>()

    fun dir(context: Context): File {
        val base = context.getExternalFilesDir("transfers")
            ?: File(context.filesDir, "transfers")
        if (!base.exists()) base.mkdirs()
        return base
    }

    private fun validName(name: String): Boolean =
        name.isNotBlank() && name.length <= 120 &&
            !name.contains("/") && !name.contains("\\") &&
            !name.contains("..") && !name.startsWith(".") &&
            !name.endsWith(".part", ignoreCase = true) &&
            name.none { it.code < 0x20 || it.code == 0x7f }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun command(context: Context, body: JSONObject): JSONObject {
        val action = body.optString("action")
        val name = body.optString("name")
        if (action != "list" && !validName(name)) {
            return Actions.fail(
                "invalid_param", "a plain file name is required",
                "name"
            )
        }
        val folder = dir(context)
        val target = File(folder, name)
        val part = File(folder, "$name.part")
        val canonicalFolder = folder.canonicalFile
        if (target.canonicalFile.parentFile != canonicalFolder ||
            part.canonicalFile.parentFile != canonicalFolder
        ) {
            return Actions.fail("invalid_param", "file path escapes transfer folder")
        }
        return when (action) {
            "list" -> {
                val files = JSONArray()
                folder.listFiles()
                    ?.filter { it.isFile && !it.name.endsWith(".part") }
                    ?.sortedBy { it.name }
                    ?.forEach { f ->
                        files.put(
                            JSONObject()
                                .put("name", f.name)
                                .put("size", f.length())
                                .put("modified", f.lastModified())
                        )
                    }
                JSONObject().put("ok", true).put("files", files)
            }
            "put_start" -> {
                val size = body.optLong("size", -1)
                val sha = body.optString("sha256")
                if (size < 0 || size > MAX_TRANSFER_BYTES || sha.length != 64 ||
                    !sha.matches(Regex("^[0-9a-fA-F]{64}$"))
                ) {
                    return Actions.fail(
                        "invalid_param",
                        "put_start needs size and a SHA-256 hex digest"
                    )
                }
                synchronized(puts) {
                    if (puts[name]?.finishing == true) {
                        return Actions.fail("conflict", "transfer is being finalized")
                    }
                    part.delete()
                    puts[name] = Put(size, sha.lowercase())
                }
                JSONObject().put("ok", true).put("chunk", CHUNK)
            }
            "put_chunk" -> {
                val bytes = try {
                    Base64.decode(
                        body.optString("data_b64"), Base64.NO_WRAP
                    )
                } catch (e: Exception) {
                    return Actions.fail(
                        "invalid_param", "data_b64 is not base64"
                    )
                }
                if (bytes.size > CHUNK) {
                    return Actions.fail(
                        "invalid_param",
                        "chunk exceeds $CHUNK bytes"
                    )
                }
                synchronized(puts) {
                    val put = puts[name]
                        ?: return Actions.fail(
                            "not_found",
                            "no transfer in progress for $name; send put_start first"
                        )
                    if (put.finishing) {
                        return Actions.fail("conflict", "transfer is being finalized")
                    }
                    val seq = body.optInt("seq", -1)
                    if (seq != put.nextSeq) {
                        return Actions.fail(
                            "invalid_param",
                            "expected chunk seq ${put.nextSeq}, got $seq",
                            "seq"
                        )
                    }
                    if (put.written + bytes.size > put.size) {
                        return Actions.fail(
                            "invalid_param", "chunk exceeds declared transfer size"
                        )
                    }
                    FileOutputStream(part, true).use { it.write(bytes) }
                    put.nextSeq += 1
                    put.written += bytes.size
                    JSONObject().put("ok", true).put("received", put.written)
                }
            }
            "put_finish" -> {
                val put = synchronized(puts) {
                    val current = puts[name]
                        ?: return Actions.fail("not_found", "no transfer in progress for $name")
                    if (current.finishing) {
                        return Actions.fail("conflict", "transfer is already being finalized")
                    }
                    current.finishing = true
                    current
                }
                try {
                    if (target.exists() &&
                        !ApprovalGate.await(context, "Overwrite file $name")
                    ) {
                        synchronized(puts) { if (puts[name] === put) puts.remove(name) }
                        part.delete()
                        return Actions.fail(
                            "approval_denied",
                            "the phone's user did not approve overwriting $name"
                        )
                    }
                    synchronized(puts) {
                        if (puts[name] !== put) {
                            return Actions.fail("conflict", "transfer changed while awaiting approval")
                        }
                        puts.remove(name)
                    }
                    if (!part.exists() || part.length() != put.size) {
                        part.delete()
                        return Actions.fail(
                            "exec_failed",
                            "size mismatch: expected ${put.size}, " +
                                "got ${if (part.exists()) part.length() else 0}"
                        )
                    }
                    val actual = sha256(part)
                    if (!MessageDigest.isEqual(
                            actual.toByteArray(Charsets.US_ASCII),
                            put.sha256.toByteArray(Charsets.US_ASCII)
                        )
                    ) {
                        part.delete()
                        return Actions.fail(
                            "exec_failed",
                            "SHA-256 mismatch: the file is discarded"
                        )
                    }
                    if (target.exists() && !target.delete()) {
                        return Actions.fail("exec_failed", "could not replace existing file")
                    }
                    if (!part.renameTo(target)) {
                        return Actions.fail("exec_failed", "could not land the file")
                    }
                    JSONObject().put("ok", true)
                        .put("size", target.length())
                        .put("sha256", actual)
                } finally {
                    synchronized(puts) {
                        if (puts[name] === put) put.finishing = false
                    }
                }
            }
            "put_abort" -> {
                synchronized(puts) {
                    if (puts[name]?.finishing == true) {
                        return Actions.fail("conflict", "transfer is being finalized")
                    }
                    puts.remove(name)
                }
                part.delete()
                JSONObject().put("ok", true)
            }
            "get_start" -> {
                if (!target.exists()) {
                    return Actions.fail("not_found", "no file $name")
                }
                JSONObject().put("ok", true)
                    .put("size", target.length())
                    .put("sha256", sha256(target))
                    .put("chunk", CHUNK)
            }
            "get_chunk" -> {
                if (!target.exists()) {
                    return Actions.fail("not_found", "no file $name")
                }
                val offset = body.optLong("offset", 0)
                if (offset < 0 || offset > target.length()) {
                    return Actions.fail(
                        "invalid_param", "offset out of range", "offset"
                    )
                }
                val length = minOf(
                    CHUNK.toLong(), target.length() - offset
                ).toInt()
                val bytes = ByteArray(length)
                FileInputStream(target).use { input ->
                    var skipped = 0L
                    while (skipped < offset) {
                        val n = input.skip(offset - skipped)
                        if (n > 0) {
                            skipped += n
                        } else {
                            if (input.read() < 0) break
                            skipped++
                        }
                    }
                    if (skipped != offset) {
                        return Actions.fail("exec_failed", "could not seek to requested offset")
                    }
                    var read = 0
                    while (read < length) {
                        val n = input.read(bytes, read, length - read)
                        if (n < 0) break
                        read += n
                    }
                    if (read != length) {
                        return Actions.fail("exec_failed", "file changed during chunk read")
                    }
                }
                JSONObject().put("ok", true)
                    .put(
                        "data_b64",
                        Base64.encodeToString(bytes, Base64.NO_WRAP)
                    )
                    .put("eof", offset + length >= target.length())
                    .put("next_offset", offset + length)
            }
            "delete" -> {
                if (!ApprovalGate.await(context, "Delete file $name")) {
                    return Actions.fail(
                        "approval_denied",
                        "the phone's user did not approve deleting $name"
                    )
                }
                val existed = target.exists() && target.delete()
                JSONObject().put("ok", true).put("deleted", existed)
            }
            else -> Actions.fail(
                "unknown_action", "unknown files action: $action"
            )
        }
    }
}
