package app.tenshu.ui.theme

import androidx.compose.runtime.Composable

/**
 * Whether the system asks for a dark theme: [TenshuTheme]'s default.
 *
 * `isSystemInDarkTheme()` everywhere but Linux, where Compose has no source for it (Skiko reports the
 * theme as unknown, so every app stayed light): the desktop actual reads the desktop portal's
 * `org.freedesktop.appearance color-scheme` instead, and follows it while the app runs.
 */
@Composable
expect fun systemInDarkTheme(): Boolean
