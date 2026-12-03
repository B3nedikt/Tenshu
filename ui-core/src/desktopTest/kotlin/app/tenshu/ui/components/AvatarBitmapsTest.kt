package app.tenshu.ui.components

import androidx.compose.ui.graphics.ImageBitmap
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame

/** [AvatarBitmaps]: what lets [PersonAvatar] draw a photo it decoded before in the first frame. */
class AvatarBitmapsTest {

    @BeforeTest
    @AfterTest
    fun reset() = AvatarBitmaps.clear()

    @Test
    fun `a photo never decoded is unknown`() {
        assertNull(AvatarBitmaps.lookup(byteArrayOf(1, 2, 3)))
    }

    @Test
    fun `equal bytes in a new array find the earlier decode`() {
        // A re-read hands over equal bytes in a new array; that must not decode again.
        val bitmap = ImageBitmap(2, 2)
        AvatarBitmaps.store(byteArrayOf(1, 2, 3), bitmap)

        assertSame(bitmap, AvatarBitmaps.lookup(byteArrayOf(1, 2, 3))?.bitmap)
    }

    @Test
    fun `bytes that did not decode are remembered as such, so they are not tried again`() {
        AvatarBitmaps.store(byteArrayOf(9), null)

        val entry = assertNotNull(AvatarBitmaps.lookup(byteArrayOf(9)), "known, even though it has no bitmap")
        assertNull(entry.bitmap)
    }

    @Test
    fun `the least recently drawn photo is the one evicted`() {
        val first = byteArrayOf(0, 0)
        AvatarBitmaps.store(first, ImageBitmap(1, 1))
        repeat(23) { AvatarBitmaps.store(byteArrayOf(1, it.toByte()), ImageBitmap(1, 1)) }
        // Drawn again, so it is the most recent now.
        assertNotNull(AvatarBitmaps.lookup(first))

        AvatarBitmaps.store(byteArrayOf(2, 0), ImageBitmap(1, 1))

        assertEquals(24, AvatarBitmaps.size)
        assertNotNull(AvatarBitmaps.lookup(first), "recently drawn survives")
        assertNull(AvatarBitmaps.lookup(byteArrayOf(1, 0)), "the oldest untouched one is gone")
    }
}
