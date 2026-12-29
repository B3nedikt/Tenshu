package app.tenshu.hub

/**
 * Bounding of text a bridged device reports about itself — names, vendor and
 * model strings. It arrives from outside the realm (the airspace for Zigbee,
 * the home network for Matter), becomes a synced row, and is rendered by
 * every app, so every bridge passes it through here first
 * (threat model §8.20, T-HD-04).
 */
object BridgeText {

    /** Hard cap on any single device-sourced text field (name / vendor / model). */
    const val MAX_TEXT_LENGTH = 64

    /**
     * Control characters (including the newlines and terminal escapes a
     * hostile name would carry) become spaces, whitespace collapses, the
     * result is trimmed and capped at [maxLength].
     */
    fun sanitise(raw: String?, maxLength: Int = MAX_TEXT_LENGTH): String {
        if (raw.isNullOrEmpty()) return ""
        val stripped = buildString(raw.length) {
            for (ch in raw) {
                // Replaced with a space rather than dropped, so "a\nb" cannot
                // become "ab". The two zero-width troublemakers (BOM, ZWSP)
                // go the same way.
                val control = ch.isISOControl() || ch == '\uFEFF' || ch == '\u200B'
                append(if (control) ' ' else ch)
            }
        }
        val collapsed = stripped.split(' ').filter { it.isNotBlank() }.joinToString(" ")
        return if (collapsed.length <= maxLength) collapsed else collapsed.take(maxLength).trimEnd()
    }
}
