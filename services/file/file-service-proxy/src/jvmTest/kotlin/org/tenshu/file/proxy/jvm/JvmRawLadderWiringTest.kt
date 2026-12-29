package org.tenshu.file.proxy.jvm

import org.tenshu.core.file.GetPreview
import org.tenshu.file.proxy.ThumbnailLadderRenderer
import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The upload's ladder handles a camera raw as the image it now is, and hands the decoder the file's NAME —
 * by which a raw skips `javax.imageio` and goes to the platform codec alone (`JvmImageDecoder`,
 * `desktop-windows-port.md` §3.13). Runs on any JVM: the decoder is a fake.
 */
class JvmRawLadderWiringTest {

    private val rungs = listOf(
        ThumbnailLadderRenderer.Rung(px = 100, format = GetPreview.Params.FORMAT_JPEG, qualities = listOf(null), maxBytes = 1 shl 20),
        ThumbnailLadderRenderer.Rung(px = 32, format = GetPreview.Params.FORMAT_JPEG, qualities = listOf(null), maxBytes = 1 shl 20),
    )

    @Test
    fun aRawIsRenderedFromOneDecodeThatKnowsItsName() {
        val names = mutableListOf<String>()
        val decoder = object : JvmImageDecoder {
            override fun decode(bytes: ByteArray, fileName: String): BufferedImage {
                names += fileName
                return BufferedImage(400, 300, BufferedImage.TYPE_INT_RGB)
            }
        }
        val outcomes = JvmThumbnailLadderRenderer(decoder).render("DSC_0001.NEF", byteArrayOf(1, 2, 3), rungs)
        assertEquals(listOf("DSC_0001.NEF"), names)
        assertEquals(2, outcomes?.size)
        outcomes?.forEach { assertIs<ThumbnailLadderRenderer.Outcome.Encoded>(it) }
    }

    /** Without a raw codec on this machine a raw is declined unread — the decode would only fail. */
    @Test
    fun aRawOnAMachineWithNoRawCodecIsDeclinedUndecoded() {
        val decoder = object : JvmImageDecoder {
            override fun decode(bytes: ByteArray, fileName: String): BufferedImage = error("no decode without a codec")
            override fun decodesCameraRaw() = false
        }
        val outcomes = JvmThumbnailLadderRenderer(decoder).render("IMG_0001.CR3", byteArrayOf(1, 2, 3), rungs)
        assertEquals(listOf<ThumbnailLadderRenderer.Outcome>(ThumbnailLadderRenderer.Outcome.Declined, ThumbnailLadderRenderer.Outcome.Declined), outcomes)
    }

    @Test
    fun aRawNothingHereReadsIsDeclinedAtEveryRung() {
        val decoder = object : JvmImageDecoder {
            override fun decode(bytes: ByteArray, fileName: String): BufferedImage? = null
        }
        val outcomes = JvmThumbnailLadderRenderer(decoder).render("IMG_0001.CR3", byteArrayOf(1, 2, 3), rungs)
        assertEquals(listOf<ThumbnailLadderRenderer.Outcome>(ThumbnailLadderRenderer.Outcome.Declined, ThumbnailLadderRenderer.Outcome.Declined), outcomes)
    }
}
