package app.tenshu.control.ui.screens.settings.backgroundsync

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.performClick
import org.junit.Rule
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.tenshu.ui.test.NoMotion

class BackgroundSyncSettingsScreenTest {

    @get:Rule
    val composeTestRule = createComposeRule(NoMotion)

    @Test
    fun displaysCurrentValues() {
        composeTestRule.setContent {
            BackgroundSyncSettingsScreenContent(
                uiState = BackgroundSyncUiState(wifiOnly = true),
                onWifiOnlyChange = {},
                onBack = {},
            )
        }

        composeTestRule.onNodeWithText("Use Wi-Fi only for background data").assertIsDisplayed()
    }

    @Test
    fun togglingWifiRowInvokesCallbackWithNegation() {
        var toggled: Boolean? = null
        composeTestRule.setContent {
            BackgroundSyncSettingsScreenContent(
                uiState = BackgroundSyncUiState(wifiOnly = false),
                onWifiOnlyChange = { toggled = it },
                onBack = {},
            )
        }

        composeTestRule.onNodeWithText("Use Wi-Fi only for background data").performClick()
        assertEquals(true, toggled)
    }

    /** A screen reader finds one switch, named by the setting, with its state. */
    @Test
    fun theWifiSwitchIsNamedBySetting() {
        composeTestRule.setContent {
            BackgroundSyncSettingsScreenContent(
                uiState = BackgroundSyncUiState(wifiOnly = true),
                onWifiOnlyChange = {},
                onBack = {},
            )
        }

        composeTestRule
            .onNode(isToggleable() and hasText("Use Wi-Fi only for background data"))
            .assertIsOn()
    }

    @Test
    fun backButtonInvokesCallback() {
        var backed = false
        composeTestRule.setContent {
            BackgroundSyncSettingsScreenContent(
                uiState = BackgroundSyncUiState(),
                onWifiOnlyChange = {},
                onBack = { backed = true },
            )
        }

        composeTestRule.onNodeWithContentDescription("Back").performClick()
        assertTrue(backed)
    }
}
