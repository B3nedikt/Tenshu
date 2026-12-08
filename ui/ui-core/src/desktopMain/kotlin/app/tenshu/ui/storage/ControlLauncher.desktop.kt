package app.tenshu.ui.storage

import androidx.compose.runtime.Composable

/**
 * Desktop has no plain launch path to Control (a separate JVM process with no launch IPC), so this
 * is always `null`. ⚠ So a banner action has no button
 * here; a page inside Control opens on macOS only through `SettingsTopicButton`, which can say why
 * it did not.
 *
 * ⚠ `null` rather than a no-op lambda, deliberately. A no-op renders a *button that does nothing*:
 * the user presses it, is not taken anywhere, and concludes the feature is broken. The nullable contract
 * exists so [RealmStorageBanner] can omit the button entirely and let its text carry the whole
 * instruction — which is what Drive's own `DeviceUnrecognized` copy already has to do for exactly
 * this reason.
 */
@Composable
actual fun rememberControlLauncher(): (() -> Unit)? = null

