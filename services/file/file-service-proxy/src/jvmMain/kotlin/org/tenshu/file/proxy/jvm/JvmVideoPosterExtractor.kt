package org.tenshu.file.proxy.jvm

import app.tenshu.macos.MacVideoFrame
import app.tenshu.windows.MfVideoFrameExtractor
import org.tenshu.file.proxy.motion.MotionClipPlan
import java.awt.image.BufferedImage
import javax.imageio.ImageIO

/**
 * The JVM's video poster frame — the twin of Android's and iOS's `extractVideoPoster`, behind one
 * seam so both thumbnail paths ([JvmGetPreviewImplementation], [JvmThumbnailLadderRenderer]) and
 * their tests share it (`photos-video-support.md` §16).
 *
 * ⚠ **Windows and macOS.** The JVM ships no frame decoder; Windows has Media Foundation
 * ([MfVideoFrameExtractor]) and a Mac has AVFoundation ([MacVideoFrame]). Linux answers
 * [isAvailable] `false`, and the callers keep the behaviour they always had there: serve a poster
 * synced from a device that could mint one, and mint nothing.
 *
 * ⚠⚠ The two read differently. Media Foundation is handed the video as an array ([extract]); a Mac
 * reads the **stored file by its path** ([extractStored], [readsStoredFiles]) and is never handed
 * the bytes, so a video of any size gives a poster there and none of it is held or copied.
 */
internal interface JvmVideoPosterExtractor {

    /** Whether this platform can take a frame out of a video at all. */
    val isAvailable: Boolean

    /**
     * The poster frame of the video [bytes] named [fileName]. The caller scales and encodes a
     * [Poster.Frame] exactly as it does an image, so the artefact is the same one any other
     * JVM-minted still is.
     */
    fun extract(fileName: String, bytes: ByteArray): Poster

    /**
     * Whether a frame comes from the stored file by its path ([extractStored]) and never from an
     * array: [extract] then answers [Poster.Unreadable], and a caller must go by the path.
     */
    val readsStoredFiles: Boolean get() = false

    /**
     * The poster frame of the video stored at [localPath] (`FileDatabase.localPath`), its longest
     * edge at most [maxEdge] and never upscaled. Only where [readsStoredFiles].
     */
    fun extractStored(fileName: String, localPath: String, maxEdge: Int): Poster = Poster.Unreadable

    sealed interface Poster {
        /** The frame, upright, at full size. */
        class Frame(val image: BufferedImage) : Poster

        /**
         * These bytes give no frame here: no decoder for the codec (an iPhone's HEVC without the
         * *HEVC Video Extensions*), no video track, a corrupt file. A decline, as an undecodable
         * image is.
         */
        data object Unreadable : Poster

        /**
         * ⚠ Not now — the extraction ran out of time or memory, or Media Foundation has not started
         * yet. Transient: a mint must report it as a failure
         * to retry ([VideoPosterNotNowException]), never as a decline the backfill keeps for good.
         */
        data object NotNow : Poster
    }

    /** A platform with no frame decoder. */
    object Unavailable : JvmVideoPosterExtractor {
        override val isAvailable: Boolean get() = false
        override fun extract(fileName: String, bytes: ByteArray): Poster = Poster.Unreadable
    }

    /** This machine's extractor: AVFoundation on a Mac, else Media Foundation, which answers for Windows and Linux. */
    object Default : JvmVideoPosterExtractor {
        private val platform: JvmVideoPosterExtractor by lazy { if (MacVideoFrame.isAvailable()) Mac else MediaFoundation }
        override val isAvailable: Boolean get() = platform.isAvailable
        override val readsStoredFiles: Boolean get() = platform.readsStoredFiles
        override fun extract(fileName: String, bytes: ByteArray): Poster = platform.extract(fileName, bytes)
        override fun extractStored(fileName: String, localPath: String, maxEdge: Int): Poster =
            platform.extractStored(fileName, localPath, maxEdge)
    }

