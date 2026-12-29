package app.tenshu.mail.ui

import androidx.compose.runtime.Composable

@Composable
internal actual fun MailBackHandler(enabled: Boolean, onBack: () -> Unit) {
    androidx.activity.compose.BackHandler(enabled = enabled, onBack = onBack)
}
