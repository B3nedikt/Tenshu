package org.tenshu.sdk.ios

import app.tenshu.ingest.backup.BackupDrainRight
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * `ios-shared-store-sqlite.md` B.16 (228): Drive's backup loop is a
 * process-level component built over one graph. When the shared store's host stops that graph the
 * loop's scope is cancelled and the controller over it dropped, so the rebuild's install starts
 * one over the new graph, and `backupNow()` never runs the stopped one. Over two real assemblies.
 */
class DriveBackupRebuildTest {

    private fun assembly() = DriveLocalRuntime.assemble(
        replicaDirectory = NSTemporaryDirectory() + "drive-backup-rebuild-" + Random.nextLong().toString(16),
        secureStorage = InMemorySecureStorageDelegate(),
    )

    private var started: DriveLocalRuntime.Assembly? = null

    @AfterTest
    fun detach() {
        started?.let { PhotoBackupSurface.detachIfOver(it.client.tenshuClient) }
        TestGraphs.stopAll() // ⚠ last: the hooks above may still need the graph
    }

    @Test
    fun aStoppedGraphsBackupLoopEndsAndTheRebuildStartsOneOverTheNewGraph() {
        val old = assembly()
        val new = assembly()
        PhotoBackupSurface.start(old.client.tenshuClient, old.client.filesRepository, BackupDrainRight.Unshared)
        started = old
        val oldController = assertNotNull(PhotoBackupSurface.controllerOrNull())
        val oldScope = assertNotNull(PhotoBackupSurface.controllerScopeOrNull())

        // Another graph's stop leaves this loop alone.
        PhotoBackupSurface.detachIfOver(new.client.tenshuClient)
        assertSame(oldController, PhotoBackupSurface.controllerOrNull())

        // The old graph stopped: its loop ends, nothing of it is left to run.
        PhotoBackupSurface.detachIfOver(old.client.tenshuClient)
        assertFalse(oldScope.isActive, "the stopped graph's loop is cancelled")
        assertNull(PhotoBackupSurface.controllerOrNull())
        assertFalse(runBlocking { PhotoBackupSurface.backupNow() }, "no stopped loop is run")

        // The rebuild's install: a loop over the new graph.
        PhotoBackupSurface.start(new.client.tenshuClient, new.client.filesRepository, BackupDrainRight.Unshared)
        started = new
        val rebuilt = assertNotNull(PhotoBackupSurface.controllerOrNull())
        assertTrue(rebuilt !== oldController, "a controller over the rebuilt graph")
        assertTrue(assertNotNull(PhotoBackupSurface.controllerScopeOrNull()).isActive)
    }

    @Test
    fun aLoopOverAnotherGraphIsReplacedEvenWhenNothingDetachedIt() {
        // The rebuilt graph's start must not keep a stale loop.
        val old = assembly()
        val new = assembly()
        PhotoBackupSurface.start(old.client.tenshuClient, old.client.filesRepository, BackupDrainRight.Unshared)
        started = old
        val oldController = assertNotNull(PhotoBackupSurface.controllerOrNull())
        val oldScope = assertNotNull(PhotoBackupSurface.controllerScopeOrNull())
        PhotoBackupSurface.start(new.client.tenshuClient, new.client.filesRepository, BackupDrainRight.Unshared)
        started = new
        assertFalse(oldScope.isActive, "the stale loop ended")
        assertTrue(assertNotNull(PhotoBackupSurface.controllerOrNull()) !== oldController, "replaced, never kept")
        val again = PhotoBackupSurface.controllerOrNull()
        PhotoBackupSurface.start(new.client.tenshuClient, new.client.filesRepository, BackupDrainRight.Unshared)
        assertSame(again, PhotoBackupSurface.controllerOrNull(), "idempotent over the same graph")
    }

