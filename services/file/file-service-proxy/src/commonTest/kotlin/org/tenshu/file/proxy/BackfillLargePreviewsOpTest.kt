package org.tenshu.file.proxy

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.FakeClock
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.OnDemandResolution
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.db.InMemoryObjectStore
import org.tenshu.core.common.proxy.db.ObjectStore
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.File
import org.tenshu.core.file.GetStoredThumbnail
import org.tenshu.core.file.ThumbnailLarge
import org.tenshu.core.file.system.BackfillLargePreviews
import org.tenshu.file.impl.BackfillLargePreviewsImplementation
import org.tenshu.file.test.createFileProxy
import org.tenshu.sync.common.ContentResolvability
import org.tenshu.sync.common.FileContentSyncEmitter
import org.tenshu.sync.common.SyncBlockEmitterHolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [BackfillLargePreviewsImplementation] end to end (`suite-sync-status.md` §14.2, SS-4b): the real
 * op over a test proxy, the real store walk and the real sidecar records — with the on-demand pull
 * and the relay's resolvability answer faked, because those are the network.
 *
 * The pure pass ([LargePreviewBackfill]) is pinned by `LargePreviewBackfillTest`; this pins the
 * wrapper's own mapping: what a fetch's result means, how a record is written and read back, which
 * rows are walked at all, and when the op does nothing.
 */
class BackfillLargePreviewsOpTest {

    private val clock = FakeClock(initial = 30L * 24 * 60 * 60 * 1000)
    private val largeBytes = ByteArray(1_500) { (it % 17).toByte() }

    // ── The happy path ──

    @Test
    fun aMissingLargeIsFetchedAndTheMarkerIsWrittenOnceEveryStillIsAccountedFor() = runTest {
        val h = harness()
        h.file("/Camera/a.jpg", "content-a")
        h.file("/Camera/b.mp4", "content-b")
        h.file("/Camera/c.jpg", "content-c")
        h.resolver.lands += setOf("/Camera/a.jpg", "/Camera/b.mp4")
        h.emitter.resolvability = ContentResolvability.ABSENT

        h.run()

        assertEquals(
            setOf("/Camera/a.jpg", "/Camera/b.mp4", "/Camera/c.jpg"),
            h.resolver.calls.map { it.first }.toSet(),
            "every missing still is pulled",
        )
        assertTrue(h.resolver.calls.all { it.second == File.ThumbnailLarge.id }, "and only its LARGE rung")
        assertNotNull(h.proxy.fileDatabase.readBytes(BackfillLargePreviewsImplementation.largePath("content-a")))
        assertNotNull(
            h.proxy.fileDatabase.readBytes(BackfillLargePreviewsImplementation.unavailablePath("content-c")),
            "the one the relay has no LARGE for is recorded unavailable",
        )
        assertEquals(LargePreviewBackfill.MARKER, h.proxy.sessionContext.readLargePreviewBackfillMarker("device-1"))
        assertEquals(LargePreviewBackfill.State.DONE, h.published.last().first)
        assertEquals(LargePreviewBackfill.Counts(total = 3, present = 2, unavailable = 1), h.published.last().second)

        h.resolver.calls.clear()
        h.run()
        assertTrue(h.resolver.calls.isEmpty(), "a settled library is not pulled again; got ${h.resolver.calls}")
    }

    // ── 1. Only a definite ABSENT is unavailable ──

    /** ⚠⚠ An offline phone (UNKNOWN) must not write off its library as having no previews. */
    @Test
    fun anUnknownResolvabilityIsAFailureNeverUnavailable() = runTest {
        val h = harness()
        h.file("/a.jpg", "content-a")
        h.emitter.resolvability = ContentResolvability.UNKNOWN

        h.run()

        assertNull(h.proxy.fileDatabase.readBytes(BackfillLargePreviewsImplementation.unavailablePath("content-a")), "UNKNOWN is never absent")
        assertEquals(
            "${LargePreviewBackfill.FORMAT}:${clock.nowEpochMillis()}",
            h.proxy.fileDatabase.readBytes(BackfillLargePreviewsImplementation.failedPath("content-a"))?.get()?.decodeToString(),
            "it is recorded as a failure, in the v1:<epoch millis> format",
        )
        assertEquals(
            listOf(FileBytesPropertyWriter.derivedThumbnailContentId("content-a", GetStoredThumbnail.CLASS_LARGE)),
            h.emitter.resolvabilityChecks,
            "the relay is asked about the LARGE rung's own content id",
        )
        assertEquals(1, h.impl.lastOutcome?.failed)
        assertEquals(0, h.impl.lastOutcome?.newlyUnavailable)
    }

