package app.tenshu.control.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import app.tenshu.control.ui.screens.services.DisconnectConfirmScreenContent
import app.tenshu.control.ui.screens.services.ReiKeyScreenContent
import app.tenshu.control.ui.screens.welcome.WelcomeScreen
import app.tenshu.control.ui.sync.HostPairingApprovalDialog
import app.tenshu.ui.theme.TenshuTheme
import org.tenshu.core.Data
import org.tenshu.core.common.createTestContext
import org.tenshu.core.toTByteArray
import org.tenshu.core.toTString
import org.tenshu.sync.PairingRequest
import kotlin.test.Test
import org.tenshu.ui.test.NoMotion

/**
 * Control's full-page forms at font scale 2.0 in a landscape phone window. Each one scrolls,
 * so its last button can be reached instead of sitting below the bottom of the window.
 */
@OptIn(ExperimentalTestApi::class)
class ControlPagesLargeTextTest {

    private fun largeTextLandscape(content: @Composable () -> Unit, check: ComposeUiTest.() -> Unit) =
        runDesktopComposeUiTest(width = 640, height = 360, effectContext = NoMotion) {
            setContent {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 2f)) {
                    TenshuTheme { content() }
                }
            }
            waitForIdle()
            check()
        }

    @Test
    fun welcome_theRecoverButtonCanBeReached() = largeTextLandscape(
        content = { WelcomeScreen(onExistingDevice = {}, onNewUser = {}, onRecover = {}) },
    ) {
        onNodeWithText("Recover from a recovery phrase").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun disconnect_theConfirmButtonCanBeReached() = largeTextLandscape(
        content = {
            DisconnectConfirmScreenContent(
                passphrase = "",
                requiresPassphrase = true,
                busy = false,
                error = null,
                onPassphraseChange = {},
                onConfirm = {},
                onCancel = {},
            )
        },
    ) {
        onNodeWithText("Yes, disconnect").performScrollTo().assertIsDisplayed()
        onNode(hasSetTextAction()).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun reiKey_bothButtonsCanBeReached() = largeTextLandscape(
        content = {
            ReiKeyScreenContent(key = "", busy = false, error = null, onKeyChange = {}, onContinue = {}, onCancel = {})
        },
    ) {
        onNode(hasText("Redeem")).performScrollTo().assertIsDisplayed()
        onNodeWithText("Cancel").performScrollTo().assertIsDisplayed()
    }

    /** The pairing approval's security code can always be reached, with Approve and Deny on screen. */
    @Test
    fun pairingApproval_theSecurityCodeCanBeReached() {
        val registry = org.tenshu.core.common.createCoreTestRegistry()
        registry.registerConfig(org.tenshu.sync.common.syncServiceCommonModule)
        createTestContext(schemaRegistry = registry)
        val request = object : PairingRequest {
            override val deviceId = "tablet-id".toTString()
            override val deviceName = "New Tablet with a rather long name".toTString()
            override val publicKey = byteArrayOf().toTByteArray()
            override val pairingSecretHash = "secret".toTString()
            override val sas = "123456".toTString()
            override val schema: org.tenshu.core.schema.CompositeSchema get() = PairingRequest.Schema
            override fun <T : Data> getField(reference: String): T = error("not read: $reference")
            override fun <T : Data> getOptionalField(reference: String): T? = null
        }
        largeTextLandscape(
            content = { HostPairingApprovalDialog(request = request, onApprove = {}, onDeny = {}) },
        ) {
            onNodeWithText("Approve").assertIsDisplayed()
            onNodeWithText("Deny").assertIsDisplayed()
            onNodeWithText("123 456").performScrollTo().assertIsDisplayed()
        }
    }
}
