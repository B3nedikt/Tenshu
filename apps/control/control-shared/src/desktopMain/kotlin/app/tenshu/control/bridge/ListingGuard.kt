package app.tenshu.control.bridge

/**
 * Holds back a realm listing that would remove most of what a file manager has been shown
 * (`desktop-macos-integration.md` §6e).
 *
 * ⚠⚠ A listing can come back empty or partial for a moment and still be a success: a cold store, a reset, a realm
 * that has not been pulled yet. Read as the truth, it retires every identifier (and with them every downloaded copy
 * and every *Keep Downloaded* choice), and nothing puts those back when the next listing is whole again. So a listing
 * that would remove a lot must say so again [CONFIRM_MILLIS] later before it is believed. One that is still the same
 * then is what the realm holds: emptied on another device, say.
 *
 * The thresholds are the Windows mirror's (`ExplorerMirror.isMassRemoval`); the wait is shorter than its 30 s because
 * the extension asks every 30 s, and a wait of exactly one poll is confirmed only by the poll after next.
 */
internal class ListingGuard(private val now: () -> Long = System::currentTimeMillis) {
    private val since = HashMap<String, Long>()

    /**
     * Whether to hold back a listing that shows [listed] where [known] were shown before. [scope] keeps apart the
     * listings that are confirmed separately (the whole realm, each folder).
     */
    @Synchronized
    fun distrusts(scope: String, known: Collection<String>, listed: Set<String>): Boolean {
        if (!isMassRemoval(known, listed)) {
            since.remove(scope)
            return false
        }
        val now = now()
        val first = since.getOrPut(scope) { now }
        if (now - first < CONFIRM_MILLIS) return true
        since.remove(scope)
        return false
    }

    companion object {
        /** More than [FLOOR] of [known] gone, and more than half of them. */
        fun isMassRemoval(known: Collection<String>, listed: Set<String>): Boolean {
            val removed = known.count { it !in listed }
            return removed > FLOOR && removed * 2 > known.size
        }

        private const val FLOOR = 10
        const val CONFIRM_MILLIS = 20_000L
    }
}
