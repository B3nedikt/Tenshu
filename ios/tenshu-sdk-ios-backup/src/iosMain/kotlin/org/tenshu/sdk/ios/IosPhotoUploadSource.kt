package org.tenshu.sdk.ios

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import org.tenshu.core.common.proxy.IncomingFiles
import org.tenshu.file.proxy.ios.IosUploadSourceReader
import org.tenshu.file.proxy.ios.StagedUpload

/**
 * The [IosUploadSourceReader] of an app that backs up the photo library: a `phasset://<localIdentifier>` source reads the PhotoKit
 * asset's original bytes; anything else is [IosFileUploadSource]'s.
 *
 * ⚠⚠ **Why this is not the base binding** (`ios-per-app-frameworks.md` D6): the base runtime is
 * in every app's framework, so a PhotoKit call there put `Photos.framework` into every app's
 * binary. Only Drive and Photos hand an upload a `phasset://` source (the backup; Drive's picker
 * too), so only their graphs bind this, through `photoBackupUploadModule`.
 *
 * ⚠ Throws rather than returning empty on every failure path, as the base reader does.
 */
object IosPhotoUploadSource : IosUploadSourceReader {

    override suspend fun readBytes(uriString: String): ByteArray {
        if (IosPhotoLibrary.localIdentifierOf(uriString) == null) {
            return IosFileUploadSource.readBytes(uriString)
        }
        return withContext(Dispatchers.IO) {
            val asset = IosPhotoLibrary.assetFor(uriString)
                ?: error("PhotoKit asset not found: $uriString")
            IosPhotoLibrary.readOriginalBytes(asset)
                ?: error("PhotoKit read failed: $uriString")
        }
    }

    /**
     * A file is copied into [incoming] by [IosFileUploadSource]; a PhotoKit asset's original is
     * exported there, or is the export the duplicate check already made ([PhotoExports]).
     * Neither is held in memory.
     */
    override suspend fun stage(
        uriString: String,
        incoming: IncomingFiles,
        admit: suspend (size: Long) -> Unit,
    ): StagedUpload =
        if (IosPhotoLibrary.localIdentifierOf(uriString) == null) {
            IosFileUploadSource.stage(uriString, incoming, admit)
        } else {
            PhotoExports.shared.take(uriString, incoming, admit)
        }
}
