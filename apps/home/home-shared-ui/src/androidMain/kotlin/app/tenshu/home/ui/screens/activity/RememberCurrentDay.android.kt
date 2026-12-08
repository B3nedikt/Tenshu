package app.tenshu.home.ui.screens.activity

import kotlinx.datetime.TimeZone

/** Android resets the process's default zone itself when the system zone changes. */
internal actual fun currentSystemZone(): TimeZone = TimeZone.currentSystemDefault()
