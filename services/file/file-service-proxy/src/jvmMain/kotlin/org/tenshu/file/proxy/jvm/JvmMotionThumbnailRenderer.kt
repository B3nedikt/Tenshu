package org.tenshu.file.proxy.jvm

import app.tenshu.windows.MfH264Mp4Writer
import app.tenshu.windows.MfVideoFrameExtractor
import app.tenshu.windows.MfVideoFrameExtractor.Decode
import org.tenshu.file.proxy.MotionThumbnailRenderer
import org.tenshu.file.proxy.motion.FrameDecimator
import org.tenshu.file.proxy.motion.MotionClipPlan
import org.tenshu.file.proxy.motion.MotionSize
import org.tenshu.file.proxy.motion.MotionWindow
import org.tenshu.file.proxy.motion.YuvFrame
import org.tenshu.file.proxy.motion.YuvPlaneScaler

/**
 * The Windows `MOTION`-class mint (`photos-video-support.md` §17) — Android's
 * `AndroidMotionThumbnailRenderer` with Media Foundation in place of `MediaCodec`, and **the same
 * clip**: every number and rule that is not a codec call is the shared [MotionClipPlan],
 * [FrameDecimator] and [YuvPlaneScaler], so the two platforms cannot drift on window, frame rate,
 * size, rotation or bitrate.
 *
 * - **Decode** ([MfVideoFrameExtractor.decodeNv12]): NV12 from the key frame at or before the
 *   poster offset ([MotionClipPlan.seekTargetUs]); the window is re-derived from that frame's real
 *   time ([MotionClipPlan.windowFrom]), so the clip's first frame is the Windows poster's (D4).
 * - **Scale and rotate** each kept frame into packed I420 with [YuvPlaneScaler], the track's
 *   rotation baked into the pixels, exactly as on Android.
 * - **Encode** ([MfH264Mp4Writer]): H.264 Main in MP4, in memory, at [MotionClipPlan.targetBitrateBps],
 *   with Android's one proportional retry ([MotionClipPlan.retryBitrateBps]) when it overshoots.
 *
 * ⚠⚠ **Two kinds of "no".** A clip this PC cannot make (no codec — an iPhone's HEVC without the *HEVC
 * Video Extensions* — no video track, a corrupt file, too short for a loop, over the cap after the
 * retry, or **past the decode or encode budget**, as Android declines on the same budgets) answers
 * `null`: a decline the backfill keeps. A clip it cannot make **now** (out of memory, Media Foundation
 * not started yet) throws [MotionNotNowException], which the minter records as `Render.Failed` and
 * retries. ⚠ The budget is a decline on purpose: a file that is simply too slow for this PC would
 * otherwise spend the whole budget again on every backfill tick, for ever.
 *
 * The seam hands over bytes without a name, so the container is named from the bytes
 * ([MfVideoFrameExtractor.contentTypeOf]): a memory stream has no extension for Media Foundation to
 * find a WebM or Matroska handler by.
 */
