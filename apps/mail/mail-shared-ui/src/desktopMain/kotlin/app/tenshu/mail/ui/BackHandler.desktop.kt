package app.tenshu.mail.ui

import androidx.compose.runtime.Composable

/** A desktop window has no system back: the phone layout's own back arrow is the way back there. */
@Composable
internal actual fun MailBackHandler(enabled: Boolean, onBack: () -> Unit) = Unit
