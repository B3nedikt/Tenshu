package org.tenshu.sync.proxy

import org.tenshu.core.common.util.FileContentChunkSizeBytes
import org.tenshu.core.common.util.LargestUploadBytes
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The largest upload is the largest file whose content can be declared to the relay: its chunks
 * and its manifest in one description. One chunk more and the content is never declared, so it
 * can never be freed, and a deleted file goes on using its owner's quota.
 */
class LargestUploadMatchesTheDeclarationCapTest {

    /**
     * ⚠ 64 references are kept for manifests: the file's own, and one copy for every key a shared
     * realm has had (`SyncObserver.placeInRealm`). A realm rotated more often than that cannot
     * declare a file at the limit.
     */
    @Test
    fun theLargestUpload_leavesRoomForItsManifestsInOneDescription() {
        val chunks = ContentDeclarationBackfill.MAX_REFS_PER_DESCRIPTION - 64
        assertEquals(chunks.toLong() * FileContentChunkSizeBytes, LargestUploadBytes)
    }
}
