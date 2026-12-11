package app.tenshu.fit.ui.screens.record

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import app.tenshu.ui.background.VendorBackgroundSettings

@Composable
actual fun rememberOemBackgroundSettings(): OemBackgroundSettings {
    val context = LocalContext.current
    return remember(context) { AndroidOemBackgroundSettings(context) }
}

/** The shared vendor list and fallback ([VendorBackgroundSettings]); Control asks the same question. */
private class AndroidOemBackgroundSettings(private val context: Context) : OemBackgroundSettings {
    override fun canOpen(): Boolean = VendorBackgroundSettings.canOpen(context)
    override fun openBackgroundSettings() = VendorBackgroundSettings.open(context)
}