    @Test
    fun aNewFolderAnswerWithNoServingGraphIsKeptAndTheNextGraphAppliesIt() = runBlocking {
        // B.16 (237): never a silent loss, never the stopped graph's
        // decisions.
        val saved = PhotoBackupSurface.switched
        PhotoBackupSurface.switched = { true }
        try {
            val old = assembly()
            val new = assembly()
            PhotoBackupSurface.start(old.client.tenshuClient, old.client.filesRepository, BackupDrainRight.Unshared)
            started = old
            PhotoBackupSurface.detachIfOver(old.client.tenshuClient)
            val before = PhotoBackupSurface.keptAnswerCount()
            PhotoBackupSurface.answerNewFolderPrompt("made-up-album", accept = true)
            assertEquals(before + 1, PhotoBackupSurface.keptAnswerCount(), "kept, not dropped")
            PhotoBackupSurface.start(new.client.tenshuClient, new.client.filesRepository, BackupDrainRight.Unshared)
            started = new
            val prefs = app.tenshu.ingest.backup.TenshuBackupPreferences(new.client.tenshuClient)
            val start = kotlin.time.TimeSource.Monotonic.markNow()
            while ("made-up-album" !in prefs.readSelectedBuckets() && start.elapsedNow().inWholeMilliseconds < 10_000) {
                kotlinx.coroutines.delay(20)
            }
            assertTrue("made-up-album" in prefs.readSelectedBuckets(), "the new graph applied the kept answer")
            val dropped = kotlin.time.TimeSource.Monotonic.markNow()
            while (PhotoBackupSurface.keptAnswerCount() != 0 && dropped.elapsedNow().inWholeMilliseconds < 10_000) kotlinx.coroutines.delay(20)
            assertEquals(0, PhotoBackupSurface.keptAnswerCount(), "dropped once written (243)")
        } finally {
            PhotoBackupSurface.switched = saved
        }
    }

    @Test
    fun withTheSwitchOffAnAnswerWithNoGraphIsDroppedAsBefore() = runBlocking {
        val saved = PhotoBackupSurface.switched
        PhotoBackupSurface.switched = { false }
        try {
            val old = assembly()
            PhotoBackupSurface.start(old.client.tenshuClient, old.client.filesRepository, BackupDrainRight.Unshared)
            started = old
            PhotoBackupSurface.detachIfOver(old.client.tenshuClient)
            val before = PhotoBackupSurface.keptAnswerCount()
            PhotoBackupSurface.answerNewFolderPrompt("made-up-album", accept = true)
            assertEquals(before, PhotoBackupSurface.keptAnswerCount(), "unchanged off: nothing kept")
        } finally {
            PhotoBackupSurface.switched = saved
        }
    }

    @Test
    fun aScopeObserverFromBeforeTheGraph_followsTheGraphThatServes() = runBlocking {
        // ios-drive-parity.md §31: Settings' "Photos to back up" observes these flows. Bound to the
        // preferences of the moment it subscribed, an observer from before `start` (or from before a
        // rebuild) showed the fallback for good.
        val seen = kotlinx.coroutines.flow.MutableStateFlow<List<String>?>(null)
        val observer = launch(kotlinx.coroutines.Dispatchers.Default) {
            PhotoBackupSurface.observeSelectedAlbumIds().collect { seen.value = it }
        }
        try {
            val a = assembly()
            PhotoBackupSurface.start(a.client.tenshuClient, a.client.filesRepository, BackupDrainRight.Unshared)
            started = a
            app.tenshu.ingest.backup.TenshuBackupPreferences(a.client.tenshuClient)
                .setSelectedBuckets(listOf("album-1"))
            eventually("the observer saw the serving graph's selection, got ${seen.value}") {
                seen.value == listOf("album-1")
            }
        } finally {
            observer.cancel()
        }
    }

    private suspend fun selectedIn(a: DriveLocalRuntime.Assembly): List<String> =
        app.tenshu.ingest.backup.TenshuBackupPreferences(a.client.tenshuClient).readSelectedBuckets()

    private suspend fun eventually(what: String, done: suspend () -> Boolean) {
        val start = kotlin.time.TimeSource.Monotonic.markNow()
        while (!done() && start.elapsedNow().inWholeMilliseconds < 10_000) kotlinx.coroutines.delay(20)
        assertTrue(done(), what)
    }

    private inline fun <T> seamed(block: () -> T): T {
        val switched = PhotoBackupSurface.switched
        val protect = PhotoBackupSurface.protect
        val write = PhotoBackupSurface.writeAnswer
        PhotoBackupSurface.switched = { true }
        try {
            return block()
        } finally {
            PhotoBackupSurface.switched = switched
            PhotoBackupSurface.protect = protect
            PhotoBackupSurface.writeAnswer = write
            PhotoBackupSurface.dropKeptAnswers()
        }
    }

