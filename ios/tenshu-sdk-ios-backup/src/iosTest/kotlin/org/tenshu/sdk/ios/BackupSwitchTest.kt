package org.tenshu.sdk.ios

import app.tenshu.ingest.backup.BackupPreferences
import app.tenshu.ingest.backup.NoopBackupPreferences
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The backup switch on an iPhone, where Drive and Photos read and write the same rows
 * (`photos-ios-standalone-library.md` §6.9).
 */
class BackupSwitchTest {

    /** The rows as a device stores them: the observed switch seeds `false` ahead of the row. */
    private class Rows(var enabled: Boolean?, var buckets: List<String>) : BackupPreferences by NoopBackupPreferences {
        override fun observeEnabled(): Flow<Boolean> = flow {
            emit(false)
            enabled?.let { emit(it) }
        }
        override suspend fun readEnabled(): Boolean = enabled ?: false
        override suspend fun readEnabledOrNull(): Boolean? = enabled
        override suspend fun setEnabled(enabled: Boolean) { this.enabled = enabled }
        override suspend fun readSelectedBuckets(): List<String> = buckets
        override suspend fun setSelectedBuckets(ids: List<String>) { buckets = ids }
    }

    @AfterTest
    fun restore() = PhotoBackupSurface.installPreferencesForTests(null)

    @Test
    fun turningItOnFromOff_backsUpTheWholeLibrary(): Unit = runBlocking {
        val rows = Rows(enabled = false, buckets = emptyList())

        writeBackupSwitch(rows, enabled = true)

        assertEquals(true, rows.enabled)
        assertEquals(listOf(PhotoBackupSurface.USER_LIBRARY_BUCKET_ID), rows.buckets)
    }

    @Test
    fun aSwitchThatIsAlreadyOn_keepsTheAlbumsTheUserChoseInTheOtherApp(): Unit = runBlocking {
        // Drive had "Selected albums" A and B and was removed; Photos shows the switch off until
        // it may read the library, and the user turns it on there.
        val rows = Rows(enabled = true, buckets = listOf("album-a", "album-b"))

        writeBackupSwitch(rows, enabled = true)

        assertEquals(listOf("album-a", "album-b"), rows.buckets, "not the whole library")
        assertEquals(true, rows.enabled)
    }

    @Test
    fun aSwitchThatCannotBeRead_isNotTurnedOn_andKeepsItsScope(): Unit = runBlocking {
        // The engine is still starting: the row may be on, with albums chosen.
        val rows = Rows(enabled = null, buckets = listOf("album-a", "album-b"))

        writeBackupSwitch(rows, enabled = true)

        assertNull(rows.enabled, "nothing written over a switch that was not read")
        assertEquals(listOf("album-a", "album-b"), rows.buckets, "not the whole library")
    }

    @Test
    fun theSettingsAScreenShows_areUnknownUntilTheSwitchIsRead(): Unit = runBlocking {
        val rows = Rows(enabled = null, buckets = listOf("album-a", "album-b"))
        val shown = mutableListOf<BackupSettingsCopy?>()

        val watching = launch {
            storedSettings(rows, retryMs = 5).distinctUntilChanged().collect { shown += it }
        }
        delay(40)
        assertEquals(listOf<BackupSettingsCopy?>(null), shown, "no default shown as a setting")

        rows.enabled = true
        delay(40)
        watching.cancel()

        assertEquals(
            listOf(null, BackupSettingsCopy(enabled = true, allPhotos = false, albumCount = 2, includeVideos = false)),
            shown,
            "then the rows as stored: never off, never All Photos",
        )
    }

    /** Rows whose observed flows stay open and move with each write, as a device's do. */
    private class LiveRows : BackupPreferences by NoopBackupPreferences {
        val enabled = MutableStateFlow(false)
        val buckets = MutableStateFlow(emptyList<String>())
        var failNextBucketRead = false
        override fun observeEnabled(): Flow<Boolean> = enabled
        override fun observeSelectedBuckets(): Flow<List<String>> = buckets
        override suspend fun readEnabledOrNull(): Boolean? = enabled.value
        override suspend fun readSelectedBuckets(): List<String> {
            if (failNextBucketRead) {
                failNextBucketRead = false
                error("the store is going away")
            }
            return buckets.value
        }
    }

    @Test
    fun aWriteAfterTheSettingsAreKnown_isShown(): Unit = runBlocking {
        val rows = LiveRows()
        val shown = mutableListOf<BackupSettingsCopy?>()
        val watching = launch {
            storedSettings(rows, retryMs = 5).distinctUntilChanged().collect { shown += it }
        }
        delay(40)

        rows.buckets.value = listOf("album-a")
        rows.enabled.value = true
        delay(40)
        watching.cancel()

        assertEquals(
            BackupSettingsCopy(enabled = true, allPhotos = false, albumCount = 1, includeVideos = false),
            shown.last(),
        )
    }

    @Test
    fun aReadThatThrows_isNoAnswer_andIsAskedAgain(): Unit = runBlocking {
        val rows = LiveRows().apply {
            enabled.value = true
            buckets.value = listOf("album-a", "album-b")
            failNextBucketRead = true
        }

        val shown = withTimeout(2_000) {
            storedSettings(rows, retryMs = 5).filterNotNull().first()
        }

        assertEquals(2, shown.albumCount, "the stream outlived the failed read and shows the stored rows")
    }

    @Test
    fun noGraph_showsNoSettings(): Unit = runBlocking {
        assertNull(PhotoBackupSurface.observeSettings().first())
    }

    @Test
    fun turningItOff_leavesTheScopeAlone(): Unit = runBlocking {
        val rows = Rows(enabled = true, buckets = listOf("album-a"))

        writeBackupSwitch(rows, enabled = false)

        assertEquals(false, rows.enabled)
        assertEquals(listOf("album-a"), rows.buckets)
    }

    @Test
    fun theStoredSwitchIsTheRow_notTheSeedTheObservedOneStartsWith(): Unit = runBlocking {
        PhotoBackupSurface.installPreferencesForTests(Rows(enabled = true, buckets = emptyList()))

        assertEquals(false, PhotoBackupSurface.observeEnabled().first(), "what arming the wake must not read")
        assertEquals(true, PhotoBackupSurface.storedEnabled())
    }

    @Test
    fun aSwitchThatCannotBeRead_isNoAnswer(): Unit = runBlocking {
        assertNull(PhotoBackupSurface.storedEnabled(), "no graph")
        PhotoBackupSurface.installPreferencesForTests(Rows(enabled = null, buckets = emptyList()))
        assertNull(PhotoBackupSurface.storedEnabled(), "no identity yet")
    }
}
