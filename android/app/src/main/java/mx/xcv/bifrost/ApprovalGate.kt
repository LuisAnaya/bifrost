package mx.xcv.bifrost

import android.content.Context
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.security.SecureRandom

/**
 * Agent-first layer 7: the approval gate for destructive actions.
 * When the gate is enabled (the default), a destructive command does
 * not run immediately: the bridge posts a notification with Approve
 * and Deny buttons and holds the command for up to 90 seconds. A tap
 * on Approve runs it; Deny, a dismissal timeout, or no answer at all
 * refuses it, and the agent receives the structured approval_denied
 * error. The gate is a user-consent mechanism, not a network
 * boundary: it exists so a person holding the phone can veto a
 * destructive act they did not expect.
 */
object ApprovalGate {

    private const val PREFS = "bifrost_approvals"
    private const val TIMEOUT_MS = 90_000L

    private val random = SecureRandom()
    private const val MAX_PENDING = 32

    private class Pending(val latch: CountDownLatch) {
        @Volatile var approved = false
    }

    private val pending = mutableMapOf<Int, Pending>()

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean("enabled", true)

    fun setEnabled(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("enabled", on).apply()
    }

    /**
     * True when the action may proceed: the gate is off, or the user
     * approved within the window. Blocks the calling thread, which is
     * always a bridge worker thread, never the UI.
     */
    fun await(context: Context, label: String): Boolean {
        if (!enabled(context)) return true
        val p = Pending(CountDownLatch(1))
        val id = synchronized(pending) {
            if (pending.size >= MAX_PENDING) return false
            var candidate: Int
            do {
                candidate = random.nextInt(Int.MAX_VALUE - 1) + 1
            } while (pending.containsKey(candidate))
            pending[candidate] = p
            candidate
        }
        var answered = false
        try {
            Notifier.approval(context, id, label)
            answered = try {
                p.latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            return answered && p.approved
        } finally {
            synchronized(pending) { pending.remove(id) }
            try {
                Notifier.cancelApproval(context, id)
            } catch (_: Exception) {
                // Notification cleanup must not leak the pending approval.
            }
        }
    }

    fun decide(id: Int, approved: Boolean) {
        val p = synchronized(pending) {
            val found = pending.remove(id) ?: return
            found.approved = approved
            found
        }
        p.latch.countDown()
    }
}
