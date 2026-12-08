package app.tenshu.ui.storage

import androidx.compose.runtime.Composable

/**
 * A callback that opens **Control** on its home screen, or `null` when this device has no route to
 * Control at all.
 *
 * ⚠⚠ **For when Control itself is the problem** (unreachable, not set up, locked, this device not
 * recognised). A page *inside* Control is a settings topic instead (`rememberSettingsTopicAction`),
 * because the topic is the only route that names a page (`control-settings-topics.md` ST-6). This
 * one carries no destination: it is a plain launch, so it works when Control's proxy cannot answer.
 *
 * ⚠⚠ **`null` is a first-class answer, not a failure.** Control may not be installed (route-1 apps
 * hold their own proxy and work without it), and desktop has no launch path. A button that does
 * nothing is worse than no button, so callers take the action as nullable and state the situation
 * in text either way.
 *
 * ⚠ Each app needs its own manifest-side permission to *see* Control: a `<queries>` entry on
 * Android, an `LSApplicationQueriesSchemes` entry on iOS. Without it the platform answers "not
 * installed" even when it is, and this returns `null`.
 */
@Composable
expect fun rememberControlLauncher(): (() -> Unit)?

