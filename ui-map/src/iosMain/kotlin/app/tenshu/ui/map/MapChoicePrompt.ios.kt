package app.tenshu.ui.map

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** iOS asks in SwiftUI (`ios-basemap` `MapChoiceCard`); Compose draws no iOS map screen. */
@Composable
actual fun MapChoicePrompt(appName: String, modifier: Modifier) = Unit

actual fun appleMapsElectable(): Boolean = false

@Composable
actual fun appleMapsDrawHere(): Boolean = false
