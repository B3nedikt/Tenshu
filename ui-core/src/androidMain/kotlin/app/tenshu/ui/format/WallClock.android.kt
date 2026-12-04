package app.tenshu.ui.format

import kotlinx.datetime.TimeZone

/** Android resets the process's default zone itself when the system zone changes. */
actual fun currentSystemZone(): TimeZone = TimeZone.currentSystemDefault()