internal class JvmMotionThumbnailRenderer(
    private val decodeTimeoutMs: Long = DECODE_TIMEOUT_MS,
    private val encodeTimeoutMs: Long = ENCODE_TIMEOUT_MS,
    /** One line per attempt; see [render]. */
    private val log: (String) -> Unit = {},
) : MotionThumbnailRenderer {

    /**
     * ⚠ Every attempt logs exactly one line — a decline included, and a decline says why — as
     * Android's does (§14.9's rule): a packaged Windows Control has no stdout, so [log] is the device
     * pass's only instrument (`diagnostics/motion.log`, wired by Control's desktop module).
     */
    override fun render(videoBytes: ByteArray, maxBytes: Int): ByteArray? {
        val startedAt = System.nanoTime()
        fun elapsedMs() = (System.nanoTime() - startedAt) / 1_000_000
        var declined = "no reason recorded"
        val result = try {
            run attempt@{
                val clip = decode(videoBytes) { declined = it } ?: return@attempt null
                val bitrate = MotionClipPlan.targetBitrateBps(maxBytes)
                var encoded = encode(clip, bitrate) { declined = it } ?: return@attempt null
                if (encoded.size > maxBytes) {
                    encoded = encode(clip, MotionClipPlan.retryBitrateBps(bitrate, encoded.size, maxBytes)) { declined = it }
                        ?: return@attempt null
                }
                if (encoded.size > maxBytes) declined = "${encoded.size} B over the $maxBytes B cap after the retry"
                encoded.takeIf { it.size <= maxBytes }?.also {
                    log("motion clip minted: ${it.size} B, ${clip.frames.size} frames at ${clip.size.width}x${clip.size.height}, ${elapsedMs()} ms")
                }
            }
        } catch (e: MotionNotNowException) {
            log("motion clip not now (retried later): ${e.message}, ${elapsedMs()} ms")
            throw e
        }
        if (result == null) log("motion clip declined: $declined, ${elapsedMs()} ms")
        return result
    }

    private class DecodedClip(val size: MotionSize, val frames: List<YuvFrame>)

    private fun decode(videoBytes: ByteArray, decline: (String) -> Unit): DecodedClip? {
        var window: MotionWindow? = null
        var decimator: FrameDecimator? = null
        var size: MotionSize? = null
        var sourceSize: Pair<Int, Int>? = null
        val frames = ArrayList<YuvFrame>(MotionClipPlan.FRAME_RATE * 3 + 4)
        var refused = false
        val outcome = MfVideoFrameExtractor.decodeNv12(
            bytes = videoBytes,
            contentType = MfVideoFrameExtractor.contentTypeOf(videoBytes),
            timeoutMs = decodeTimeoutMs,
            seekUsFor = MotionClipPlan::seekTargetUs,
        ) { track, timestampUs, frame ->
            // The window starts on the first frame decoded: the key frame the seek landed on.
            val plan = decimator ?: run {
                window = MotionClipPlan.windowFrom(timestampUs, track.durationUs)
                    ?: return@decodeNv12 false.also { refused = true }
                FrameDecimator(window!!).also { decimator = it }
            }
            if (plan.isPast(timestampUs)) return@decodeNv12 false
            if (plan.keeps(timestampUs)) {
                val nv12 = frame()
                val rotation = MotionClipPlan.normaliseRotation(track.rotationDegrees)
                val target = size ?: MotionClipPlan.outputSize(nv12.width, nv12.height, rotation)
                    ?.also { size = it; sourceSize = nv12.width to nv12.height }
                    ?: return@decodeNv12 false.also { refused = true }
                // A mid-stream size change is not something a 3 s loop needs to survive.
                if (sourceSize == nv12.width to nv12.height) {
                    frames += scaled(nv12, target, rotation, plan.relativeUs(timestampUs))
                }
            }
            true
        }
        when (outcome) {
            Decode.TryLater -> throw MotionNotNowException()
            // ⚠ A decline, kept: installing the HEVC extension later does not re-mint these clips. As a
            // not-now, the backfill would re-read every such video on every tick, never complete, and spend
            // its per-run file budget on them ahead of files it can mint (§17.8).
            is Decode.NoCodec -> return null.also { decline("no decoder here for ${outcome.videoFormat ?: "this container"}") }
            Decode.Failed -> return null.also { decline("not a video this PC reads (no video track, or corrupt)") }
            Decode.OutOfTime -> return null.also { decline("decode past its $decodeTimeoutMs ms budget") }
            is Decode.Done -> Unit
        }
        if (refused) return null.also { decline("no window worth a loop from the first key frame") }
        val clipSize = size ?: return null.also { decline("no frame decoded in the window") }
        // ⚠⚠ The floor, on what DECODED — MotionClipPlan.storesAsLoop, as on Android (§14.9).
        val spanUs = if (frames.isEmpty()) 0L else frames.last().presentationUs - frames.first().presentationUs
        if (!MotionClipPlan.storesAsLoop(frames.size, spanUs)) {
            return null.also { decline("decoded ${frames.size} frames spanning $spanUs us — not a loop") }
        }
        return DecodedClip(clipSize, frames)
    }

    private fun scaled(nv12: MfVideoFrameExtractor.Nv12Frame, size: MotionSize, rotation: Int, presentationUs: Long): YuvFrame {
        val frame = YuvFrame(width = size.width, height = size.height, presentationUs = presentationUs)
        YuvPlaneScaler.scale(
            src = nv12.data, srcOffset = 0, srcLength = nv12.uvOffset,
            srcWidth = nv12.width, srcHeight = nv12.height, rowStride = nv12.width, pixelStride = 1,
            dstWidth = frame.width, dstHeight = frame.height, rotationDegrees = rotation,
            dst = frame.data, dstOffset = frame.yOffset,
        )
        // NV12's chroma is one plane of U, V pairs: U at even bytes, V at odd, pixel stride 2.
        for ((plane, at) in listOf(0 to frame.uOffset, 1 to frame.vOffset)) {
            YuvPlaneScaler.scale(
                src = nv12.data, srcOffset = nv12.uvOffset + plane, srcLength = nv12.data.size - nv12.uvOffset - plane,
                srcWidth = nv12.chromaWidth, srcHeight = nv12.chromaHeight, rowStride = nv12.uvRowBytes, pixelStride = 2,
                dstWidth = frame.chromaWidth, dstHeight = frame.chromaHeight, rotationDegrees = rotation,
                dst = frame.data, dstOffset = at,
            )
        }
        return frame
    }

    private fun encode(clip: DecodedClip, bitrateBps: Int, decline: (String) -> Unit): ByteArray? =
        when (
            val outcome = MfH264Mp4Writer.encode(
                frames = clip.frames.map { MfH264Mp4Writer.I420Frame(it.data, it.presentationUs) },
                width = clip.size.width,
                height = clip.size.height,
                frameRate = MotionClipPlan.FRAME_RATE,
                bitrateBps = bitrateBps,
                timeoutMs = encodeTimeoutMs,
            )
        ) {
            is Decode.Done -> outcome.value
            Decode.TryLater -> throw MotionNotNowException()
            Decode.OutOfTime -> null.also { decline("encode past its $encodeTimeoutMs ms budget") }
            is Decode.NoCodec, Decode.Failed -> null.also { decline("the H.264 encoder refused ${clip.size.width}x${clip.size.height} at $bitrateBps bps") }
        }

    companion object {
        /** Android's budgets (`AndroidMotionThumbnailRenderer`): a stalled codec must not stall an upload. */
        const val DECODE_TIMEOUT_MS = 30_000L
        const val ENCODE_TIMEOUT_MS = 15_000L
    }
}

/**
 * A `MOTION` mint that could not happen **now** — out of memory, or Media Foundation not started yet. Thrown out of [MotionThumbnailRenderer.render] on purpose: the minter turns a throw into
 * `Render.Failed`, which the backfill retries, where `null` would be a decline it keeps for good.
 */
internal class MotionNotNowException : RuntimeException("the motion clip could not be made now; try again later")
