package app.tenshu.photos.ui.screens.viewer

import app.tenshu.ui.image.ImageCodecAdvice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * [adviceIfHeld], the viewer's "held here, or not downloaded?" question after a page drew nothing.
 */
class AdviceIfHeldTest {

    private val heif: suspend (String) -> ImageCodecAdvice = { ImageCodecAdvice.INSTALL_HEVC_EXTENSIONS }

    @Test
    fun aHeldPhotoGetsTheCodecAdviceAndOneNotHeldGetsNone() = runBlocking {
        assertEquals(ImageCodecAdvice.INSTALL_HEVC_EXTENSIONS, adviceIfHeld("/a.HEIC", { true }, heif))
        assertNull(adviceIfHeld("/a.HEIC", { false }, heif))
    }

    @Test
    fun aFailedProbeReadsAsNotHeld() = runBlocking {
        assertNull(adviceIfHeld("/a.HEIC", { error("Control went away") }, heif))
    }

    /**
     * ⚠⚠ The producer that asks is cancelled when the page's key changes; swallowing that would let it
     * write `Absent` over the state of the producer that replaced it.
     */
    @Test
    fun cancellationIsRethrownNotReadAsNotHeld() {
        assertFailsWith<CancellationException> {
            runBlocking { adviceIfHeld("/a.HEIC", { throw CancellationException("page left") }, heif) }
        }
    }
}
