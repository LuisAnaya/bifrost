package mx.xcv.bifrost

/**
 * Per-device ring buffers behind the device tooltip: tapping a
 * device's header shows its own recent log lines. Fed by the UI's
 * log functions whenever a line belongs to a device; tones ride
 * along as small codes (0 neutral, 1 ok, 2 error, 3 warning) so
 * this store stays free of UI types.
 */
object DeviceLog {

    private const val MAX = 40

    private val buffers = HashMap<String, ArrayDeque<Pair<String, Int>>>()

    @Synchronized
    fun add(device: String, message: String, tone: Int) {
        val buf = buffers.getOrPut(device) { ArrayDeque() }
        buf.addLast(message to tone)
        while (buf.size > MAX) buf.removeFirst()
    }

    @Synchronized
    fun lines(device: String): List<Pair<String, Int>> =
        buffers[device]?.toList() ?: emptyList()
}
