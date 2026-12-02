package app.tenshu.ui.map

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * The first-use question, which map this app should use (`control-settings-topics.md` §7a), placed
 * under a map hero so the real place, trip or workout is there to judge by. Draws nothing once
 * answered, and nothing at all where there is no second map to choose (Android, Windows; iOS asks in
 * SwiftUI, `MapChoiceCard`).
 *
 * @param appName the app's name as the user knows it, e.g. "Fit".
 */
@Composable
expect fun MapChoicePrompt(appName: String, modifier: Modifier = Modifier)

/** Whether this app can draw Apple Maps at all: macOS with its helper. `false` on Android, iOS and Windows. */
expect fun appleMapsElectable(): Boolean

/**
 * Whether this app's heroes draw from Apple right now. ⚠ A screen that says its map never leaves the
 * device must not say so while this is `true`: Apple sees the place (§7a, A35).
 */
@Composable
expect fun appleMapsDrawHere(): Boolean
