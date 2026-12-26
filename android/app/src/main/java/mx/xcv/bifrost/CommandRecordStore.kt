package mx.xcv.bifrost

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.LinkedHashMap
import java.util.concurrent.ArrayBlockingQueue

/** Private, bounded storage for sanitized command snapshots. */
object CommandRecordStore {
    const val PAYLOAD_CAP_BYTES = 32 * 1024
    const val RESULT_CAP_BYTES = 16 * 1024

    private const val FILE_NAME = "command_records.jsonl"
    private const val MAX_RECORDS = 200
    private const val MAX_AGE_MS = 7L * 24L * 60L * 60L * 1000L
    private const val MAX_FILE_BYTES = 8L * 1024L * 1024L
    private const val QUEUE_CAPACITY = 64

    private data class Write(val path: String, val generation: Long, val record: CommandRecord)
    private class State {
        var loaded = false
        var generation = 0L
        val records = LinkedHashMap<String, CommandRecord>()
    }

    private val lock = Any()
    private val states = mutableMapOf<String, State>()
    private val queue = ArrayBlockingQueue<Write>(QUEUE_CAPACITY)
    @Volatile private var dropped = 0L

    /** Number of upserts dropped because the bounded writer queue was full. */
    val droppedSnapshots: Long get() = dropped

    init {
        Thread({ writerLoop() }, "command-record-writer").apply {
            isDaemon = true
            start()
        }
    }

    fun upsert(context: Context, record: CommandRecord) {
        try {
            val path = file(context).absolutePath
            val generation = synchronized(lock) { state(path).generation }
            if (!queue.offer(Write(path, generation, record))) {
                synchronized(lock) { dropped++ }
            }
        } catch (_: Exception) {
            // A diagnostic write must not affect command execution.
        }
    }

    fun list(context: Context, limit: Int, offset: Int = 0): List<CommandRecord> = try {
        val path = file(context).absolutePath
        synchronized(lock) {
            val records = load(state(path), File(path)).records
            newestFirst(records.values.toList())
                .drop(offset.coerceAtLeast(0))
                .take(limit.coerceAtLeast(0))
        }
    } catch (_: Exception) {
        emptyList()
    }

    fun get(context: Context, id: String): CommandRecord? = try {
        val path = file(context).absolutePath
        synchronized(lock) { load(state(path), File(path)).records[id] }
    } catch (_: Exception) {
        null
    }

    fun clear(context: Context) {
        try {
            val path = file(context).absolutePath
            synchronized(lock) {
                val state = state(path)
                state.generation++
                state.loaded = true
                state.records.clear()
                File(path).delete()
            }
        } catch (_: Exception) {
            // Clear is best-effort like record writes.
        }
    }

    fun size(context: Context): Int = try {
        val path = file(context).absolutePath
        synchronized(lock) { load(state(path), File(path)).records.size }
    } catch (_: Exception) {
        0
    }

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    private fun state(path: String): State = states.getOrPut(path) { State() }

    private fun load(state: State, file: File): State {
        if (state.loaded) return state
        state.loaded = true
        try {
            if (file.exists()) {
                for (line in file.readLines()) {
                    if (line.isBlank()) continue
                    try {
                        val record = CommandRecord.fromJson(JSONObject(line))
                        if (record.id.isNotBlank()) state.records[record.id] = record
                    } catch (_: Exception) {
                        // Ignore a torn or malformed JSONL row.
                    }
                }
                prune(state.records)
            }
        } catch (_: Exception) {
            state.records.clear()
        }
        return state
    }

    private fun writerLoop() {
        while (true) {
            try {
                val write = queue.take()
                synchronized(lock) {
                    val state = state(write.path)
                    if (write.generation == state.generation) {
                        load(state, File(write.path))
                        state.records.remove(write.record.id)
                        state.records[write.record.id] = write.record
                        prune(state.records)
                        enforceByteCeiling(state.records)
                        rewrite(File(write.path), newestFirst(state.records.values.toList()))
                    }
                }
            } catch (_: InterruptedException) {
                // Keep the single writer alive if the process interrupts it.
            } catch (_: Exception) {
                // Disk failures are isolated from the executor and later writes.
            }
        }
    }

    private fun prune(records: LinkedHashMap<String, CommandRecord>) {
        val cutoff = System.currentTimeMillis() - MAX_AGE_MS
        val ordered = newestFirst(records.values.toList())
        records.clear()
        ordered.filter { timestamp(it) >= cutoff }
            .take(MAX_RECORDS)
            .asReversed()
            .forEach { records[it.id] = it }
    }

    private fun enforceByteCeiling(records: LinkedHashMap<String, CommandRecord>) {
        var ordered = newestFirst(records.values.toList())
        fun bytes(items: List<CommandRecord>) = items.sumOf {
            it.toJson().toString().toByteArray(Charsets.UTF_8).size.toLong() + 1L
        }
        while (ordered.isNotEmpty() && bytes(ordered) > MAX_FILE_BYTES) {
            ordered = ordered.dropLast(1)
        }
        records.clear()
        ordered.asReversed().forEach { records[it.id] = it }
    }

    private fun rewrite(file: File, records: List<CommandRecord>) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.bufferedWriter(Charsets.UTF_8).use { out ->
            for (record in records) {
                out.write(record.toJson().toString())
                out.newLine()
            }
        }
        if (!temp.renameTo(file)) {
            file.delete()
            if (!temp.renameTo(file)) temp.delete()
        }
    }

    private fun newestFirst(records: List<CommandRecord>): List<CommandRecord> =
        records.sortedWith(compareByDescending<CommandRecord> { timestamp(it) }.thenByDescending { it.id })

    private fun timestamp(record: CommandRecord): Long =
        record.created_at_ms ?: record.offered_at_ms ?: record.claimed_at_ms ?: 0L
}
