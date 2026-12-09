package app.tenshu.ui.map

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.ui.theme.TenshuTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The ODbL credit on every map that draws OpenStreetMap data (`docs/oss-licences.md` §3).
 *
 * [BasemapChrome] is the only attribution a Tenshu map carries — both live renders hide MapLibre's
 * own attribution button — so the credit lives or dies here. The mobile placeholder sketch and the
 * desktop's no-map surface draw no OSM data, so they must not claim any, and the desktop's Apple
 * Maps snapshot is Apple's data.
 */
@OptIn(ExperimentalTestApi::class)
class BasemapAttributionTest {

    @Test
    fun liveTilesCarryTheOpenStreetMapCredit() = runComposeUiTest {
        setContent { TenshuTheme { Box { OsmDataContent { BasemapChrome() } } } }

        onNodeWithText("© OpenStreetMap contributors").assertExists()
        onNodeWithText("Offline", substring = true).assertDoesNotExist()
    }

    /**
     * The chip cannot tell streamed tiles from downloaded ones, so no copy may claim "Offline". The
     * German string and the SwiftUI chip's catalogs are outside this test's render, so read them.
     */
    @Test
    fun everyCopyOfTheCreditIsTheCreditAlone() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }
            .first { File(it, "settings.gradle.kts").exists() }
        fun read(path: String) = File(root, path).readText()
        val resources = "ui/ui-map/src/commonMain/composeResources"

        assertTrue(">© OpenStreetMap contributors<" in read("$resources/values/strings.xml"))
        assertTrue(">© OpenStreetMap-Mitwirkende<" in read("$resources/values-de/strings.xml"))
        assertTrue("Text(\"© OpenStreetMap contributors\")" in read("ios/ios-basemap/Sources/TenshuMapView.swift"))
        for (app in listOf("fit", "maps", "timeline")) {
            val catalog = read("ios/$app-ios/Resources/Localizable.xcstrings")
            assertTrue("\"© OpenStreetMap contributors\" : {" in catalog, app)
            assertTrue("\"value\" : \"© OpenStreetMap-Mitwirkende\"" in catalog, app)
            assertFalse("Offline · ©" in catalog, app)
        }
    }

    @Test
    fun theSchematicSketchClaimsNoOpenStreetMapData() = runComposeUiTest {
        setContent { TenshuTheme { Box { BasemapChrome() } } }

        onNodeWithText("Placeholder map").assertExists()
        onNodeWithText("MapLibre", substring = true).assertDoesNotExist()
        onNodeWithText("OpenStreetMap", substring = true).assertDoesNotExist()
    }

    /** The desktop's elected Apple Maps snapshot is Apple's data: credit Apple, link its legal page. */
    @Test
    fun theAppleMapsSnapshotCreditsAppleAndOpensItsLegalNotices() = runComposeUiTest {
        val opened = mutableListOf<String>()
        val handler = object : UriHandler { override fun openUri(uri: String) { opened += uri } }
        setContent {
            TenshuTheme {
                CompositionLocalProvider(LocalUriHandler provides handler) { Box { AppleMapsDataContent { BasemapChrome() } } }
            }
        }

        onNodeWithText("MapLibre", substring = true).assertDoesNotExist()
        onNodeWithText("OpenStreetMap", substring = true).assertDoesNotExist()
        onNodeWithText("200 m").assertDoesNotExist()
        onNodeWithText("© Apple Maps · Legal").performClick()
        assertEquals(listOf(APPLE_MAPS_LEGAL_URL), opened)
    }

    /** A tappable hero must still let the user reach Apple's legal notices. */
    @Test
    fun theLegalLinkWinsOverTheHeroTapTarget() = runComposeUiTest {
        val opened = mutableListOf<String>()
        var heroTaps = 0
        val handler = object : UriHandler { override fun openUri(uri: String) { opened += uri } }
        setContent {
            TenshuTheme {
                CompositionLocalProvider(LocalUriHandler provides handler) {
                    Box(Modifier.size(320.dp, 200.dp)) {
                        AppleMapsDataContent {
                            BasemapChrome(showPin = false, onClick = { heroTaps++ }, onClickLabel = "Open map")
                        }
                    }
                }
            }
        }

        onNodeWithText("© Apple Maps · Legal").performClick()
        assertEquals(listOf(APPLE_MAPS_LEGAL_URL), opened)
        assertEquals(0, heroTaps)

        onNodeWithContentDescription("Open map").performTouchInput { click(topCenter + Offset(0f, 20f)) }
        assertEquals(1, heroTaps)
    }
}
