package app.tenshu.photos.ui

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import app.tenshu.photos.ui.components.ALBUM_COVER_TAG
import app.tenshu.photos.ui.components.CoverImage
import app.tenshu.photos.ui.components.DecodedPreviews
import app.tenshu.photos.ui.components.LocalDecodedPreviews
import app.tenshu.ui.theme.TenshuTheme
import kotlinx.coroutines.awaitCancellation
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import androidx.compose.ui.platform.testTag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DecodedPreviewsTest {

    private val tile = 8L * 8 * 4

    @Test
    fun `the picture drawn last is held, whatever its size`() {
        val held = DecodedPreviews()
        val small = ImageBitmap(8, 8)
        held.hold("/a", small)
        assertSame(small, held.held("/a"))
        val large = ImageBitmap(16, 16)
        held.hold("/a", large)
        assertSame(large, held.held("/a"))
        assertNull(held.held("/b"))
        assertNull(held.held(null))
    }

    @Test
    fun `the one not drawn for longest goes first`() {
        val held = DecodedPreviews(maxBytes = 2 * tile)
        held.hold("/a", ImageBitmap(8, 8))
        held.hold("/b", ImageBitmap(8, 8))
        held.held("/a")
        held.hold("/c", ImageBitmap(8, 8))

        assertNotNull(held.held("/a"))
        assertNull(held.held("/b"))
        assertNotNull(held.held("/c"))
    }

    @Test
    fun `a picture held twice counts once, and one over the budget is not held`() {
        val held = DecodedPreviews(maxBytes = 2 * tile)
        repeat(5) { held.hold("/a", ImageBitmap(8, 8)) }
        held.hold("/b", ImageBitmap(8, 8))
        held.hold("/big", ImageBitmap(64, 64))

        assertNotNull(held.held("/a"))
        assertNotNull(held.held("/b"))
        assertNull(held.held("/big"))
    }

    /** ⚠⚠ A tab composed again: the cover is there while its read is still under way. */
    @Test
    fun `a cover that comes back is drawn before it is loaded again`() = runComposeUiTest {
        val red = ImageBitmap(16, 16).also { it.asSkiaBitmap().erase(0xFFFF0000.toInt()) }
        val bytes = Image.makeFromBitmap(red.asSkiaBitmap()).encodeToData(EncodedImageFormat.PNG)!!.bytes
        val held = DecodedPreviews()
        var shown by mutableStateOf(true)
        var asks = 0
        setContent {
            TenshuTheme {
                CompositionLocalProvider(LocalDecodedPreviews provides held) {
                    if (shown) {
                        CoverImage(
                            coverPath = "/a", pixelWidth = null, pixelHeight = null,
                            loadPreview = { _, _ -> if (++asks == 1) bytes else awaitCancellation() },
                            modifier = Modifier.size(40.dp).testTag(ALBUM_COVER_TAG),
                        )
                    }
                }
            }
        }
        waitUntil(timeoutMillis = 10_000) { held.held("/a") != null }
        shown = false
        waitForIdle()
        shown = true
        waitForIdle()

        assertEquals(2, asks, "still read again, so a sharper picture replaces it")
        val middle = onNodeWithTag(ALBUM_COVER_TAG).captureToImage().toPixelMap().let { it[it.width / 2, it.height / 2] }
        assertTrue(middle.red > 0.9f && middle.green < 0.1f, "drawn: $middle")
    }

    /** ⚠ An answer of no picture is drawn as none: a picture that is gone is not kept from before. */
    @Test
    fun `a cover whose load answers nothing draws nothing`() = runComposeUiTest {
        val held = DecodedPreviews().apply { hold("/a", ImageBitmap(16, 16).also { it.asSkiaBitmap().erase(0xFFFF0000.toInt()) }) }
        setContent {
            TenshuTheme {
                CompositionLocalProvider(LocalDecodedPreviews provides held) {
                    CoverImage(
                        coverPath = "/a", pixelWidth = null, pixelHeight = null,
                        loadPreview = { _, _ -> null },
                        modifier = Modifier.size(40.dp).testTag(ALBUM_COVER_TAG),
                    )
                }
            }
        }
        waitForIdle()
        val middle = onNodeWithTag(ALBUM_COVER_TAG).captureToImage().toPixelMap().let { it[it.width / 2, it.height / 2] }
        assertTrue(!(middle.red > 0.9f && middle.green < 0.1f), "the old picture is still drawn: $middle")
    }
}
