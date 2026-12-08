package app.tenshu.ui.map

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Desktop has no map by default, so it must say so and must not draw one. */
@OptIn(ExperimentalTestApi::class)
class NoBasemapSurfaceTest {

    @Test
    fun theDefaultDesktopSurfaceDrawsNoInventedGeography() = runComposeUiTest {
        setContent {
            TenshuTheme {
                Box(Modifier.size(320.dp, 200.dp).testTag("map")) {
                    OfflineBasemap(height = 200.dp, seed = 3) {}
                }
            }
        }

        val pixels = onNodeWithTag("map").captureToImage().toPixelMap()
        val inner = buildSet {
            for (x in 24 until pixels.width - 24) for (y in 24 until pixels.height - 24) add(pixels[x, y])
        }
        assertEquals(1, inner.size, "a surface with no map must be one flat colour")
    }

    @Test
    fun itSaysNoMapIsAvailableAndClaimsNoScaleOrSource() = runComposeUiTest {
        setContent { TenshuTheme { Box { OfflineBasemap(height = 200.dp) { BasemapChrome(showPin = false) } } } }

        onNodeWithText("Map not available").assertExists()
        onNodeWithText("200 m").assertDoesNotExist()
        onNodeWithText("MapLibre", substring = true).assertDoesNotExist()
        onNodeWithText("OpenStreetMap", substring = true).assertDoesNotExist()
    }

    @Test
    fun aPendingElectedMapClaimsNothingYet() = runComposeUiTest {
        setContent {
            TenshuTheme {
                NoBasemapSurface(Modifier, height = 200.dp, data = BasemapData.Pending) { BasemapChrome(showPin = false) }
            }
        }

        onNodeWithText("Map not available").assertDoesNotExist()
        onNodeWithText("200 m").assertDoesNotExist()
    }

    @Test
    fun theRouteStillDrawsOnTheSurface() = runComposeUiTest {
        val route = listOf(BasemapCoord(48.0, 11.0), BasemapCoord(48.01, 11.02))
        setContent {
            TenshuTheme {
                Box(Modifier.size(320.dp, 200.dp).testTag("map")) {
                    RouteBasemap(route = route, height = 200.dp)
                }
            }
        }

        val pixels = onNodeWithTag("map").captureToImage().toPixelMap()
        val colours = buildSet {
            for (x in 24 until pixels.width - 24) for (y in 24 until pixels.height - 24) add(pixels[x, y])
        }
        assertTrue(colours.size > 1, "the route line must be visible")
    }

    @Test
    fun appleIsOnlyAskedForAnElectedInlineHero() {
        assertTrue(appleMapsAllowed(elected = true, helperAvailable = true, height = 200.dp))
        assertFalse(appleMapsAllowed(elected = true, helperAvailable = true, height = null))
        assertFalse(appleMapsAllowed(elected = false, helperAvailable = true, height = 200.dp))
        assertFalse(appleMapsAllowed(elected = true, helperAvailable = false, height = 200.dp))
    }

    @Test
    fun aSnapshotRequestCoversTheSurfaceInBuckets() {
        assertEquals(400.dp, snapshotRequestWidth(301.dp))
        assertEquals(400.dp, snapshotRequestWidth(400.dp))
        assertEquals(2000.dp, snapshotRequestWidth(5000.dp))
    }

    @Test
    fun thePendingAndFailedSnapshotStatesStillDrawTheRoute() {
        listOf(false, true).forEach { failed ->
            runComposeUiTest {
                val route = listOf(BasemapCoord(48.0, 11.0), BasemapCoord(48.01, 11.02))
                setContent {
                    TenshuTheme {
                        Box(Modifier.size(320.dp, 200.dp).testTag("map")) {
                            AppleMapsPlaceholder(height = 200.dp, route = route, failed = failed) {}
                        }
                    }
                }

                val pixels = onNodeWithTag("map").captureToImage().toPixelMap()
                val colours = buildSet {
                    for (x in 24 until pixels.width - 24) for (y in 24 until pixels.height - 24) add(pixels[x, y])
                }
                assertTrue(colours.size > 1, "the route must be visible when failed=$failed")
            }
        }
    }
}
