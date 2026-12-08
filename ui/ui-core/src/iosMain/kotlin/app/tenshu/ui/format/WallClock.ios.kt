package app.tenshu.ui.format

import kotlinx.datetime.TimeZone
import platform.Foundation.NSTimeZone
import platform.Foundation.resetSystemTimeZone

/** Foundation caches the system zone until it is told to read it again. */
actual fun currentSystemZone(): TimeZone {
    NSTimeZone.resetSystemTimeZone()
    return TimeZone.currentSystemDefault()
}