    /** A Mac: one frame through AVFoundation, read from the stored file. */
    object Mac : JvmVideoPosterExtractor {
        override val isAvailable: Boolean get() = MacVideoFrame.isAvailable()
        override val readsStoredFiles: Boolean get() = true
        override fun extract(fileName: String, bytes: ByteArray): Poster = Poster.Unreadable

        /**
         * ⚠⚠ The offset cap is [MotionClipPlan.POSTER_OFFSET_US] and the helper halves the length as
         * [MotionClipPlan.posterOffsetUs] does, so a `MOTION` clip another device later mints for
         * this video starts on (near) this still.
         */
        override fun extractStored(fileName: String, localPath: String, maxEdge: Int): Poster =
            when (val result = MacVideoFrame.extract(localPath, MotionClipPlan.POSTER_OFFSET_US, maxEdge)) {
                is MacVideoFrame.Result.Frame -> try {
                    ImageIO.read(result.png.inputStream())?.let { image ->
                        // Opaque RGB, as every other decoded original is: the JPEG encode takes no alpha.
                        val rgb = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
                        val graphics = rgb.createGraphics()
                        try {
                            graphics.drawImage(image, 0, 0, null)
                        } finally {
                            graphics.dispose()
                        }
                        Poster.Frame(rgb)
                    } ?: Poster.NotNow
                } catch (e: OutOfMemoryError) {
                    Poster.NotNow
                }
                MacVideoFrame.Result.Unreadable -> Poster.Unreadable
                MacVideoFrame.Result.NotNow -> Poster.NotNow
            }
    }

    /** Windows: Media Foundation, handed the video as an array. Unavailable anywhere else. */
    object MediaFoundation : JvmVideoPosterExtractor {

        /**
         * ⚠ Anything but [MfVideoFrameExtractor.Availability.UNAVAILABLE]: a Media Foundation that
         * failed to start *for now* must still take the poster path, where [extract] answers
         * [Poster.NotNow] and a mint retries — reported as "no decoder here", every rung would be
         * declined for good.
         */
        override val isAvailable: Boolean
            get() = MfVideoFrameExtractor.availability() != MfVideoFrameExtractor.Availability.UNAVAILABLE

        /**
         * ⚠⚠ The offset is [MotionClipPlan.posterOffsetUs] — Android's and iOS's — so a `MOTION` clip
         * another device later mints for this video starts on (near) this still (D4). Media Foundation
         * lands on the sync frame at or before it; see [MfVideoFrameExtractor.extractFrame].
         */
        override fun extract(fileName: String, bytes: ByteArray): Poster =
            when (
                val outcome = MfVideoFrameExtractor.extractFrame(
                    bytes = bytes,
                    contentType = MfVideoFrameExtractor.contentTypeFor(fileName),
                    positionUsFor = MotionClipPlan::posterOffsetUs,
                )
            ) {
                is MfVideoFrameExtractor.Outcome.Decoded -> try {
                    Poster.Frame(opaqueRgbImage(outcome.frame.width, outcome.frame.height, outcome.frame.argb))
                } catch (e: OutOfMemoryError) {
                    Poster.NotNow
                }
                MfVideoFrameExtractor.Outcome.TryLater -> Poster.NotNow
                is MfVideoFrameExtractor.Outcome.NoCodec, MfVideoFrameExtractor.Outcome.Failed -> Poster.Unreadable
            }
    }
}

/**
 * A poster render that could not happen **now** ([JvmVideoPosterExtractor.Poster.NotNow]), thrown out of
 * a generation call so the mint records a failure it retries rather than a decline it keeps
 * (`ThumbnailClassMinter.Render.Failed` against `Render.Declined`). ⚠ Never thrown on a read, which
 * falls back to a stored class instead.
 */
internal class VideoPosterNotNowException : RuntimeException("the video poster ran out of time; try again later")
