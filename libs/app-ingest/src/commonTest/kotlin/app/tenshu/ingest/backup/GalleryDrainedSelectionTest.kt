package app.tenshu.ingest.backup

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [galleryBackupSource]'s `drained`: what a drain enumerates where that is not the stored
 * selection (iPhone under limited photo access, where the stored albums are not visible).
 */
class GalleryDrainedSelectionTest {

    private val stored = listOf("album-a", "album-b")

    private val preferences = object : BackupPreferences by NoopBackupPreferences {
        override fun observeSelectedBuckets(): Flow<List<String>> = flowOf(stored)
        override suspend fun readSelectedBuckets(): List<String> = stored
    }

    private val provider = object : MediaSourceProvider {
        override suspend fun listBuckets(includeVideo: Boolean): List<MediaBucket> = emptyList()
        override fun observeChanges(watched: Set<String>): Flow<Unit> = emptyFlow()
        override suspend fun listNewItems(bucketId: String, sinceCursor: String?, includeVideo: Boolean) =
            emptyList<MediaItem>()
    }

    @Test
    fun theDrainReadsWhatDrainedAnswers_notTheStoredSelection() = runTest {
        var limited = true
        val source = galleryBackupSource(
            provider,
            preferences,
            drained = { if (limited) setOf("allowed") else it },
        )

        assertEquals(setOf("allowed"), source.readSelectedBuckets(), "the one-shot read a drain uses")
        assertEquals(setOf("allowed"), source.selectedBuckets.first())

        // ⚠ Asked on each read: access can widen between two drains.
        limited = false
        assertEquals(stored.toSet(), source.readSelectedBuckets())
    }

    @Test
    fun withoutIt_theStoredSelectionIsDrained() = runTest {
        val source = galleryBackupSource(provider, preferences)

        assertEquals(stored.toSet(), source.readSelectedBuckets())
        assertEquals(stored.toSet(), source.selectedBuckets.first())
    }
}
