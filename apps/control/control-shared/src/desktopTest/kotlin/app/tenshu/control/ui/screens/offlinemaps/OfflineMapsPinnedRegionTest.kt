package app.tenshu.control.ui.screens.offlinemaps

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A region another app asked for is pinned above Control's list (`control-settings-topics.md` ST-5). */
@OptIn(ExperimentalTestApi::class)
class OfflineMapsPinnedRegionTest {

    private val regions = listOf(
        OfflineMapRegion(regionId = "it-toscana", name = "Toscana", byteSize = 133_000_000, installed = false),
        OfflineMapRegion(regionId = "fr-idf", name = "Ile-de-France", byteSize = 90_000_000, installed = false),
    )

    @Test
    fun aRequestedRegionIsPinnedAndDownloadsFromThere() = runComposeUiTest {
        var downloaded: String? = null
        setContent {
            OfflineMapsScreenContent(
                state = OfflineMapsUiState(loading = false, regions = regions),
                onDownload = { downloaded = it },
                onDelete = {},
                onBack = {},
                focusRegionId = "it-toscana",
            )
        }
        onNodeWithTag(OFFLINE_MAPS_PINNED_TAG).assertExists()
        onNodeWithText("This map area").assertExists()
        onNodeWithTag(OFFLINE_MAPS_PINNED_TAG, useUnmergedTree = true).assertExists()
        onAllNodesWithTag(OFFLINE_MAPS_PINNED_TAG).assertCountEquals(1)
        onNode(
            hasContentDescription("Make available offline") and hasAnyAncestor(hasTestTag(OFFLINE_MAPS_PINNED_TAG)),
            useUnmergedTree = true,
        ).performClick()
        assertEquals("it-toscana", downloaded)
    }

    @Test
    fun anUnknownOrMissingRequestPinsNothing() = runComposeUiTest {
        setContent {
            OfflineMapsScreenContent(
                state = OfflineMapsUiState(loading = false, regions = regions),
                onDownload = {},
                onDelete = {},
                onBack = {},
                focusRegionId = "nowhere",
            )
        }
        onAllNodesWithTag(OFFLINE_MAPS_PINNED_TAG).assertCountEquals(0)
    }
}
