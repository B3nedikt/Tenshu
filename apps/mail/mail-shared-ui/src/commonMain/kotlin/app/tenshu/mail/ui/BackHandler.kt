package app.tenshu.mail.ui

import androidx.compose.runtime.Composable

/**
 * Intercepts the platform's back gesture while [enabled]. ⚠ Mail navigates on Compose state, not a
 * nav library, so on a phone nothing else listens for system back: without this, back from an open
 * conversation would leave the app instead of returning to the list.
 */
@Composable
internal expect fun MailBackHandler(enabled: Boolean = true, onBack: () -> Unit)
