@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package org.tenshu.sdk.ios

import kotlinx.cinterop.allocArrayOf
import kotlinx.cinterop.memScoped
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.Foundation.NSData
import platform.Foundation.create

/**
 * List-row thumbnails for Drive-on-iOS (ios-drive-parity.md P4e). Opening a file is
 * [DriveFileViewerSurface]'s: the same `FilePreviewViewModel` as Android and desktop.
 */
object DrivePreviewSurface {

    /**
     * P4e gap #2 — the small **list-row** thumbnail for the file at [path], as `NSData`
     * (bridged to Swift `Data`) so `UIImage(data:)` renders it directly. Unlike the
     * full-open path ([DriveFileViewerSurface]) (multi-MB → temp file, kept off
     * the SKIE byte bridge), a LIST thumbnail is a few KB, so it crosses as `NSData`
     * exactly like S7's ≤256 KiB ranges. Delegates to the shared per-row loader
     * (`FilesRepository.getPreview`, the same op Android/desktop rows use): on a byte-less
     * device the `GetPreview` resolver serves the eager-synced `File.Thumbnail`
     * (ios-drive-parity.md P4e gap #1 = its iOS generator); on the uploading device it
     * computes from local bytes. Null on any failure / no thumbnail (folder,
     * non-previewable, unsynced) — the caller then shows the category glyph.
     *
     * [maxPx] is the longest-edge request; pass 100 for a LIST-class row (the resolver's
     * `≤100 px` Entity branch serves the stored `File.Thumbnail` without a full-byte read).
     */
    suspend fun loadRowThumbnail(path: String, maxPx: Int): NSData? =
        withContext(Dispatchers.Default) {
            val bytes = runCatching {
                DriveReadSurface.installedRepository().getPreview(path, maxPx, maxPx)
            }.getOrNull()
            if (bytes == null || bytes.isEmpty()) {
                null
            } else {
                memScoped {
                    NSData.create(bytes = allocArrayOf(bytes), length = bytes.size.toULong())
                }
            }
        }
}
