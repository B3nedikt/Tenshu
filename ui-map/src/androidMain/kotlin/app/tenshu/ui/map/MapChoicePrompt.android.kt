package app.tenshu.ui.map

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** Android has no second map to choose (`ios-apple-maps-option.md` §9 Q4), so it never asks. */
@Composable
actual fun MapChoicePrompt(appName: String, modifier: Modifier) = Unit

actual fun appleMapsElectable(): Boolean = false

@Composable
actual fun appleMapsDrawHere(): Boolean = false