    /** A relay that cannot be asked (it throws) is UNKNOWN too, so also a failure. */
    @Test
    fun aResolvabilityCheckThatThrowsIsAFailureNeverUnavailable() = runTest {
        val h = harness()
        h.file("/a.jpg", "content-a")
        h.emitter.throwOnResolvability = true

        h.run()

        assertNull(h.proxy.fileDatabase.readBytes(BackfillLargePreviewsImplementation.unavailablePath("content-a")))
        assertNotNull(h.proxy.fileDatabase.readBytes(BackfillLargePreviewsImplementation.failedPath("content-a")))
    }

    /** RESOLVABLE yet nothing landed is a fetch that failed — the relay has the rung, this pull did not get it. */
    @Test
    fun resolvableButNothingLandedIsAFailureNeverUnavailable() = runTest {
        val h = harness()
        h.file("/a.jpg", "content-a")
        h.emitter.resolvability = ContentResolvability.RESOLVABLE

        h.run()

        assertNull(h.proxy.fileDatabase.readBytes(BackfillLargePreviewsImplementation.unavailablePath("content-a")))
        assertNotNull(h.proxy.fileDatabase.readBytes(BackfillLargePreviewsImplementation.failedPath("content-a")))
        assertEquals(1, h.impl.lastOutcome?.failed)
    }

    @Test
    fun aDefiniteAbsentIsRecordedUnavailableAndNotAsAFailure() = runTest {
        val h = harness()
        h.file("/a.jpg", "content-a")
        h.emitter.resolvability = ContentResolvability.ABSENT

        h.run()

        assertEquals(
            "${LargePreviewBackfill.FORMAT}:${clock.nowEpochMillis()}",
            h.proxy.fileDatabase.readBytes(BackfillLargePreviewsImplementation.unavailablePath("content-a"))?.get()?.decodeToString(),
        )
        assertNull(h.proxy.fileDatabase.readBytes(BackfillLargePreviewsImplementation.failedPath("content-a")))
        assertEquals(1, h.impl.lastOutcome?.newlyUnavailable)
    }

    /** Without a content emitter there is no relay to ask: that is a failure, not an absence. */
    @Test
    fun withoutAContentEmitterNothingLandedIsAFailure() = runTest {
        val h = harness(withEmitter = false)
        h.file("/a.jpg", "content-a")

        h.run()

        assertNull(h.proxy.fileDatabase.readBytes(BackfillLargePreviewsImplementation.unavailablePath("content-a")))
        assertNotNull(h.proxy.fileDatabase.readBytes(BackfillLargePreviewsImplementation.failedPath("content-a")))
    }

    // ── 2. The record format is read back ──

    @Test
    fun aCurrentFormatUnavailableRecordIsReadBackAndNotAskedAgain() = runTest {
        val h = harness()
        h.file("/a.jpg", "content-a")
        h.proxy.fileDatabase.writeRawByteArray(
            BackfillLargePreviewsImplementation.unavailablePath("content-a"),
            "${LargePreviewBackfill.FORMAT}:${clock.nowEpochMillis() - 1_000}".encodeToByteArray(),
        )

        h.run()

        assertTrue(h.resolver.calls.isEmpty(), "a young v1 record stands")
        assertTrue(h.emitter.resolvabilityChecks.isEmpty())
        assertEquals(LargePreviewBackfill.Counts(total = 1, present = 0, unavailable = 1), h.impl.lastOutcome?.counts)
        assertEquals(LargePreviewBackfill.MARKER, h.proxy.sessionContext.readLargePreviewBackfillMarker("device-1"))
    }

