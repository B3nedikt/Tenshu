package app.tenshu.photos.ui.screens.places

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.photos.settings.PlacesAppleMapsSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * ⚠⚠ The shipping gate of the places map's Apple Maps (`photos-feature-onboarding.md` §21.7, T-MR-05):
 * [rememberPlacesNativeMap] draws the Apple map only while its switch reads on. Off, unbound or not yet
 * read, nothing Apple is composed, so no view can be made.
 */
@OptIn(ExperimentalTestApi::class)
class PlacesNativeMapTest {

    /** A switch that has answered nothing until [answer]. */
    private class Switch : PlacesAppleMapsSettings {
        val values = MutableSharedFlow<Boolean>(replay = 1)
        override fun observe(): Flow<Boolean> = values
        override suspend fun readOrNull(): Boolean? = values.replayCache.lastOrNull()
        override suspend fun set(on: Boolean): Boolean = values.tryEmit(on)
        fun answer(on: Boolean) { values.tryEmit(on) }
    }

    private var slot: (@Composable (Modifier) -> Unit)? = null

    @Composable
    private fun Host(settings: PlacesAppleMapsSettings?) {
        val native = rememberPlacesNativeMap(
            settings,
            PlacesMapUiState(loading = false),
            onVisibleArea = {},
            onOpen = {},
            loadPreview = { _, _ -> null },
        )
        slot = native
        native?.invoke(Modifier)
    }

    @Test
    fun noSwitchBound_isTenshusMap() = runComposeUiTest {
        setContent { Host(null) }
        waitForIdle()
        assertNull(slot, "Windows, Linux and Android draw Tenshu's map")
        onNodeWithTag(PLACES_APPLE_MAP_TAG).assertDoesNotExist()
    }

    @Test
    fun unreadSwitch_drawsNeitherMap_thenOffIsTenshus_andOnIsApples() = runComposeUiTest {
        val switch = Switch()
        setContent { Host(switch) }
        waitForIdle()
        assertNotNull(slot, "unread: the map's place is held empty")
        onNodeWithTag(PLACES_APPLE_MAP_TAG).assertDoesNotExist()

        switch.answer(false)
        waitForIdle()
        assertNull(slot, "off: Tenshu's map")
        onNodeWithTag(PLACES_APPLE_MAP_TAG).assertDoesNotExist()

        switch.answer(true)
        waitForIdle()
        assertNotNull(slot)
        onNodeWithTag(PLACES_APPLE_MAP_TAG).assertExists()

        switch.answer(false)
        waitForIdle()
        assertNull(slot, "turned off: the Apple map leaves at once")
        onNodeWithTag(PLACES_APPLE_MAP_TAG).assertDoesNotExist()
    }
}
