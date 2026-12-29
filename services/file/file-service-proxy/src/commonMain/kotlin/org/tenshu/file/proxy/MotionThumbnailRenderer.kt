package org.tenshu.file.proxy

/**
 * Mints the `MOTION` thumbnail class (`photos-video-support.md` §4) from a video's bytes — a ~3 s,
 * 256 px, silent H.264/MP4 loop that starts at the poster frame's offset (D4).
 *
 * ⚠⚠ **A platform seam, not an operation.** The still classes are minted through the
 * `GetPreview` op because they *are* previews; a clip is not a bitmap and must never join that
 * ladder (§4.1, `MotionThumbnailClassTest`). Minting it therefore needs its own seam, and a plain
 * injected interface was chosen over a fourth schema operation: it is proxy-internal (an app never
 * touches video — `drive-synced-thumbnails.md` §12.4), it adds nothing to the wire or the
 * `SchemaShapeBaseline`, and a test can hand the upload path a fake.
 *
 * A `null` renderer means *this device does not mint*: everywhere but Android and Windows today
 * (§4.4, §17: iOS is M6, macOS M7, Linux has no frame decoder). A `null` *result* is a decline for
 * this file — a clip the platform cannot decode, an over-cap result after the one retry, a window too
 * short to be a loop (§12.6) — and the backfill keeps it; the tile keeps its static poster.
 *
 * ⚠⚠ A throw is **not** a decline: the minter records it as `Render.Failed`, which the backfill retries.
 * That is the one way to say *not now* (out of time or memory, a codec stack still starting — the
 * Windows renderer's `MotionNotNowException`), and an implementation must not use it for anything else.
 * Nothing here can fail an upload either way: the minter catches both.
 *
 * Wired as an optional constructor argument defaulting to `null` — and with a silent failure
 * mode: omitting it on a production site compiles,
 * runs, and mints nothing. `MotionThumbnailRendererWiringTest` audits the Android module for that.
 */
fun interface MotionThumbnailRenderer {

    /**
     * @param videoBytes the whole uploaded video, in memory (the upload already holds it — the
     *   poster path's `extractVideoPoster` reads the same array).
     * @param maxBytes the hard cap the result must sit under
     *   (`UploadFileImplementation.MAX_MOTION_THUMBNAIL_BYTES`). The bitrate is *derived* from it
     *   (§12.2), so the cap is the input and the bitrate is not chosen.
     * @return the muxed MP4, or `null` for "no motion class for this file".
     */
    fun render(videoBytes: ByteArray, maxBytes: Int): ByteArray?

    /**
     * The same clip made from the video stored at [storedPath], none of it held in memory: what a
     * streamed upload asks, whatever the file's size. `null`, the default, for a renderer that
     * takes an array only; the upload then reads the file whole where it is small enough to.
     */
    fun renderStored(storedPath: String, maxBytes: Int): ByteArray? = null

    /** Whether [renderStored] is this renderer's to answer. */
    val rendersStoredFiles: Boolean get() = false
}
