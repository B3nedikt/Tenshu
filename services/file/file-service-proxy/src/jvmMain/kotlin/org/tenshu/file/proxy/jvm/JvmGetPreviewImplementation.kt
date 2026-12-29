package org.tenshu.file.proxy.jvm

import org.tenshu.file.proxy.StoredThumbnailLadder
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TBoolean
import org.tenshu.core.TByteArray
import org.tenshu.core.TString
import org.tenshu.core.common.impl.TByteArrayDto
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.NoOpPreviewCache
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.PreviewCache
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.common.proxy.executor.SyncOperationImplementation
import org.tenshu.core.common.proxy.executor.read
import org.tenshu.core.common.util.sha256
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.File
import org.tenshu.core.file.ContentId
import org.tenshu.core.schema.propertyRef
import org.tenshu.core.file.FileCategory
import org.tenshu.core.file.Folder
import org.tenshu.core.file.GetData
import org.tenshu.core.file.GetPreview
import org.tenshu.core.file.readMediaMetadata
import org.tenshu.file.proxy.ExifUpright
import org.tenshu.core.file.GetStoredThumbnail
import org.tenshu.core.file.fileCategoryForName
import org.tenshu.core.file.isCameraRawName
import org.tenshu.core.file.isPdf
import org.tenshu.core.file.path
import org.tenshu.core.id
import org.tenshu.core.number.TInteger
import org.tenshu.core.relation.StaticPropertyRelation
import org.apache.pdfbox.Loader
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import java.awt.image.BufferedImage