    @Test
    fun aKeptAnswerStaysUntilItsWriteSucceeds() = runBlocking {
        // B.16 (243): no protected time, a failed write, or the replay's
        // scope cancelled first (a rebuild that lands on the not-ready stand-in, whose graph is
        // stopped as it is handed over) all keep the answer; only a write that succeeded drops it.
        seamed {
            val stand = assembly()
            val new = assembly()
            PhotoBackupSurface.dropKeptAnswers()
            // No protected time for a live answer: kept.
            PhotoBackupSurface.protect = { null }
            PhotoBackupSurface.start(stand.client.tenshuClient, stand.client.filesRepository, BackupDrainRight.Unshared)
            started = stand
            PhotoBackupSurface.answerNewFolderPrompt("made-up-album", accept = true)
            assertEquals(1, PhotoBackupSurface.keptAnswerCount(), "no protected time: kept")
            // The rebuild lands on a stand-in: its replay waits for its entry, and the stand-in's
            // graph is stopped (its scope cancelled) before it runs.
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            PhotoBackupSurface.protect = { block -> gate.await(); block() }
            PhotoBackupSurface.detachIfOver(stand.client.tenshuClient)
            PhotoBackupSurface.start(stand.client.tenshuClient, stand.client.filesRepository, BackupDrainRight.Unshared)
            PhotoBackupSurface.detachIfOver(stand.client.tenshuClient)
            gate.complete(Unit)
            kotlinx.coroutines.delay(200)
            assertEquals(1, PhotoBackupSurface.keptAnswerCount(), "a cancelled replay keeps it")
            // A write that fails keeps it.
            PhotoBackupSurface.protect = { block -> block() }
            PhotoBackupSurface.writeAnswer = { _, _, _ -> error("made up: the store refused the write") }
            PhotoBackupSurface.start(new.client.tenshuClient, new.client.filesRepository, BackupDrainRight.Unshared)
            started = new
            kotlinx.coroutines.delay(300)
            assertEquals(1, PhotoBackupSurface.keptAnswerCount(), "a failed write keeps it")
            // The next serving graph writes it, and only then drops it.
            PhotoBackupSurface.writeAnswer = { d, bucket, accept -> if (accept) d.accept(bucket) else d.dismiss(bucket) }
            PhotoBackupSurface.detachIfOver(new.client.tenshuClient)
            PhotoBackupSurface.start(new.client.tenshuClient, new.client.filesRepository, BackupDrainRight.Unshared)
            eventually("applied and dropped") { PhotoBackupSurface.keptAnswerCount() == 0 && "made-up-album" in selectedIn(new) }
        }
    }

    @Test
    fun aLiveAnswerSupersedesAKeptOneForItsBucket() = runBlocking {
        // B.16 (243): an older kept answer never overwrites a newer live one.
        seamed {
            val old = assembly()
            val new = assembly()
            PhotoBackupSurface.dropKeptAnswers()
            PhotoBackupSurface.start(old.client.tenshuClient, old.client.filesRepository, BackupDrainRight.Unshared)
            started = old
            PhotoBackupSurface.detachIfOver(old.client.tenshuClient)
            PhotoBackupSurface.answerNewFolderPrompt("made-up-album", accept = true)
            assertEquals(1, PhotoBackupSurface.keptAnswerCount())
            // The new graph's replay is held at its entry; the user declines meanwhile.
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            var first = true
            PhotoBackupSurface.protect = { block ->
                // Bounded: a replay that never asks (a broken start) must fail here, not hang the suite.
                if (first) { first = false; kotlinx.coroutines.withTimeout(10_000) { gate.await() } }
                block()
            }
            PhotoBackupSurface.start(new.client.tenshuClient, new.client.filesRepository, BackupDrainRight.Unshared)
            started = new
            kotlinx.coroutines.delay(100)
            PhotoBackupSurface.answerNewFolderPrompt("made-up-album", accept = false)
            gate.complete(Unit)
            kotlinx.coroutines.delay(500)
            assertEquals(0, PhotoBackupSurface.keptAnswerCount())
            assertFalse("made-up-album" in selectedIn(new), "the newer decline stands")
        }
    }

