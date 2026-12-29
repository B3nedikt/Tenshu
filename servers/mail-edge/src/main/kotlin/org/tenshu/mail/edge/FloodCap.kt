package org.tenshu.mail.edge

/**
 * How much mail one client network may queue in one inbox per hour (threat model, *inbox
 * flooding*): an inbox holds at most `MAX_INBOX_MESSAGES` unacked messages and `MAX_INBOX_MIB` of them, so
 * without a cap one sender could fill it until real senders give up after their retry window. Both are
 * capped here: 40 messages at the size limit fill an inbox as well as 1,000 small ones.
 *
 * Keyed by the client's network (an IPv4 address's /24, an IPv6 address's /48) and the inbox id.
 * ⚠ In memory only, for the window, and never logged: the inbox id is a read capability. A restart
 * forgets every count, which errs towards accepting mail.
 *
 * A recipient is [reserve]d at `RCPT` and [settle]d when its transaction ends, so sessions running
 * in parallel from one network cannot all pass the check before any of them is counted. The size a
 * sender declares there is only its claim, so the message's own is [claim]ed once it was read.
 *
 * Not keyed by the sender's domain: `MAIL FROM` is the sender's claim, and a cap on a domain anyone
 * can name would let a stranger block that domain's mail to a user.
 */
class FloodCap(
    private val maxPerWindow: Int,
    private val maxBytesPerWindow: Long = 0,
    private val windowMs: Long = 60L * 60L * 1000L,
    private val maxKeys: Int = 100_000,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private class Window(var startedAt: Long, var count: Int = 0, var pending: Int = 0, var bytes: Long = 0)

    private val lock = Any()
    private val windows = LinkedHashMap<String, Window>(16, 0.75f, true)

    /**
     * Holds a place for one more message from [clientAddress]'s network in [inboxId], or answers
     * `false` when the queued and the held ones already reach the cap, or [declaredBytes] more would
     * pass the byte cap. ⚠ Every `true` is [settle]d.
     */
    fun reserve(clientAddress: String?, inboxId: String, declaredBytes: Long = 0): Boolean {
        if (off) return true
        synchronized(lock) {
            val window = windowOf(keyOf(clientAddress, inboxId))
            if (maxPerWindow > 0 && window.count + window.pending >= maxPerWindow) return false
            if (!window.hasRoomFor(declaredBytes.coerceAtLeast(1))) return false
            window.pending++
            return true
        }
    }

    /**
     * Counts a message of [bytes] against every one of [inboxIds], one per recipient (two recipients may
     * share an inbox, which then holds two copies), or, when one has no room, against none and answers
     * `false`. ⚠ [settle], once per recipient, gives the bytes back unless told to keep them.
     */
    fun claim(clientAddress: String?, inboxIds: List<String>, bytes: Long): Boolean {
        if (off) return true
        synchronized(lock) {
            val claims = inboxIds.groupingBy { it }.eachCount().map { (id, copies) -> windowOf(keyOf(clientAddress, id)) to bytes * copies }
            if (!claims.all { (window, more) -> window.hasRoomFor(more) }) return false
            claims.forEach { (window, more) -> window.bytes += more }
            return true
        }
    }

    private val off: Boolean get() = maxPerWindow == 0 && maxBytesPerWindow == 0L

    private fun Window.hasRoomFor(more: Long): Boolean = maxBytesPerWindow == 0L || bytes + more <= maxBytesPerWindow

    /** ⚠ Under [lock]. The window of [key], started anew when its time is over. */
    private fun windowOf(key: String): Window {
        val now = nowMs()
        val window = windows.getOrPut(key) { Window(now) }
        if (now - window.startedAt >= windowMs) {
            window.startedAt = now
            window.count = 0
            window.bytes = 0
        }
        // Least recently used first: a flood of keys forgets the quiet ones, never the busy one.
        while (windows.size > maxKeys) windows.remove(windows.keys.first())
        return window
    }

    /**
     * Ends a [reserve], and the [claim] of [claimedBytes] if there was one: both stay counted when
     * [counted], and are let go otherwise.
     */
    fun settle(clientAddress: String?, inboxId: String, counted: Boolean, claimedBytes: Long = 0) {
        if (off) return
        synchronized(lock) {
            // Forgotten meanwhile (evicted): nothing to settle, which errs towards accepting mail.
            val window = windows[keyOf(clientAddress, inboxId)] ?: return
            if (window.pending > 0) window.pending--
            if (counted) window.count++ else window.bytes = (window.bytes - claimedBytes).coerceAtLeast(0)
        }
    }

    private fun keyOf(clientAddress: String?, inboxId: String): String = "${networkOf(clientAddress)}|$inboxId"

    companion object {
        /** An IPv4 address's /24 or an IPv6 address's /48; anything else as it is. */
        fun networkOf(address: String?): String {
            if (address.isNullOrBlank()) return "?"
            val a = address.removePrefix("IPv6:").removePrefix("ipv6:")
            if (a.count { it == '.' } == 3 && ':' !in a) return a.substringBeforeLast('.') + ".0/24"
            if (':' in a) {
                val bytes = runCatching { java.net.InetAddress.getByName(a).address }.getOrNull() ?: return a
                if (bytes.size != 16) return a
                return (0 until 6 step 2).joinToString(":") { "%x".format(((bytes[it].toInt() and 0xFF) shl 8) or (bytes[it + 1].toInt() and 0xFF)) } + "::/48"
            }
            return a
        }
    }
}