internal class JvmGetPreviewImplementation(
    private val previewCache: PreviewCache = NoOpPreviewCache,
    /** The full-size decode; a seam so P1a's decode-count test can see how many this path does. */
    private val decoder: JvmImageDecoder = JvmImageDecoder.Default,
    /** A video's poster frame: Media Foundation on Windows, AVFoundation on a Mac, nothing on Linux (`photos-video-support.md` §16, §20). */
    private val videoPoster: JvmVideoPosterExtractor = JvmVideoPosterExtractor.Default,
    /**
     * Where a file's size is read before the file is. ⚠ Null (a narrowed harness) decodes at any
     * size, and one above an array's limit then fails in the read.
     */
    private val fileDatabase: FileDatabase? = null,
    /** The decode budget of `file-streaming-upload.md` D4: nothing larger is read whole here. */
    private val maxDecodeBytes: Long = MAX_DECODE_BYTES,
) : SyncOperationImplementation {

    @Suppress("UNCHECKED_CAST")
    override fun <T : Data?> execute(
        sessionContext: SessionContext,
        operationContext: OperationContext?,
        implementationFactory: OperationImplementationFactory,
        caller: Any?,
        params: Map<String, Data>?
    ): T {
        val width: TInteger = params.read(GetPreview.Params.WIDTH)
        val height: TInteger = params.read(GetPreview.Params.HEIGHT)
        // FORMAT is optional (drive-synced-thumbnails.md Q1) — absent ⇒ PNG up to the hero rung's
        // edge and JPEG above it (§17.6), so a viewer asking for a retina-sized render is not
        // shipped megabytes of PNG. `read` would NPE on absence, so look it up null-safely.
        val format: String =
            (params?.get(GetPreview.Params.FORMAT) as? TString)?.get()
                ?: GetPreview.Params.defaultFormatFor(maxOf(width.get(), height.get()).toInt())

        val file = caller as? Composite
            ?: error("Caller must be a Composite")

        // Absent ⇒ read semantics. Looked up null-safely for the same reason FORMAT is:
        // `params.read` NPEs on an absent optional.
        val generateFresh: Boolean =
            (params?.get(GetPreview.Params.GENERATE_FRESH) as? TBoolean)?.get() ?: false
        // D-17: this caller holds the original and would rather have it rendered than a rung stretched
        // to it (`drive-xxlarge-thumbnail-rung.md` §4.2). A *covering* rung still wins.
        val preferOriginal: Boolean =
            (params?.get(GetPreview.Params.PREFER_ORIGINAL) as? TBoolean)?.get() ?: false

        // Absent ⇒ ImageIO's own default. Null-safe for the same reason again.
        val quality: Int? = (params?.get(GetPreview.Params.QUALITY) as? TInteger)?.get()?.toInt()

        return getPreview(
            sessionContext = sessionContext,
            file = file,
            generateFresh = generateFresh,
            preferOriginal = preferOriginal,
            width = width.get().toInt(),
            height = height.get().toInt(),
            format = format,
            quality = quality,
        ) as T
    }

    private fun getPreview(
        sessionContext: SessionContext,
        file: Composite,
        generateFresh: Boolean,
        preferOriginal: Boolean,
        width: Int,
        height: Int,
        format: String,
        quality: Int?,
    ): TByteArray? {
        // The caller is a plain `File` composite at upload (File.create) and an
        // `Entity<File>` on a File.Preview read — read the path from whichever shape
        // applies (mirrors AndroidGetPreviewImplementation). A bare `File` previously
        // fell through to "" here, which silently disabled the video/PDF branches at
        // upload (the path-derived category was always Other).
        val filePath = when (file) {
            is Entity<*> -> @Suppress("UNCHECKED_CAST") (file as Entity<out File>).path.get()
            is File -> file.path.get()
            else -> ""
        }
        val fileName = filePath.substringAfterLast('/')
        val typeId = if (file is Entity<*>) file.type.get() else file.id
        if (typeId == Folder.ID) {
            return null
        }

        // A LIST-class read (≤ 100 px — a Files-row render) on a stored entity is
        // served straight from the eager-synced stored thumbnail when one exists:
        // the compute path below reads + decrypts the ENTIRE file via `GetData`
        // and sha256s the bytes just to build the preview-cache key — ~15 ms/row,
        // which made a 60-row Files page cost ~900 ms proxy-side (the 2k-folder
        // slowness). ⚠⚠ This branch was previously gated on `file is Entity<*>`, which is
        // NEVER true — `ReferenceResolver` unwraps entities before invoking an operation — so
        // the optimisation described above has never actually run. It is gated on the explicit
        // `generateFresh` param now, which is what the guard always meant; larger requests (details
        // view) keep computing sharp previews from local bytes. Mirrors
        // AndroidGetPreviewImplementation.
        val requestedMaxEdge = maxOf(width, height)
        val isVideo = fileCategoryForName(fileName) == FileCategory.Video
        // Whether this device can mint a video's poster itself: Windows (Media Foundation) or a Mac (AVFoundation).
        // ⚠ Lazy: the first probe starts Media Foundation (up to seconds on a cold boot), and a read a
        // stored class answers must not wait for it.
        val rendersVideo by lazy(LazyThreadSafetyMode.NONE) { isVideo && videoPoster.isAvailable }

        // §12.5 D-2: a stored class that covers this request to within `GetStoredThumbnail.COVER_TOLERANCE` beats
        // reading the whole file — which below means decrypting every byte and sha256-ing it just
        // to build a cache key, and on a byte-less device means the caller fetching the original
        // first. ⚠ `Entity` callers only: the upload-time generation path (a bare `File` via
        // `renderThumbnail`) must always compute fresh, or a class could be minted from an older
        // class and the ladder would quietly re-encode itself downhill.
        if (!generateFresh && requestedMaxEdge > LIST_THUMBNAIL_PX) {
            coveringStoredThumbnail(sessionContext, file, requestedMaxEdge, allowStretch = !preferOriginal)?.let { return it }
        }

        if (!generateFresh && requestedMaxEdge <= LIST_THUMBNAIL_PX) {
            storedThumbnail(sessionContext, file, requestedMaxEdge)?.let { return it }
            // No stored class and no compute path that could succeed (not an image/PDF, and not a
            // video this device can take a frame from): skip the full-byte read, show the icon.
            if (!isPdf(fileName) && fileCategoryForName(fileName) != FileCategory.Image && !rendersVideo) {
                return null
            }
        }

        // The JVM ships no video frame decoder (FFmpeg is out of scope — drive-content-preview.md
        // §5); Windows and macOS have their own ([videoPoster]). Elsewhere, serve any stored
        // poster synced from a device that can mint one instead of attempting an image decode that
        // would just fail to null — on a read. A generation call gets null: this device has nothing
        // to render (`storedFallback`).
        if (isVideo && !rendersVideo) {
            return storedFallback(sessionContext, file, generateFresh, requestedMaxEdge = maxOf(width, height))
        }

        // ⚠ A read of a video this device recently failed to take a frame from does not read and hash
        // the whole clip again: a list or a grid binds the same rows over and over, and a video is
        // hundreds of megabytes where an undecodable image is a few. A generation call always tries.
        val videoKey = if (isVideo && !generateFresh) contentIdOf(sessionContext, file) else null
        if (videoKey != null && UnreadableVideos.contains(videoKey)) {
            return storedFallback(sessionContext, file, generateFresh, requestedMaxEdge = maxOf(width, height))
        }

        // ⚠⚠ A Mac takes the frame from the stored file by its path. Before the size gate and the
        // whole-file read below, neither of which applies: nothing of the video is held here.
        if (isVideo && videoPoster.readsStoredFiles) {
            return storedVideoPreview(sessionContext, file, filePath, generateFresh, width, height, format, quality)
        }

        // ⚠ A camera raw on a machine with no codec for it (Linux; Windows without the Raw Image
        // Extension) is not read at all: decrypting and hashing a 25–60 MB file on every list bind, only to
        // fail the decode, is what this branch exists to avoid. It shows any class another device minted.
        if (isCameraRawName(fileName) && !decoder.decodesCameraRaw()) {
            return storedFallback(sessionContext, file, generateFresh, requestedMaxEdge = maxOf(width, height))
        }

        // `GetData` returns null when this file's bytes aren't on the device yet
        // (`File.Data` is `Syncable(OnDemand)` — synced metadata, no bytes until
        // opened). No bytes → we can't *compute* a preview, so a read falls back to the
        // smallest stored thumbnail class that satisfies the request (LIST/LARGE).
        // This makes `File.Preview` the single "best available preview" API — the
        // byte-less / stored-thumbnail-class selection lives here in the resolver,
        // not in the consumer (drive-synced-thumbnails.md §10.1 / §10.2).
        // ⚠⚠ Before the read below, which holds the whole file: an upload is streamed into the
        // store at any size, and every decoder here takes an array. A file over the budget shows
        // what was stored for it, as a byte-less one does.
        // ⚠⚠ A mint is failed, not declined: a decline is recorded for good by whoever asked
        // (the view mint), and this file is not unrenderable, only too large to render this way.
        if ((fileDatabase?.fileSize(filePath) ?: 0L) > maxDecodeBytes) {
            check(!generateFresh) { "a file over the decode budget is not rendered here" }
            return storedFallback(sessionContext, file, generateFresh, requestedMaxEdge = maxOf(width, height))
        }

        val bytes = sessionContext.execute<TByteArray?>(
            operationId = GetData.ID,
            caller = file
        )?.get()

        if (bytes == null || bytes.isEmpty()) {
            return storedFallback(sessionContext, file, generateFresh, requestedMaxEdge = maxOf(width, height))
        }

        // Cache lookup keyed by content + requested dimensions (+ format and quality, since the
        // encoded bytes differ by both). Hit → cheap byte read, no
        // decode/scale/encode work; miss → fall through to the generate path below,
        // persist on success. See `PreviewCache` KDoc + tech-debt entry "File
        // Previews Are Regenerated From the Full File on Every Access".
        // ⚠ The orientation is part of the key: renders are upright now (`ExifUpright`), and the
        // unturned ones cached before 2026-11-01 would otherwise be served for good.
        // A video's frame comes back upright from its own track rotation (`MfVideoFrameExtractor`), so
        // it has no EXIF turn to key on — as on Android.
        val orientation = if (isPdf(fileName) || isVideo) null else readMediaMetadata(bytes).orientation
        val contentHash = cacheKey(sha256(bytes).toHexString(), format, quality, orientation)
        previewCache.get(contentHash, width, height)?.let { cached ->
            println("JVM Proxy -> Preview cache hit for $fileName (${width}x${height}, $format)")
            return TByteArrayDto(cached)
        }
        println("JVM Proxy -> Preview cache miss, generating preview for $fileName (${width}x${height}, $format)")

        return try {
            // A PDF's "preview" is its first page rasterised to a bitmap
            // (drive-content-preview.md §4 Phase 2b); everything downstream (scale +
            // encode) is identical to an image. If the render fails (corrupt /
            // password-protected) a read falls back to any stored thumbnail, same as a
            // byte-less file, rather than failing the best-effort thumbnail render.
            // A video's "preview" is its poster frame, run through the same scale + encode path; a
            // frame that cannot be taken (no codec for it here, a corrupt file) falls back like a PDF.
            val originalImage = if (isPdf(fileName)) {
                renderPdfFirstPage(bytes, maxEdge = maxOf(width, height))
                    ?: return storedFallback(sessionContext, file, generateFresh, requestedMaxEdge = maxOf(width, height))
            } else if (isVideo) {
                when (val poster = videoPoster.extract(fileName, bytes)) {
                    is JvmVideoPosterExtractor.Poster.Frame -> poster.image
                    JvmVideoPosterExtractor.Poster.Unreadable -> {
                        videoKey?.let(UnreadableVideos::remember)
                        return storedFallback(sessionContext, file, generateFresh, requestedMaxEdge = maxOf(width, height))
                    }
                    // ⚠⚠ A generation call throws, so the mint records a failure it retries — a null
                    // here would be a decline the backfill keeps for good. A read just falls back.
                    JvmVideoPosterExtractor.Poster.NotNow ->
                        if (generateFresh) {
                            throw VideoPosterNotNowException()
                        } else {
                            return storedFallback(sessionContext, file, generateFresh, requestedMaxEdge = maxOf(width, height))
                        }
                }
            } else {
                decoder.decode(bytes, fileName) ?: return null
            }

            val (outWidth, outHeight) = JvmThumbnailRaster.fitWithin(
                originalImage.width, originalImage.height, width, height,
            ) ?: return null
            val resizedImage = JvmThumbnailRaster.scale(originalImage, outWidth, outHeight)

            // `resizedImage` is TYPE_INT_RGB (no alpha), which JPEG requires — so a
            // JPEG encode is safe here without a colour-model conversion. JPEG keeps
            // a 256 px photo well under the LARGE cap where PNG would not (Q1).
            val previewBytes = JvmThumbnailRaster.encode(resizedImage, format, quality) ?: return null

            // Best-effort persist. `put` returns false (size cap, IO) silently —
            // the caller still serves the generated bytes; only future warm
            // reads lose the cache benefit.
            previewCache.put(contentHash, width, height, previewBytes)

            TByteArrayDto(previewBytes)
        } catch (e: VideoPosterNotNowException) {
            throw e
        } catch (e: InterruptedException) {
            // A cancellation (the extractor's wait was interrupted): never a null a mint would keep as a decline.
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /**
     * A video's preview where the frame is read from the stored file ([JvmVideoPosterExtractor.readsStoredFiles]).
     *
     * ⚠ No bytes are in hand to hash, so the preview cache is keyed by the stored file's size and
     * write time beside the content id: a row can name content this device does not hold yet, or no
     * longer, and the id alone would file the frame of one version under another. Only on a read.
     *
     * ⚠⚠ A generation call for a file that is not here fails, it does not decline: a file moved
     * between the backfill's walk and its render would otherwise be declined for good under a
     * content id the move keeps.
     */
    private fun storedVideoPreview(
        sessionContext: SessionContext,
        file: Composite,
        filePath: String,
        generateFresh: Boolean,
        width: Int,
        height: Int,
        format: String,
        quality: Int?,
    ): TByteArray? {
        val maxEdge = maxOf(width, height)
        fun fallback() = storedFallback(sessionContext, file, generateFresh, requestedMaxEdge = maxEdge)
        val localPath = fileDatabase?.localPath(filePath)
            ?: if (generateFresh) throw VideoPosterNotNowException() else return fallback()
        val contentId = if (generateFresh) null else contentIdOf(sessionContext, file)
        val cacheHash = contentId?.let {
            val version = "${fileDatabase.fileSize(filePath)}:${fileDatabase.lastModifiedMs(filePath)}"
            cacheKey("video:$it:$version", format, quality, orientation = null)
        }
        cacheHash?.let { previewCache.get(it, width, height) }?.let { return TByteArrayDto(it) }
        return try {
            val frame = when (val poster = videoPoster.extractStored(filePath.substringAfterLast('/'), localPath, maxEdge)) {
                is JvmVideoPosterExtractor.Poster.Frame -> poster.image
                JvmVideoPosterExtractor.Poster.Unreadable -> {
                    contentId?.let(UnreadableVideos::remember)
                    return fallback()
                }
                // ⚠⚠ As for a frame from an array: a mint must fail, not decline. ⚠ A read is not
                // repeated on every bind of the row: each try is a process.
                JvmVideoPosterExtractor.Poster.NotNow ->
                    if (generateFresh) {
                        throw VideoPosterNotNowException()
                    } else {
                        contentId?.let(UnreadableVideos::remember)
                        return fallback()
                    }
            }
            val (outWidth, outHeight) = JvmThumbnailRaster.fitWithin(frame.width, frame.height, width, height) ?: return null
            val previewBytes = JvmThumbnailRaster.encode(JvmThumbnailRaster.scale(frame, outWidth, outHeight), format, quality)
                ?: return null
            cacheHash?.let { previewCache.put(it, width, height, previewBytes) }
            TByteArrayDto(previewBytes)
        } catch (e: VideoPosterNotNowException) {
            throw e
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** The file's content id — what identifies these bytes across renames — or `null` when it has none. */
    private fun contentIdOf(sessionContext: SessionContext, file: Composite): String? = runCatching {
        (sessionContext.resolveProperty(file, propertyRef(File.ContentId.id)) as? TString)?.get()
    }.getOrNull()?.takeIf { it.isNotEmpty() }

    /**
     * Videos whose frame this process could not take, by content id, each for [UNREADABLE_FOR_MS] —
     * long enough to spare a scrolling list, short enough that installing the *HEVC Video Extensions*
     * is seen without a restart. Bounded, oldest first out.
     */
    internal object UnreadableVideos {
        private const val UNREADABLE_FOR_MS = 10 * 60_000L
        private const val CAPACITY = 512

        private val until = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > CAPACITY
        }

        @Synchronized
        fun remember(contentId: String) {
            until[contentId] = System.nanoTime() + UNREADABLE_FOR_MS * 1_000_000
        }

        @Synchronized
        fun contains(contentId: String): Boolean {
            val deadline = until[contentId] ?: return false
            if (System.nanoTime() - deadline < 0) return true
            until.remove(contentId)
            return false
        }

        @Synchronized
        fun clear() = until.clear()
    }

    /**
     * The stored class to show when this device cannot render [file] itself: no bytes here, no
     * decoder for it, or a render that failed.
     *
     * ⚠⚠ **Never on a generation call** — [generateFresh] answers `null`. `ThumbnailClassMinter.renderStill`
     * stores whatever a generation call returns under the class it asked for, so a stored class
     * served here is re-published under that name: a desktop's backfill stored a video's 256 px
     * `LARGE` poster as its `XLARGE`, and a replace that could not render re-stored the previous
     * content's classes as the new content's (`GenerateFreshNeverServesStoredClassesTest`).
     */
    private fun storedFallback(
        sessionContext: SessionContext,
        file: Composite,
        generateFresh: Boolean,
        requestedMaxEdge: Int,
    ): TByteArray? = if (generateFresh) null else storedThumbnail(sessionContext, file, requestedMaxEdge)

    /**
     * Resolve the best stored thumbnail **class** for this byte-less file at the
     * given [requestedMaxEdge] (the larger of the requested width/height). Picks the
     * smallest class that covers the request, falling back to any available class
     * (drive-synced-thumbnails.md §10.2):
     *
     *  - request larger than the `LIST` size (100 px) **and** a `LARGE` is stored
     *    → return `LARGE` (sharp; an upscaled `LIST` would be blurry);
     *  - else if `LIST` is stored → `LIST`;
     *  - else if `LARGE` is stored → `LARGE`;
     *  - else `null` (→ category icon — non-image / pre-feature file).
     *
     * Stored value properties are **not** inline on the entity composite the caller
     * hands us (they materialise via `select`/`relations`, not `entity.get` —
     * drive-synced-thumbnails.md §9), so we resolve each via
     * [SessionContext.resolveProperty], the same read path `SelectImplementation`
     * drives for a projected `relations(...)`.
     */
    private fun storedThumbnail(
        sessionContext: SessionContext,
        file: Composite,
        requestedMaxEdge: Int,
    ): TByteArray? = StoredThumbnailLadder.best(requestedMaxEdge) { property ->
        resolveStoredClass(sessionContext, file, property)
    }

    /**
     * The stored class to serve **instead of reading the whole file**, or null if none is good
     * enough (`drive-synced-thumbnails.md` §12.5 D-2).
     *
     * ⚠⚠ Without this rule the class below is useless at exactly the size it exists for. The
     * ordinary rule is *smallest class that **satisfies** the request*, and `XLARGE` is deliberately
     * 1024 px while a retina desktop hero asks for ~1680 — so the resolver would step straight past
     * it to the compute-from-bytes path, which on a byte-less device means the client fetching the
     * entire original. The trade is therefore stated rather than implied: **never read a whole file
     * to satisfy a request a stored class covers to within [GetStoredThumbnail.COVER_TOLERANCE].**
     *
     * ⚠ A class capped at N px is smaller than N only when the *source* was — in which case the
     * original could not have done better either. So the only thing this rule can cost is one
     * JPEG re-encode's worth of quality, never resolution.
     *
     * ⚠⚠ The tolerance buys off a whole-file read; it does not license serving the hero class to
     * everyone. A 256 px tile served `XLARGE` costs ~139 KB against `LARGE`'s ~15 KB for a
     * difference it cannot render — so the smallest covering class wins, and only the band `LARGE`
     * cannot cover reaches the tolerance.
     */
    private fun coveringStoredThumbnail(
        sessionContext: SessionContext,
        file: Composite,
        requestedMaxEdge: Int,
        allowStretch: Boolean,
    ): TByteArray? = StoredThumbnailLadder.covering(requestedMaxEdge, allowStretch = allowStretch) { property ->
        resolveStoredClass(sessionContext, file, property)
    }

    /**
     * Read one stored thumbnail class for [file] — **whatever is local**, never a fetch.
     * `null` means "not on this device", which callers already treat as "no thumbnail".
     * A proxy-side resolver cannot fetch an OnDemand property; see [SyncStrategy.OnDemand].
     */
    private fun resolveStoredClass(
        sessionContext: SessionContext,
        file: Composite,
        property: org.tenshu.core.relation.Property.Dynamic<TByteArray>,
    ): TByteArray? {
        // ⚠⚠ Never throws. Resolving a class reaches `GetStoredThumbnail`, which reads the file's
        // `contentId` through the property resolver — and that raises "Data of type tenshu/file …
        // not found" for a caller with no entity row, rather than answering null. `File.Preview`'s
        // whole contract is *best available*: a missing stored class must degrade to the next rung,
        // never fail the preview. This surfaced the moment the short-circuits above stopped being
        // dead code — they had been gated on a condition that was never true, so nothing had ever
        // resolved a class on this path before.
        return runCatching {
            val relation = property.selector() as org.tenshu.core.relation.DynamicPropertyRelation
            val resolved = sessionContext.resolveDynamicProperty(file, relation.reference, relation.params)
            property.decode(resolved)
        }.getOrNull()
    }

    /**
     * Rasterise the **first page** of a PDF [bytes] to a [BufferedImage] via PDFBox,
     * for the thumbnail render. Renders at a width of at least [maxEdge] (so the
     * downstream downscale stays sharp) and at most [MAX_PDF_RENDER_PX] (to bound
     * memory), defaulting toward the page's natural point width. `ImageType.RGB`
     * paints a white background, which is what a PDF page expects. Returns `null` on
     * any failure (corrupt, encrypted, empty) — the caller then falls back to a
     * stored thumbnail. Best-effort: it must never throw out of here.
     */
    private fun renderPdfFirstPage(bytes: ByteArray, maxEdge: Int): BufferedImage? = try {
        Loader.loadPDF(bytes).use { document ->
            if (document.numberOfPages < 1) {
                null
            } else {
                val pageWidthPt = document.getPage(0).cropBox.width
                if (pageWidthPt <= 0f) {
                    null
                } else {
                    val lo = maxEdge.coerceIn(1, MAX_PDF_RENDER_PX)
                    val renderWidthPx = pageWidthPt.toInt().coerceIn(lo, MAX_PDF_RENDER_PX)
                    val scale = renderWidthPx / pageWidthPt
                    PDFRenderer(document).renderImage(0, scale, ImageType.RGB)
                }
            }
        }
    } catch (e: Throwable) {
        null
    }

    /** ⚠ A turned render carries `:upright` — see the call site. An unturned picture keeps its key. */
    private fun cacheKey(contentHash: String, format: String, quality: Int?, orientation: Int?): String {
        val key = when {
            format == GetPreview.Params.FORMAT_PNG -> contentHash
            quality == null -> "$contentHash:$format"
            else -> "$contentHash:$format:q$quality"
        }
        return if (ExifUpright.isIdentity(orientation)) key else "$key:upright"
    }

    private companion object {
        /** Longest edge of the `LIST` thumbnail class — the smallest-class boundary. */
        const val LIST_THUMBNAIL_PX = GetStoredThumbnail.LIST_PX

        /** Upper bound on the PDF first-page raster width (px), to cap memory. */
        const val MAX_PDF_RENDER_PX = 2048

        /** The upload's own budget, so a file it made no still from is not decoded here either. */
        const val MAX_DECODE_BYTES: Long = org.tenshu.file.impl.UploadFileImplementation.DERIVED_FROM_WHOLE_FILE_MAX_BYTES
    }
}