    @Test
    fun keptAnswersAreDroppedWhenTheirGraphIsGivenUp() = runBlocking {
        // B.16 (244): a deprovision (the graph's abandon) drops what waited for that realm.
        seamed {
            val old = assembly()
            PhotoBackupSurface.dropKeptAnswers()
            PhotoBackupSurface.start(old.client.tenshuClient, old.client.filesRepository, BackupDrainRight.Unshared)
            started = old
            PhotoBackupSurface.detachIfOver(old.client.tenshuClient)
            PhotoBackupSurface.answerNewFolderPrompt("made-up-album", accept = true)
            assertEquals(1, PhotoBackupSurface.keptAnswerCount())
            PhotoBackupSurface.dropKeptAnswers()
            assertEquals(0, PhotoBackupSurface.keptAnswerCount(), "never applied to another realm")
        }
    }
    @Test
    fun aKeptAnswerIsReplayedAtTheNextForegroundAndWithTheNextAnswer() = runBlocking {
        // B.17 (265): a graph that serves but could not apply a kept
        // answer at its start applies it at the next foreground, or with the next live answer,
        // not only at the next graph's start (which a healthy graph never gives way to).
        seamed {
            val graph = assembly()
            PhotoBackupSurface.dropKeptAnswers()
            PhotoBackupSurface.start(graph.client.tenshuClient, graph.client.filesRepository, BackupDrainRight.Unshared)
            started = graph
            PhotoBackupSurface.protect = { null }
            PhotoBackupSurface.answerNewFolderPrompt("made-up-album-a", accept = true)
            assertEquals(1, PhotoBackupSurface.keptAnswerCount(), "no protected time: kept")
            PhotoBackupSurface.protect = { block -> block() }
            // The foreground hook (`onCurrentGraphForeground`) while this graph serves.
            PhotoBackupSurface.replayKeptAnswers()
            eventually("replayed at the foreground") { PhotoBackupSurface.keptAnswerCount() == 0 && "made-up-album-a" in selectedIn(graph) }
            // Kept again, then the next live answer takes it along.
            PhotoBackupSurface.protect = { null }
            PhotoBackupSurface.answerNewFolderPrompt("made-up-album-b", accept = true)
            assertEquals(1, PhotoBackupSurface.keptAnswerCount())
            PhotoBackupSurface.protect = { block -> block() }
            PhotoBackupSurface.answerNewFolderPrompt("made-up-album-c", accept = true)
            assertEquals(0, PhotoBackupSurface.keptAnswerCount(), "applied with the live answer")
            assertTrue("made-up-album-b" in selectedIn(graph))
            assertTrue("made-up-album-c" in selectedIn(graph))
        }
    }

    @Test
    fun anAnswerThatEndsAfterItsGraphWasGivenUpIsNotKeptForTheNextRealm() = runBlocking {
        // B.17 (266): a late keep after the abandon's drop would wait for the next realm's graph.
        seamed {
            val graph = assembly()
            PhotoBackupSurface.dropKeptAnswers()
            PhotoBackupSurface.start(graph.client.tenshuClient, graph.client.filesRepository, BackupDrainRight.Unshared)
            started = graph
            PhotoBackupSurface.detachIfOver(graph.client.tenshuClient)
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            // The answer's entry is still being refused when the graph is given up.
            PhotoBackupSurface.protect = { _ -> gate.await(); null }
            val answer = launch { PhotoBackupSurface.answerNewFolderPrompt("made-up-album", accept = true) }
            kotlinx.coroutines.delay(100)
            PhotoBackupSurface.dropKeptAnswers()
            gate.complete(Unit)
            answer.join()
            assertEquals(0, PhotoBackupSurface.keptAnswerCount(), "⚠⚠ never kept across the drop")
            // An answer begun after the drop is kept as before.
            PhotoBackupSurface.protect = { null }
            PhotoBackupSurface.answerNewFolderPrompt("made-up-album", accept = true)
            assertEquals(1, PhotoBackupSurface.keptAnswerCount())
        }
    }
}