    @Test
    fun aRecordOfAnotherFormatReadsAsNoRecord() = runTest {
        val h = harness()
        h.file("/a.jpg", "content-a")
        h.file("/b.jpg", "content-b")
        h.file("/c.jpg", "content-c")
        val now = clock.nowEpochMillis()
        h.proxy.fileDatabase.writeRawByteArray(BackfillLargePreviewsImplementation.unavailablePath("content-a"), "v0:$now".encodeToByteArray())
        h.proxy.fileDatabase.writeRawByteArray(BackfillLargePreviewsImplementation.failedPath("content-b"), "v0:$now".encodeToByteArray())
        // No prefix at all is not a record either.
        h.proxy.fileDatabase.writeRawByteArray(BackfillLargePreviewsImplementation.unavailablePath("content-c"), "$now".encodeToByteArray())
        h.resolver.lands += setOf("/a.jpg", "/b.jpg", "/c.jpg")

        h.run()

        assertEquals(
            setOf("/a.jpg", "/b.jpg", "/c.jpg"),
            h.resolver.calls.map { it.first }.toSet(),
            "each stale-format record is ignored, so the still is asked again",
        )
    }

    @Test
    fun aCurrentFormatFailedRecordDefersTheStill() = runTest {
        val h = harness()
        h.file("/a.jpg", "content-a")
        h.proxy.fileDatabase.writeRawByteArray(
            BackfillLargePreviewsImplementation.failedPath("content-a"),
            "${LargePreviewBackfill.FORMAT}:${clock.nowEpochMillis() - 1_000}".encodeToByteArray(),
        )

        h.run()

        assertTrue(h.resolver.calls.isEmpty(), "a recent failure is deferred, not asked again")
        assertEquals(1L, h.impl.lastOutcome?.deferred)
    }

    @Test
    fun anExpiredUnavailableRecordIsAskedAgain() = runTest {
        val h = harness()
        h.file("/a.jpg", "content-a")
        h.proxy.fileDatabase.writeRawByteArray(
            BackfillLargePreviewsImplementation.unavailablePath("content-a"),
            "${LargePreviewBackfill.FORMAT}:${clock.nowEpochMillis() - LargePreviewBackfill.UNAVAILABLE_REVALIDATE_INTERVAL_MS}"
                .encodeToByteArray(),
        )
        h.resolver.lands += "/a.jpg"

        h.run()

        assertEquals(listOf("/a.jpg"), h.resolver.calls.map { it.first }, "the relay may have minted it since")
    }

    // ── 3. The walk ──

    @Test
    fun theWalkSkipsTrashedAndNonMediaFiles() = runTest {
        val h = harness()
        h.file("/Camera/a.jpg", "content-a")
        h.file("/Trash/deleted.jpg", "content-trashed")
        h.file("/Documents/notes.txt", "content-notes")
        h.file("/Documents/report.pdf", "content-pdf")
        h.resolver.lands += "/Camera/a.jpg"

        h.run()

        assertEquals(listOf("/Camera/a.jpg"), h.resolver.calls.map { it.first })
        assertEquals(LargePreviewBackfill.Counts(total = 1, present = 1, unavailable = 0), h.impl.lastOutcome?.counts)
        assertTrue(h.emitter.resolvabilityChecks.isEmpty())
    }

    // ── 4. No-op without its collaborators ──

    @Test
    fun withoutSeamsTheOpDoesNothing() = runTest {
        val h = harness(seams = false)
        h.file("/a.jpg", "content-a")

        h.run()

        h.assertDidNothing()
    }

    @Test
    fun withoutADeviceIdTheOpDoesNothing() = runTest {
        val h = harness(deviceId = null)
        h.file("/a.jpg", "content-a")

        h.run()

        h.assertDidNothing()
    }

    @Test
    fun withoutAnObjectStoreTheOpDoesNothing() = runTest {
        val h = harness(objectStore = false)
        h.file("/a.jpg", "content-a")

        h.run()

        h.assertDidNothing()
    }

    // ---- harness ----

