package org.tenshu.sdk.ios

import app.tenshu.ingest.backup.SyncedFolderController
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * P6b coverage (ios-drive-parity.md): the pure `phasset://` URI codec that bridges the PhotoKit
 * source ([IosMediaSourceProvider]) to the delegate byte-read ([IosFilesRepositoryPlatformDelegate]).
 * The engine (`SyncedFolderController` gate/cursor/drain) is covered cross-platform
 * (`SyncedFolderControllerTest`, desktopTest); PhotoKit enumeration + asset reads are framework-level
 * → the P7 on-device pass. This pins the one bit of new pure logic: the source and the delegate must
 * agree on the URI shape, or a backed-up asset can't be read back.
 */
class IosPhotoLibraryTest {

    @Test
    fun uriRoundTripsThroughTheLocalIdentifier() {
        val localId = "ABCD-1234/L0/001"
        val uri = IosPhotoLibrary.uriFor(localId)
        assertEquals("phasset://$localId", uri)
        assertEquals(localId, IosPhotoLibrary.localIdentifierOf(uri))
    }

    /** The read gives up at the first byte past the ceiling, and a file exactly at it is whole. */
    @Test
    fun theReadCeiling_isInclusive() {
        val max = IosPhotoLibrary.MAX_ORIGINAL_BYTES
        assertEquals(false, IosPhotoLibrary.overCeiling(held = max - 10, incoming = 10, maxBytes = max))
        assertEquals(true, IosPhotoLibrary.overCeiling(held = max - 10, incoming = 11, maxBytes = max))
        assertEquals(true, IosPhotoLibrary.overCeiling(held = 0, incoming = max + 1, maxBytes = max))
    }

    /** ⚠ Under what one `ByteArray` can be at all, with room for the copies made of it. */
    @Test
    fun theCeiling_leavesRoomForThreeCopiesUnderTwoGibibytes() {
        assertEquals(256L * 1024 * 1024, IosPhotoLibrary.MAX_ORIGINAL_BYTES)
        assertEquals(true, IosPhotoLibrary.MAX_ORIGINAL_BYTES * 3 < 2L * 1024 * 1024 * 1024)
    }

    /** The export holds nothing in memory, so its ceiling is the upload's own; the screens say it in gigabytes. */
    @Test
    fun theExportCeiling_isTheLargestUpload() {
        assertEquals(org.tenshu.core.common.util.LargestUploadBytes, IosPhotoLibrary.MAX_EXPORT_BYTES)
        assertEquals(8, PhotoBackupSurface.maxVideoGigabytes)
    }

    @Test
    fun nonPhassetUrisAreNotClaimed() {
        assertNull(IosPhotoLibrary.localIdentifierOf("file:///tmp/report.txt"))
        assertNull(IosPhotoLibrary.localIdentifierOf("/var/mobile/x.jpg"))
        assertNull(IosPhotoLibrary.localIdentifierOf("phasset://"), "empty identifier is not a valid source")
    }
}
