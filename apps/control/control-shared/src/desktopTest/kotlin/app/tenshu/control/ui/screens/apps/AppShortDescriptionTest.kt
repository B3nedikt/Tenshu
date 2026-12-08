package app.tenshu.control.ui.screens.apps

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import app.tenshu.control.data.BundledAppCatalogue
import app.tenshu.control.data.InstalledApp
import org.junit.Rule
import org.junit.Test
import org.tenshu.ui.test.NoMotion
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Apps screen's descriptions come from Control's own strings for first-party apps, because the
 * bundled manifests carry English only: a German Apps screen listed every app in English.
 */
class AppShortDescriptionTest {

    @get:Rule
    val rule = createComposeRule(NoMotion)

    private fun app(appId: String, description: String) = InstalledApp(
        appId = appId,
        name = "An app",
        iconName = "drive",
        version = "1.0.0",
        shortDescription = description,
        installedAt = 1_716_000_000_000L,
        verified = true,
        deviceCount = 1,
    )

    @Test
    fun aFirstPartyApp_showsControlsOwnString_notTheManifestText() {
        rule.setContent {
            AppsScreenContent(
                AppsUiState(apps = listOf(app("app.tenshu.drive", "Manifest text.")), loading = false),
                onAppClick = {},
                onConnectApp = {},
            )
        }
        rule.onNodeWithText("Files, folders, and sync across your devices.", substring = true).assertIsDisplayed()
    }

    @Test
    fun anyOtherApp_keepsItsManifestsDescription() {
        rule.setContent {
            AppsScreenContent(
                AppsUiState(apps = listOf(app("dev.example.notes", "Notes, kept local.")), loading = false),
                onAppClick = {},
                onConnectApp = {},
            )
        }
        rule.onNodeWithText("Notes, kept local.", substring = true).assertIsDisplayed()
    }

    // A new first-party app must not fall back to its English manifest text on a German phone.
    @Test
    fun everyFirstPartyApp_hasADescriptionInEveryLanguage() {
        val ids = BundledAppCatalogue.apps.map { it.appId }.toSet()
        assertEquals(ids, FIRST_PARTY_DESCRIPTIONS.keys, "the catalogue and the description table name different apps")

        val base = File("src/commonMain/composeResources")
        val keys = ids.map { "apps_description_" + it.removePrefix("app.tenshu.") }
        for (dir in base.listFiles()!!.filter { it.name.startsWith("values") }) {
            val text = File(dir, "strings.xml").readText()
            for (key in keys) assertTrue("name=\"$key\"" in text, "${dir.name} has no $key")
        }
        // The English strings are the manifests' own text, so the two never say different things.
        val english = File(base, "values/strings.xml").readText()
        for (app in BundledAppCatalogue.apps) {
            val key = "apps_description_" + app.appId.removePrefix("app.tenshu.")
            val value = Regex("<string name=\"$key\">([^<]*)</string>").find(english)!!.groupValues[1]
            assertEquals(app.manifest.shortDescription, value, key)
        }
    }
}
