package app.tenshu.ui.format

import kotlinx.datetime.TimeZone

/**
 * ⚠⚠ A desktop JVM caches its default zone for the life of the process, and stores the answer in
 * `user.timezone`. Both must be cleared: `setDefault(null)` alone just re-reads that property.
 */
actual fun currentSystemZone(): TimeZone {
    System.clearProperty("user.timezone")
    java.util.TimeZone.setDefault(null)
    return TimeZone.currentSystemDefault()
}