    private inner class Harness(
        val proxy: TestProxy,
        val impl: BackfillLargePreviewsImplementation,
        val resolver: FakeResolver,
        val emitter: RecordingContentEmitter,
        val published: MutableList<Pair<LargePreviewBackfill.State, LargePreviewBackfill.Counts?>>,
    ) {
        suspend fun file(path: String, contentId: String) {
            val entity = Entity.create<File>(
                context = proxy.tContext,
                composite = File.create(proxy.tContext, path),
            ) {
                set(File.ContentId, contentId)
            }
            proxy.sessionContext.saveData(entity)
            resolver.contentIds[path] = contentId
        }

        suspend fun run() {
            proxy.sessionContext.executeAsync<Data>(
                operationId = BackfillLargePreviews.ID,
                caller = null,
                params = emptyMap(),
            )
        }

        suspend fun assertDidNothing() {
            assertTrue(resolver.calls.isEmpty(), "no fetch")
            assertTrue(emitter.resolvabilityChecks.isEmpty(), "no relay question")
            assertTrue(published.isEmpty(), "no publish")
            assertNull(impl.lastOutcome, "the pass never ran")
            assertNull(proxy.sessionContext.readLargePreviewBackfillMarker("device-1"), "no marker")
            assertNull(proxy.sessionContext.readLargePreviewBackfillMarker("absent"), "no marker under any id")
        }
    }

    private fun TestScope.harness(
        deviceId: String? = "device-1",
        seams: Boolean = true,
        objectStore: Boolean = true,
        withEmitter: Boolean = true,
    ): Harness {
        val store = InMemoryObjectStore()
        val resolver = FakeResolver()
        val emitter = RecordingContentEmitter()
        val published = mutableListOf<Pair<LargePreviewBackfill.State, LargePreviewBackfill.Counts?>>()
        val proxy = createFileProxy(
            backgroundScope,
            deviceId = deviceId,
            clock = clock,
            objectStore = store,
            onDemandResolution = resolver,
        )
        resolver.write = { path, bytes -> proxy.fileDatabase.writeRawByteArray(path, bytes) }
        resolver.bytes = largeBytes
        val impl = BackfillLargePreviewsImplementation(
            fileDatabase = proxy.fileDatabase,
            objectStore = store.takeIf { objectStore } as ObjectStore?,
            deviceId = deviceId,
            syncBlockEmitterHolder = if (withEmitter) SyncBlockEmitterHolder().apply { fileContentEmitter = emitter } else null,
            meteredNetwork = MeteredNetworkSignal.Unknown,
            seams = if (seams) {
                LargePreviewBackfillSeams(
                    catchingUp = { false },
                    publish = { _, state, counts, _ -> published += state to counts },
                )
            } else {
                null
            },
            report = {},
        )
        proxy.additionalImplementations[BackfillLargePreviews.ID] = impl
        return Harness(proxy, impl, resolver, emitter, published)
    }

    /** The on-demand pull: lands the `LARGE` rung for the paths in [lands], and nothing for the rest. */
    private class FakeResolver : OnDemandResolution {
        val calls = mutableListOf<Pair<String, String>>()
        val lands = mutableSetOf<String>()
        val contentIds = mutableMapOf<String, String>()
        var write: (String, ByteArray) -> Unit = { _, _ -> }
        var bytes: ByteArray = ByteArray(0)

        override suspend fun resolve(
            sessionContext: SessionContext,
            entityId: DataId,
            propertyId: String,
            params: TList<Data>?,
        ): TResult<Data?> {
            val path = (entityId as DataId.StringDataId).keyValue.get()
            calls += path to propertyId
            if (path in lands) {
                write(BackfillLargePreviewsImplementation.largePath(contentIds.getValue(path)), bytes)
            }
            return TResult.Success.create(sessionContext.context, null)
        }
    }

    private class RecordingContentEmitter : FileContentSyncEmitter {
        var resolvability = ContentResolvability.UNKNOWN
        var throwOnResolvability = false
        val resolvabilityChecks = mutableListOf<String>()

        override suspend fun emitFileContent(targetEntityId: DataId, propertyId: String, filePath: String): Boolean = true

        override suspend fun contentResolvability(targetEntityId: DataId, contentId: String): ContentResolvability {
            resolvabilityChecks += contentId
            if (throwOnResolvability) error("relay unreachable")
            return resolvability
        }

        override suspend fun canPublishContentNow(): Boolean = true

        override suspend fun shareContentToRealm(contentId: String, targetRealmOwnerId: String, targetPropertyId: String): Boolean = true
    }
}
