package org.tenshu.file.proxy

import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.NoOpPreviewCache
import org.tenshu.core.common.proxy.PreviewCache
import org.tenshu.core.common.proxy.executor.OperationImplementation
import org.tenshu.core.file.GetPreview
import org.tenshu.core.file.system.ReplaceSourceFile
import org.tenshu.core.file.system.UploadSourceFile
import org.tenshu.file.proxy.jvm.JvmSourceFileUploadImplementation
import org.tenshu.storage.proxy.StorageCapacityHolder
import org.tenshu.sync.common.SyncBlockEmitterHolder
import org.tenshu.file.proxy.jvm.JvmGetPreviewImplementation
import org.tenshu.file.proxy.jvm.JvmThumbnailLadderRenderer

/**
 * [offeredSourceFiles] is what gives the desktop its `UploadSourceFile` / `ReplaceSourceFile`
 * (`file-streaming-upload.md` D5). ⚠ Null, the default, leaves both ops unimplemented, and a
 * caller that hands over a file by name is refused. The five parameters after it are the
 * upload's own and must be what the common factory is given, or an upload by name differs from
 * one by bytes (no sync emit, no quota, another thumbnail path).
 */
fun jvmFileServiceProxyImplementationFactory(
    id: String,
    fileDatabase: FileDatabase,
    previewCache: PreviewCache = NoOpPreviewCache,
    offeredSourceFiles: OfferedSourceFiles? = null,
    syncBlockEmitterHolder: SyncBlockEmitterHolder? = null,
    deviceId: String? = null,
    storageCapacityHolder: StorageCapacityHolder? = null,
    motionThumbnailRenderer: MotionThumbnailRenderer? = null,
    thumbnailLadderRenderer: ThumbnailLadderRenderer? = null,
): OperationImplementation? {
    fun sourceFile(replaceExisting: Boolean): OperationImplementation? = offeredSourceFiles?.let {
        JvmSourceFileUploadImplementation(
            fileDatabase, it, replaceExisting, syncBlockEmitterHolder, deviceId, storageCapacityHolder,
            motionThumbnailRenderer = motionThumbnailRenderer,
            thumbnailLadderRenderer = thumbnailLadderRenderer,
        )
    }
    return when (id) {
        GetPreview.ID -> JvmGetPreviewImplementation(previewCache, fileDatabase = fileDatabase)
        UploadSourceFile.ID -> sourceFile(replaceExisting = false)
        ReplaceSourceFile.ID -> sourceFile(replaceExisting = true)
        else -> null
    }
}

/**
 * Whether this desktop can take a frame out of a video (Windows and macOS; not Linux), for
 * `fileServiceProxyImplementationFactory(videoStills = …)`.
 */
fun jvmRendersVideoStills(): Boolean = org.tenshu.file.proxy.jvm.JvmVideoPosterExtractor.Default.isAvailable

/**
 * P1a (`media-processing-pipeline-sweep.md` §4.1): the JVM's one-decode still-ladder renderer, for
 * `fileServiceProxyImplementationFactory(thumbnailLadderRenderer = …)`. ⚠ Without it every desktop
 * upload still mints every rung, each from its own full decode — `ThumbnailLadderRendererWiringTest`.
 */
fun jvmThumbnailLadderRenderer(): ThumbnailLadderRenderer = JvmThumbnailLadderRenderer()

/**
 * The desktop `MOTION`-class mint (`photos-video-support.md` §17), for
 * `fileServiceProxyImplementationFactory(motionThumbnailRenderer = …)` — **Windows only**, through
 * Media Foundation; `null` on macOS and Linux, which mint no clip (`ThumbnailClassMinter.canRenderMotion`).
 *
 * ⚠ Decided by the OS, not by probing Media Foundation: a PC whose MF has not started *yet* must still
 * hold a renderer, whose transient answer the backfill retries — a `null` here would read as "this
 * platform cannot" and skip the class for good. ⚠ Omitting it compiles and mints nothing:
 * `MotionThumbnailRendererWiringTest` audits the desktop module.
 */
fun jvmMotionThumbnailRenderer(
    /** One line per mint attempt — minted, declined and why, or not now (Control writes `diagnostics/motion.log`). */
    log: (String) -> Unit = {},
): MotionThumbnailRenderer? =
    if (System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) {
        org.tenshu.file.proxy.jvm.JvmMotionThumbnailRenderer(log = log)
    } else {
        null
    }
