package org.tenshu.sync.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.common.SyntheticTestData
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.content.contentSegmentsOf
import org.tenshu.core.common.content.segmentContentId
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.ExternalPropertyWriter
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.util.FileContentChunkSizeBytes
import org.tenshu.core.common.util.wholeFileHashOf
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.getDataIdHash
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.sync.FileSegmentIndexPayload
import org.tenshu.sync.FileSegmentRef
import org.tenshu.sync.common.BlockPayloadEnvelope
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertContentEquals
import org.tenshu.sync.common.keyScopedManifestRefOf
import org.tenshu.sync.common.manifestKeyTag
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import org.tenshu.core.common.content.segmentPropertyId
import kotlin.test.assertFalse
import org.tenshu.sync.common.ContentResolvability
import kotlin.test.assertFailsWith
import org.tenshu.core.TenshuException
import org.tenshu.core.common.TENSHU_STORAGE_FORMAT_VERSION
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `file-large-file-segments.md` §3 and §4.4: content stored as segments is fetched into one file,
 * and only when the index and every segment agree.
 *
 * The cut is lowered to one chunk, so three segments are 4 MiB and a little. Each segment is put on
 * the relay by the real emit, as the content object it is; only the index is sealed by hand, since
 * nothing writes one yet.
 */
class SegmentedContentFetchTest {

    /** Two chunks to a segment, so a segment's second chunk is read at an offset inside it. */
    private val cut = 2L * FileContentChunkSizeBytes
    private val contentId = "cid-segmented"
    private val path = "/big.bin"
    private val bytes = ByteArray((2 * cut + 1_000).toInt()) { (it % 251).toByte() }
    private val propertyId: String = REPAIRABLE_PROPERTY_IDS.first()
    private val segments = contentSegmentsOf(contentId, bytes.size.toLong(), cut)
    private fun slice(index: Int): ByteArray =
        segments[index].let { bytes.copyOfRange(it.offset.toInt(), (it.offset + it.size).toInt()) }

    private inner class Address : ExternalPropertyWriter {
        val idByHash = mutableMapOf<Long, String>()
        val pathByHash = mutableMapOf<Long, String>()
        val hashByHash = mutableMapOf<Long, String>()

        override fun supports(propertyId: String): Boolean = true
        override fun write(sessionContext: SessionContext, targetEntityId: DataId, propertyId: String, value: Data) = Unit
        override fun resolveExternalPath(sessionContext: SessionContext, targetEntityId: DataId, propertyId: String) =
            pathByHash[targetEntityId.getDataIdHash()]
        override fun resolveContentId(sessionContext: SessionContext, targetEntityId: DataId, propertyId: String) =
            idByHash[targetEntityId.getDataIdHash()]
        override fun resolveContentHash(sessionContext: SessionContext, targetEntityId: DataId, propertyId: String) =
            hashByHash[targetEntityId.getDataIdHash()]
    }

    private val sharedKeys = org.tenshu.core.security.SyncCryptoManager.DerivedKeys(
        sharedIdentityKey = ByteArray(32) { 0x33 },
        sharedVolumeKey = ByteArray(32) { 0x44 },
    )

    /** [shared]: the observer also holds a shared realm, `shared-1`, with a content store of its own. */
    private inner class Fixture(shared: Boolean = false, largestUpload: Long? = null) {
        val address = Address()
        val proxy = TestProxy(
            schemaRegistry = createSyntheticTestRegistry().apply {
                registerConfig(syncServiceCommonModule)
                if (shared) registerConfig(org.tenshu.identity.common.identityServiceCommonModule)
            },
            additionalComponents = mapOf(
                ExternalPropertyWriter.ID to address,
                org.tenshu.core.common.content.ContentSegmentCut.ID to org.tenshu.core.common.content.ContentSegmentCut(cut),
            ) + listOfNotNull(
                largestUpload?.let {
                    org.tenshu.core.common.content.LargestUpload.ID to org.tenshu.core.common.content.LargestUpload(it)
                }
            ),
        )
        val crypto = proxy.tContext.syncCryptoManager()
        val syncManager = SyncManagerImpl(
            context = proxy.tContext,
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
        ).apply { initialize("mock phrase") }
        val store = InMemoryContentBlobStore(proxy.tContext)
        val sharedStore = InMemoryContentBlobStore(proxy.tContext)
        val realms = if (!shared) null else RealmRegistry(syncManager = syncManager, contentBlobStoreFactory = { _ -> sharedStore }).apply {
            register(
                org.tenshu.sync.common.RealmContext(
                    ownerId = "shared-1",
                    deviceId = syncManager.currentDeviceId,
                    derivedKeys = sharedKeys,
                    deviceSigningKeyPair = crypto.generateDeviceSigningKeyPair(),
                    masterKeyPair = null,
                )
            )
        }
        val uploaderFiles = InMemoryFileDatabase()
        val readerFiles = InMemoryFileDatabase()
        val entity: DataId = DataId.StringDataId.create(proxy.tContext, SyntheticTestData.ID, path)
        val repairs = mutableListOf<String>()
        val processor = SyncProcessor(
            wireIdResolver = WireIdResolver(syncManager),
            sessionContext = proxy.sessionContext,
            syncManager = syncManager,
            cryptoManager = crypto,
            schemaHold = SchemaHold(proxy.sessionContext),
            tombstoneRegistry = TombstoneRegistry(proxy.sessionContext, wireIdFor = WireIdResolver(syncManager)::ofOrNull),
            manifestApplier = FileContentManifestApplier(
                syncManager = syncManager,
                cryptoManager = crypto,
                fileDatabase = readerFiles,
                contentBlobStore = store,
            ),
            contentRepair = ContentRepair { _, _, repaired ->
                repairs += repaired
                true
            },
            contentSegmentBytes = cut,
        )
        val observer = SyncObserver(
            sessionContext = proxy.sessionContext,
            syncManager = syncManager,
            cryptoManager = crypto,
            tombstoneRegistry = TombstoneRegistry(proxy.sessionContext, wireIdFor = localTestNaming),
            contentBlobStore = store,
            fileDatabase = uploaderFiles,
            realmRegistry = realms,
            contentSegmentBytes = cut,
        )

        /** A chunk blob of segment [index], not its manifest. */
        suspend fun aChunkRefOf(index: Int): String = processor.contentChunkRefs(segments[index].contentId)!!.first()

        suspend fun stream() = processor.openContentStreamByContentId(contentId, propertyId)

        /** The file on the uploading device, its row naming [contentId] and the hash of [held]. */
        fun holdFile(held: ByteArray = bytes, named: ByteArray = bytes) {
            uploaderFiles.writeRawByteArray(path, held)
            address.idByHash[entity.getDataIdHash()] = contentId
            address.pathByHash[entity.getDataIdHash()] = path
            address.hashByHash[entity.getDataIdHash()] = wholeFileHashOf(named)
            processor.rememberEntity(entity)
        }

        suspend fun upload() = observer.emitFileContent(entity, propertyId, path)
        val indexRef = manifestContentRef(contentId)

        /** Every segment on the relay as its own content object, by the real emit. */
        suspend fun emitSegments() {
            for (segment in segments) {
                val segmentPath = "/segment-${segment.index}.bin"
                val holder = DataId.StringDataId.create(proxy.tContext, SyntheticTestData.ID, segmentPath)
                uploaderFiles.writeRawByteArray(segmentPath, slice(segment.index))
                address.idByHash[holder.getDataIdHash()] = segment.contentId
                address.pathByHash[holder.getDataIdHash()] = segmentPath
                address.hashByHash[holder.getDataIdHash()] = wholeFileHashOf(slice(segment.index))
                observer.emitFileContent(holder, propertyId, segmentPath)
            }
            address.idByHash[entity.getDataIdHash()] = contentId
            address.pathByHash[entity.getDataIdHash()] = path
            address.hashByHash[entity.getDataIdHash()] = wholeFileHashOf(bytes)
            processor.rememberEntity(entity)
        }

        fun putIndex(
            at: String = contentId,
            fileId: String = contentId,
            totalSize: Long = bytes.size.toLong(),
            wholeFileHash: String = wholeFileHashOf(bytes),
            sizes: List<Long> = segments.map { it.size },
            hashes: List<String> = segments.map { wholeFileHashOf(slice(it.index)) },
            formatVersion: Int = TENSHU_STORAGE_FORMAT_VERSION,
        ) {
            val index = FileSegmentIndexPayload.create(
                context = proxy.tContext,
                fileId = fileId,
                propertyId = propertyId,
                totalSize = totalSize,
                wholeFileHash = wholeFileHash,
                segments = sizes.zip(hashes).map { (size, hash) -> FileSegmentRef.create(proxy.tContext, size, hash) },
            )
            // Sealed with the stamp the real emit gave a segment's manifest: a payload whose stamp
            // names no service is dropped where a service has a migration chain.
            val key = syncManager.getDerivedKeys()!!.sharedIdentityKey
            val stamp = BlockPayloadEnvelope.open(crypto.decrypt(store.chunks.getValue(manifestContentRef(segments[0].contentId)), key))!!.stampBytes
            val plain = BlockPayloadEnvelope.seal(org.tenshu.core.common.parser.BinarySerializer().serialize(index), stamp, formatVersion)
            store.chunks[manifestContentRef(at)] = crypto.encrypt(plain, key)
        }

        suspend fun fetch() = processor.resolveContentManifest(entity, contentId, propertyId)

        fun assertNothingDelivered(why: String) {
            assertNull(readerFiles.readBytes(path), why)
            assertNull(readerFiles.readBytes("$path.tenshu-partial"), "no partial file may be left: $why")
            assertEquals(emptyList(), repairs, "nothing the relay served may start a repair: $why")
        }
    }

    @Test
    fun theFixtureIsThreeSegments_theLastShort() {
        assertEquals(listOf(cut, cut, 1_000L), segments.map { it.size })
    }

    @Test
    fun segmentedContent_isFetchedIntoOneFile_inOrder() = runTest {
        val f = Fixture()
        f.emitSegments()
        f.putIndex()

        f.fetch()

        assertContentEquals(bytes, f.readerFiles.readBytes(path)?.get())
        assertNull(f.readerFiles.readBytes("$path.tenshu-partial"))
    }

    @Test
    fun withNoIndexYet_nothingIsDelivered_thoughEverySegmentIsThere() = runTest {
        val f = Fixture()
        f.emitSegments()

        f.fetch()

        assertNull(f.readerFiles.readBytes(path))
        assertEquals(listOf(contentId), f.repairs, "no index is what an upload in flight, or a dangling row, looks like")
    }

    @Test
    fun aMissingSegment_deliversNothing() = runTest {
        for (missing in segments.indices) {
            val f = Fixture()
            f.emitSegments()
            f.putIndex()
            f.store.chunks.remove(manifestContentRef(segmentContentId(contentId, missing)))

            f.fetch()

            f.assertNothingDelivered("segment $missing has no manifest")
        }
    }

    @Test
    fun twoSegmentsServedInEachOthersPlace_deliverNothing() = runTest {
        val f = Fixture()
        f.emitSegments()
        f.putIndex()
        val first = manifestContentRef(segmentContentId(contentId, 0))
        val second = manifestContentRef(segmentContentId(contentId, 1))
        val held = f.store.chunks.getValue(first)
        f.store.chunks[first] = f.store.chunks.getValue(second)
        f.store.chunks[second] = held

        f.fetch()

        f.assertNothingDelivered("each segment's manifest names its own id")
    }

    @Test
    fun anIndexThatStatesAnotherHashForASegment_deliversNothing() = runTest {
        val f = Fixture()
        f.emitSegments()
        val hashes = segments.map { wholeFileHashOf(slice(it.index)) }
        f.putIndex(hashes = listOf(hashes[0], hashes[2], hashes[2]))

        f.fetch()

        f.assertNothingDelivered("the index is what says which content each segment is")
    }

    @Test
    fun anIndexThatStatesAnotherWholeHash_deliversNothing() = runTest {
        val f = Fixture()
        f.emitSegments()
        f.putIndex(wholeFileHash = wholeFileHashOf(slice(0)))

        f.fetch()

        f.assertNothingDelivered("every segment verified, the whole did not")
    }

    @Test
    fun anIndexThatDoesNotDescribeTheseSegments_deliversNothing() = runTest {
        val hashes = segments.map { wholeFileHashOf(slice(it.index)) }
        val cases: List<Fixture.() -> Unit> = listOf(
            // The file cut short by a segment, with a total that agrees with what is listed. ⚠ A
            // well-formed index of a shorter file: only the whole-file hash stops it here, and an
            // index that also stated the shorter file's hash would be that file (T-R-09).
            { putIndex(totalSize = 2 * cut, sizes = listOf(cut, cut), hashes = hashes.take(2)) },
            // The right total, a segment left out.
            { putIndex(sizes = listOf(cut, 1_000L), hashes = listOf(hashes[0], hashes[2])) },
            // Lengths that are not the cut's.
            { putIndex(sizes = listOf(cut + 1, cut - 1, 1_000L)) },
            // One content object, which has a manifest and never an index.
            { putIndex(totalSize = 1_000L, sizes = listOf(1_000L), hashes = hashes.takeLast(1)) },
        )
        for ((number, case) in cases.withIndex()) {
            val f = Fixture()
            f.emitSegments()
            f.case()

            f.fetch()

            f.assertNothingDelivered("case $number")
        }
    }

    @Test
    fun anIndexFromANewerBuild_isNeedsUpdate_notMissing() = runTest {
        val f = Fixture()
        f.emitSegments()
        f.putIndex(formatVersion = TENSHU_STORAGE_FORMAT_VERSION + 1)

        assertFailsWith<TenshuException> { f.fetch() }

        f.assertNothingDelivered("an index this build cannot read waits for an update")
    }

    @Test
    fun aDeviceHoldingTheBytes_doesNotUploadThemAgainOverAnIndex() = runTest {
        val f = Fixture()
        f.emitSegments()
        f.putIndex()
        f.uploaderFiles.writeRawByteArray(path, bytes)
        val index = f.store.chunks.getValue(manifestContentRef(contentId))
        val attemptsBefore = f.store.attemptedRefs.size

        f.observer.ensureContentOnRelay(f.entity, propertyId, path, contentId)

        assertEquals(attemptsBefore, f.store.attemptedRefs.size, "segmented content is not re-uploaded as one object")
        assertTrue(index.contentEquals(f.store.chunks.getValue(manifestContentRef(contentId))), "the index stands")
    }

    @Test
    fun anotherContentsIndexServedHere_isRefused() = runTest {
        val f = Fixture()
        f.emitSegments()
        f.putIndex(at = contentId, fileId = "cid-other")

        f.fetch()

        f.assertNothingDelivered("the index names the content it describes")
    }

    @Test
    fun aChunkOfOneSegmentGone_deliversNothing_andTheNextFetchSucceedsOnceItIsBack() = runTest {
        val f = Fixture()
        f.emitSegments()
        f.putIndex()
        val manifestRefs = segments.map { manifestContentRef(it.contentId) }.toSet() + manifestContentRef(contentId)
        val chunkRef = f.store.chunks.keys.first { it !in manifestRefs }
        val held = f.store.chunks.remove(chunkRef)!!

        f.fetch()
        f.assertNothingDelivered("a chunk is missing")

        f.store.chunks[chunkRef] = held
        f.fetch()
        assertTrue(bytes.contentEquals(f.readerFiles.readBytes(path)?.get()))
    }

    @Test
    fun aStream_readsAcrossSegments_andSeeks() = runTest {
        val f = Fixture()
        f.emitSegments()
        f.putIndex()
        val stream = f.stream() as SegmentedContentSession

        assertEquals(bytes.size.toLong(), stream.totalSize)
        // The end first, as a player looking for a trailing index does.
        assertContentEquals(bytes.copyOfRange(bytes.size - 500, bytes.size), stream.readRange(bytes.size - 500L, 4_096))
        // Across both boundaries in one read.
        val from = cut.toInt() - 10
        assertContentEquals(bytes.copyOfRange(from, bytes.size), stream.readRange(from.toLong(), bytes.size))
        assertContentEquals(bytes.copyOfRange(0, 10), stream.readRange(0, 10))
        assertContentEquals(ByteArray(0), stream.readRange(bytes.size.toLong(), 10))
        assertTrue(stream.openSegmentCount <= 2, "segment streams held: ${stream.openSegmentCount}")
    }

    @Test
    fun aStream_servesNothingOfASegmentThatIsGoneOrSwapped_andTheOthersStillRead() = runTest {
        val f = Fixture()
        f.emitSegments()
        f.putIndex()
        val first = manifestContentRef(segments[0].contentId)
        val second = manifestContentRef(segments[1].contentId)

        val held = f.store.chunks.remove(second)!!
        var stream = f.stream()!!
        assertNull(stream.readRange(cut, 10), "the second segment is gone")
        assertNull(stream.readRange(cut - 5, 10), "a read reaching into it serves no part")
        assertContentEquals(bytes.copyOfRange(0, 10), stream.readRange(0, 10))

        f.store.chunks[second] = f.store.chunks.getValue(first)
        stream = f.stream()!!
        assertNull(stream.readRange(cut, 10), "the first segment served as the second")

        f.store.chunks[second] = held
        assertContentEquals(bytes.copyOfRange(cut.toInt(), cut.toInt() + 10), f.stream()!!.readRange(cut, 10))
    }

    @Test
    fun aStream_isNotOpenedForAnIndexOfAnotherProperty_orWithNoIndex() = runTest {
        val f = Fixture()
        f.emitSegments()
        assertNull(f.stream(), "no index yet")
        f.putIndex()
        assertNull(f.processor.openContentStreamByContentId(contentId, "another/property"))
    }

    @Test
    fun segmentedContent_isOnTheRelay_onlyWithEverySegmentWhole() = runTest {
        val f = Fixture()
        f.emitSegments()
        f.putIndex()
        suspend fun asked() = f.observer.contentResolvability(f.entity, contentId)

        assertEquals(ContentResolvability.RESOLVABLE, asked())

        // ⚠ Unknown, never absent, for each: "absent" is what a caller uploads or gives up on.
        val chunk = f.aChunkRefOf(1)
        val heldChunk = f.store.chunks.remove(chunk)!!
        assertEquals(ContentResolvability.UNKNOWN, asked(), "a chunk of the second segment is gone")
        f.store.chunks[chunk] = heldChunk

        val last = manifestContentRef(segments[2].contentId)
        val heldManifest = f.store.chunks.remove(last)!!
        assertEquals(ContentResolvability.UNKNOWN, asked(), "the last segment's manifest is gone")

        f.store.chunks[last] = f.store.chunks.getValue(manifestContentRef(segments[0].contentId))
        assertEquals(ContentResolvability.UNKNOWN, asked(), "another segment served as the last")
        f.store.chunks[last] = heldManifest

        f.putIndex(hashes = segments.map { wholeFileHashOf(slice(0)) })
        assertEquals(ContentResolvability.UNKNOWN, asked(), "the index states other segments than are there")

        f.putIndex()
        assertEquals(ContentResolvability.RESOLVABLE, asked())
    }

    @Test
    fun aFileOverTheCut_isUploadedAsSegments_thenTheIndex_andFetchedWhole() = runTest {
        val f = Fixture()
        f.holdFile()

        assertTrue(f.upload())

        assertEquals(f.indexRef, f.store.attemptedRefs.last(), "the index is the last thing written")
        val described = f.store.describedContents.associate { it.contentId to it.refs }
        assertEquals(listOf(f.indexRef), described[contentId], "the index is the file content's one blob")
        segments.forEach { assertTrue(manifestContentRef(it.contentId) in described.getValue(it.contentId)) }
        f.fetch()
        assertContentEquals(bytes, f.readerFiles.readBytes(path)?.get())
        assertEquals(ContentResolvability.RESOLVABLE, f.observer.contentResolvability(f.entity, contentId))
    }

    @Test
    fun anUploadThatDropsPartway_leavesNoIndex_andTheRetrySendsOnlyWhatIsMissing() = runTest {
        val f = Fixture()
        f.holdFile()
        // The first segment lands whole (its two chunks and its manifest), then the link drops.
        f.store.failPutsAfterCount = 3

        assertFalse(f.upload())
        assertNull(f.store.chunks[f.indexRef], "no index while a segment is missing")
        f.fetch()
        assertNull(f.readerFiles.readBytes(path), "a reader sees none of a file whose upload is not finished")

        f.store.failPutsAfterCount = null
        val firstSegmentBlobs = f.store.chunks.keys.toSet()
        val attemptsBefore = f.store.attemptedRefs.size
        assertTrue(f.observer.repairFileContent(f.entity, propertyId, path))

        val resent = f.store.attemptedRefs.drop(attemptsBefore)
        assertTrue(resent.none { it in firstSegmentBlobs }, "the segment that landed is not sent again")
        assertEquals(6, resent.size, "a segment of two chunks, one of one, a manifest each, and the index")
        f.fetch()
        assertContentEquals(bytes, f.readerFiles.readBytes(path)?.get())
    }

    /** ⚠⚠ A segment sent again whole under a new key leaves its first chunks on the relay with no description. */
    @Test
    fun anUploadThatDropsInsideASegment_resumesThatSegment_andSendsNoChunkTwice() = runTest {
        val f = Fixture()
        f.holdFile()
        // One chunk of the first segment lands, then the link drops.
        f.store.failPutsAfterCount = 1
        assertFalse(f.upload())
        val landed = f.store.chunks.keys.single()

        f.store.failPutsAfterCount = null
        val attemptsBefore = f.store.attemptedRefs.size
        assertTrue(f.observer.repairFileContent(f.entity, propertyId, path))

        val resent = f.store.attemptedRefs.drop(attemptsBefore)
        assertEquals(8, resent.size, "the first segment's other chunk and manifest, two more segments, the index: $resent")
        assertTrue(landed in f.processor.contentChunkRefs(segments[0].contentId)!!, "and the segment's manifest names it")
        assertEquals(resent.size + 1, f.store.chunks.size, "nothing on the relay that no manifest names")
        f.fetch()
        assertContentEquals(bytes, f.readerFiles.readBytes(path)?.get())
    }

    /**
     * ⚠⚠ The entry holds the second segment's progress while the first is sent again: the first must not count the
     * second's landed chunks as its own, and landing it must not drop what the second resumes from.
     */
    @Test
    fun progressParkedForOneSegment_isNotAnothers_andSurvivesTheOtherLanding() = runTest {
        val f = Fixture()
        f.holdFile()
        // The first segment (two chunks, a manifest) and one chunk of the second.
        f.store.failPutsAfterCount = 4
        assertFalse(f.upload())
        val parkedChunk = f.store.chunks.keys.last()
        // The relay loses a chunk of the first segment, so it is sent again whole.
        f.store.chunks.remove(f.aChunkRefOf(0))

        f.store.failPutsAfterCount = null
        val attemptsBefore = f.store.attemptedRefs.size
        assertTrue(f.observer.repairFileContent(f.entity, propertyId, path))

        val resent = f.store.attemptedRefs.drop(attemptsBefore)
        assertEquals(8, resent.size, "the first segment whole, the second's other chunk and manifest, the last, the index: $resent")
        assertTrue(parkedChunk in f.processor.contentChunkRefs(segments[1].contentId)!!, "the second segment resumed")
        f.fetch()
        assertContentEquals(bytes, f.readerFiles.readBytes(path)?.get())
    }

    /** ⚠⚠ Progress kept past a segment's landing would later stand for chunks the relay no longer holds. */
    @Test
    fun aSegmentThatLanded_keepsNoProgress_soALaterLossIsSentWhole() = runTest {
        val f = Fixture()
        f.holdFile()
        // Both chunks of the first segment land and its manifest does not: every chunk is parked.
        f.store.failPutsAfterCount = 2
        assertFalse(f.upload())
        // The retry lands everything but the index, so the entry stays.
        f.store.failPutsAfterCount = null
        f.store.failPutsForRefs += f.indexRef
        assertFalse(f.observer.repairFileContent(f.entity, propertyId, path))
        f.store.chunks.remove(f.aChunkRefOf(0))

        f.store.failPutsForRefs.clear()
        assertTrue(f.observer.repairFileContent(f.entity, propertyId, path))

        f.fetch()
        assertContentEquals(bytes, f.readerFiles.readBytes(path)?.get(), "the first segment's manifest names only chunks that are there")
    }

    @Test
    fun whenTheRelayCannotBeAsked_noSegmentIsSent() = runTest {
        val f = Fixture()
        f.holdFile()
        assertTrue(f.upload())
        f.store.chunks.remove(f.indexRef)
        f.store.presenceUnknown = true
        val attemptsBefore = f.store.attemptedRefs.size

        assertFalse(f.observer.repairFileContent(f.entity, propertyId, path))

        assertEquals(emptyList(), f.store.attemptedRefs.drop(attemptsBefore), "a segment the relay may hold is not sent again")
    }

    /** ⚠⚠ What a device may publish is its platform's to say: a file fetched from another device is larger than it. */
    @Test
    fun contentLargerThanThisDevicePublishes_isNotSent_andOneAtTheLimitIs() = runTest {
        val under = Fixture(largestUpload = bytes.size - 1L)
        under.holdFile()
        assertFalse(under.upload())
        assertEquals(emptyList(), under.store.attemptedRefs)
        assertEquals(0, under.observer.deferredContentFigures().count, "and nothing waits in the journal for it")

        val at = Fixture(largestUpload = bytes.size.toLong())
        at.holdFile()
        assertTrue(at.upload())
    }

    @Test
    fun bytesThatAreNotTheContentTheRowNames_sendNothing() = runTest {
        val f = Fixture()
        f.holdFile(held = ByteArray(bytes.size) { 7 })

        assertFalse(f.upload())

        assertEquals(emptyList(), f.store.attemptedRefs)
    }

    @Test
    fun aSegmentLostOnTheRelay_isSentAgainAlone_whenTheContentIsEnsured() = runTest {
        val f = Fixture()
        f.holdFile()
        assertTrue(f.upload())
        val lost = f.aChunkRefOf(1)
        f.store.chunks.remove(lost)
        val attemptsBefore = f.store.attemptedRefs.size

        f.observer.ensureContentOnRelay(f.entity, propertyId, path, contentId)

        val resent = f.store.attemptedRefs.drop(attemptsBefore)
        assertEquals(4, resent.size, "the second segment's two chunks and manifest, and the index: $resent")
        assertEquals(ContentResolvability.RESOLVABLE, f.observer.contentResolvability(f.entity, contentId))
        f.fetch()
        assertContentEquals(bytes, f.readerFiles.readBytes(path)?.get())
    }

    @Test
    fun contentAtTheCut_staysOneObject() = runTest {
        val f = Fixture()
        f.holdFile(held = bytes.copyOf(cut.toInt()), named = bytes.copyOf(cut.toInt()))

        assertTrue(f.upload())

        assertEquals(1, f.store.describedContents.size)
        assertEquals(3, f.store.attemptedRefs.size, "two chunks and their manifest")
    }

    @Test
    fun aSegmentWhoseDescribeFailed_isDescribedByTheNextPublish() = runTest {
        val f = Fixture()
        f.holdFile()
        f.store.failDeclarations = true
        assertTrue(f.upload(), "the bytes are on the relay")
        assertEquals(emptyList(), f.store.describedContents)

        f.store.failDeclarations = false
        val attemptsBefore = f.store.attemptedRefs.size
        assertTrue(f.upload(), "an undeclared publish is not done")

        val described = f.store.describedContents.map { it.contentId }.toSet()
        assertEquals(segments.map { it.contentId }.toSet() + contentId, described)
        assertEquals(listOf(f.indexRef), f.store.attemptedRefs.drop(attemptsBefore), "no segment is sent again")
    }

    @Test
    fun aSegmentTheRelayFreed_stopsThePublish_withNoIndex() = runTest {
        val f = Fixture()
        f.holdFile()
        f.store.failPutsAfterCount = 3
        assertFalse(f.upload())
        f.store.failPutsAfterCount = null
        f.store.freedContentIds += segments[0].contentId

        assertFalse(f.observer.repairFileContent(f.entity, propertyId, path))

        assertNull(f.store.chunks[f.indexRef], "no index over a segment the relay is deleting")
    }

    @Test
    fun aFreedSegment_isReUploadedAlone_forARevive_andSoIsTheIndex() = runTest {
        val f = Fixture()
        f.holdFile()
        assertTrue(f.upload())
        val before = f.store.attemptedRefs.size

        val segment = f.observer.reuploadForRevive(f.entity, segmentPropertyId(propertyId, 1), segments[1].contentId)

        val refs = (segment as ReviveUpload.Uploaded).refs
        assertEquals(3, refs.size, "the second segment's two chunks and its manifest")
        assertTrue(manifestContentRef(segments[1].contentId) in refs)
        assertEquals(refs.toSet(), f.store.attemptedRefs.drop(before).toSet(), "nothing else is sent")

        val index = f.observer.reuploadForRevive(f.entity, propertyId, contentId)
        assertEquals(ReviveUpload.Uploaded(listOf(f.indexRef)), index)
        f.fetch()
        assertContentEquals(bytes, f.readerFiles.readBytes(path)?.get())
    }

    @Test
    fun aRevive_sendsNothing_forASegmentTheRowDoesNotName_orBytesThatAreNotTheContent() = runTest {
        val f = Fixture()
        f.holdFile()
        assertTrue(f.upload())
        val before = f.store.attemptedRefs.size

        assertEquals(ReviveUpload.NotNow, f.observer.reuploadForRevive(f.entity, segmentPropertyId(propertyId, 1), segments[0].contentId))
        assertEquals(ReviveUpload.NotNow, f.observer.reuploadForRevive(f.entity, segmentPropertyId(propertyId, 9), segments[1].contentId))
        f.holdFile(held = ByteArray(bytes.size) { 7 })
        assertEquals(ReviveUpload.NotNow, f.observer.reuploadForRevive(f.entity, segmentPropertyId(propertyId, 1), segments[1].contentId))
        assertEquals(ReviveUpload.NotNow, f.observer.reuploadForRevive(f.entity, propertyId, contentId))

        assertEquals(before, f.store.attemptedRefs.size)
    }

    @Test
    fun segmentedContent_namesNoChunksOfItsOwn_andASegmentItsOwn() = runTest {
        val f = Fixture()
        f.holdFile()
        assertTrue(f.upload())

        // Not null, which the declaration backfill reads as unreadable: it adds the index's own ref itself.
        assertEquals(emptyList(), f.processor.contentChunkRefs(contentId))
        assertEquals(2, f.processor.contentChunkRefs(segments[0].contentId)?.size)
    }

    @Test
    fun segmentedContent_isCopiedIntoASharedRealm_segmentBySegment_withARebuiltIndexLast() = runTest {
        val f = Fixture(shared = true)
        f.holdFile()
        assertTrue(f.upload())
        val shared = "tenshu/file/sharedFile/data"

        // ⚠⚠ Only to a caller that writes the row with the index's size.
        assertNull(f.observer.copyContentToRealm(contentId, "shared-1", shared))
        val before = f.sharedStore.attemptedRefs.size
        val copy = assertNotNull(f.observer.copyContentOrSegmentsToRealm(contentId, "shared-1", shared))

        assertEquals(bytes.size.toLong(), copy.segmentedSize)
        assertEquals(listOf(f.indexRef), copy.refs, "the index alone is this content's own")
        assertEquals(segments.map { it.contentId }, copy.segments.map { it.contentId })
        copy.segments.zip(segments).forEach { (placed, segment) ->
            val chunks = ((segment.size + FileContentChunkSizeBytes - 1) / FileContentChunkSizeBytes).toInt()
            assertEquals(chunks + 1, placed.refs.toSet().size, "segment ${segment.index}: its chunks and its manifest")
            assertTrue(manifestContentRef(segment.contentId) in placed.refs)
        }
        assertEquals(f.indexRef, f.sharedStore.attemptedRefs.drop(before).last(), "the index is written last")
        assertTrue((copy.refs + copy.segments.flatMap { it.refs }).all { it in f.sharedStore.chunks })

        // What a member's reader holds it to: sealed under the realm's key, naming the shared property.
        val manifests = KeyScopedManifests(f.proxy.sessionContext, f.crypto, emptyList())
        val index = assertNotNull(manifests.openIndex(f.sharedStore.chunks.getValue(f.indexRef), contentId, sharedKeys, cut))
        assertEquals(shared, index.propertyId.get())
        assertEquals(wholeFileHashOf(bytes), index.wholeFileHash.get())
        assertEquals(bytes.size.toLong(), index.totalSize.get())
        segments.forEach { segment ->
            val manifest = assertNotNull(
                manifests.open(f.sharedStore.chunks.getValue(manifestContentRef(segment.contentId)), segment.contentId, sharedKeys)
            )
            assertNotNull(index.ifSegment(segment.index, manifest), "segment ${segment.index} is what the rebuilt index says")
        }
        assertTrue(f.observer.readableUnderCurrentKey(contentId, "shared-1"))
        val first = assertNotNull(
            manifests.open(f.sharedStore.chunks.getValue(manifestContentRef(segments[0].contentId)), segments[0].contentId, sharedKeys)
        )
        assertEquals(shared, first.propertyId.get())

        // Described as N + 1 contents, in one request, in a realm whose rows push edges.
        f.proxy.sessionContext.saveData(
            org.tenshu.identity.RealmReclaim.create(f.proxy.tContext, "shared-1", org.tenshu.identity.RealmReclaim.State.COMPLETE)
        )
        assertTrue(f.observer.admitRealmRows("shared-1", listOf(copy)))
        assertEquals((listOf(contentId) + segments.map { it.contentId }).toSet(), f.sharedStore.describedContents.map { it.contentId }.toSet())

        // Copied again, nothing is rewritten.
        val again = f.sharedStore.attemptedRefs.size
        assertEquals(copy, f.observer.copyContentOrSegmentsToRealm(contentId, "shared-1", shared))
        assertEquals(again, f.sharedStore.attemptedRefs.size)
    }

    @Test
    fun theBackfillsPlaceStep_answersWithEverySegment_andARevivePutsOnlyTheIndexBack() = runTest {
        val f = Fixture(shared = true)
        f.holdFile()
        assertTrue(f.upload())

        val placed = f.observer.placeRealmContent(contentId, "shared-1")
        assertTrue(placed is RealmContentDescribe.Described, "placed: $placed")
        assertEquals(bytes.size.toLong(), placed.segmentedSize)
        assertEquals((listOf(contentId) + segments.map { it.contentId }).toSet(), placed.contentsOf(contentId).keys)
        assertEquals(true, f.observer.hasPersonalSource(contentId))

        val before = f.sharedStore.attemptedRefs.size
        val revived = f.observer.reviveRealmContent(contentId, "shared-1")
        assertTrue(revived is RealmContentDescribe.Freed, "revived: $revived")
        assertEquals(listOf(f.indexRef), revived.refs)
        assertEquals(listOf(f.indexRef), f.sharedStore.attemptedRefs.drop(before), "a freed segment is revived by its own id")

        // Also when the sweep took a segment's manifest: the index's revive still sends nothing of the segment.
        f.sharedStore.chunks.remove(manifestContentRef(segments[0].contentId))
        val swept = f.sharedStore.attemptedRefs.size
        assertTrue(f.observer.reviveRealmContent(contentId, "shared-1") is RealmContentDescribe.Freed)
        assertEquals(listOf(f.indexRef), f.sharedStore.attemptedRefs.drop(swept))

        // And a freed segment, by its own id, as the content it is.
        val segment = f.observer.reviveRealmContent(segments[1].contentId, "shared-1")
        assertTrue(segment is RealmContentDescribe.Freed && segment.segmentedSize == null, "segment: $segment")
        assertTrue(manifestContentRef(segments[1].contentId) in segment.refs)
    }

    /** `shared-realm-lifecycle.md` §5.6 for segmented content: after a rotation, each segment and then the index get a copy under the new key. */
    @Test
    fun aRotation_copiesEverySegmentsManifest_thenTheIndex_underTheNewKey() = runTest {
        val f = Fixture(shared = true)
        f.holdFile()
        assertTrue(f.upload())
        assertNotNull(f.observer.copyContentOrSegmentsToRealm(contentId, "shared-1", "tenshu/file/sharedFile/data"))
        val next = org.tenshu.core.security.SyncCryptoManager.DerivedKeys(ByteArray(32) { 0x55 }, ByteArray(32) { 0x66 })
        val tag = manifestKeyTag(next.sharedIdentityKey)
        val manifests = KeyScopedManifests(f.proxy.sessionContext, f.crypto, emptyList())
        val originals = f.sharedStore.chunks.toMap()

        // A segment that disagrees with the index is not copied: segment 0's manifest where segment 1's belongs.
        val second = manifestContentRef(segments[1].contentId)
        f.sharedStore.chunks[second] = originals.getValue(manifestContentRef(segments[0].contentId))
        assertEquals(KeyScopedManifests.Result.FAILED, manifests.ensureCopy(contentId, next, listOf(sharedKeys), f.sharedStore))
        assertTrue(keyScopedManifestRefOf(contentId, tag) !in f.sharedStore.chunks)
        f.sharedStore.chunks[second] = originals.getValue(second)

        // A segment the relay cannot serve fails the content, and no index is written for the new key.
        val lost = manifestContentRef(segments[2].contentId)
        f.sharedStore.chunks.remove(lost)
        assertEquals(KeyScopedManifests.Result.FAILED, manifests.ensureCopy(contentId, next, listOf(sharedKeys), f.sharedStore))
        assertTrue(keyScopedManifestRefOf(contentId, tag) !in f.sharedStore.chunks)
        f.sharedStore.chunks[lost] = originals.getValue(lost)

        val before = f.sharedStore.attemptedRefs.size
        assertEquals(KeyScopedManifests.Result.COPIED, manifests.ensureCopy(contentId, next, listOf(sharedKeys), f.sharedStore))
        assertEquals(keyScopedManifestRefOf(contentId, tag), f.sharedStore.attemptedRefs.drop(before).last(), "the index's copy is written last")
        val index = assertNotNull(
            manifests.openIndex(f.sharedStore.chunks.getValue(keyScopedManifestRefOf(contentId, tag)), contentId, next, cut)
        )
        segments.forEach { segment ->
            val copy = f.sharedStore.chunks.getValue(keyScopedManifestRefOf(segment.contentId, tag))
            assertNotNull(index.ifSegment(segment.index, assertNotNull(manifests.open(copy, segment.contentId, next))))
        }
        originals.forEach { (ref, cipher) -> assertTrue(f.sharedStore.chunks[ref].contentEquals(cipher), "$ref is never rewritten") }

        val again = f.sharedStore.attemptedRefs.size
        assertEquals(KeyScopedManifests.Result.NOT_NEEDED, manifests.ensureCopy(contentId, next, listOf(sharedKeys), f.sharedStore))
        assertEquals(again, f.sharedStore.attemptedRefs.size)

        // A segment's copy the relay lost is written again on the next run.
        f.sharedStore.chunks.remove(keyScopedManifestRefOf(segments[1].contentId, tag))
        assertEquals(KeyScopedManifests.Result.COPIED, manifests.ensureCopy(contentId, next, listOf(sharedKeys), f.sharedStore))
        assertTrue(keyScopedManifestRefOf(segments[1].contentId, tag) in f.sharedStore.chunks)
    }

    @Test
    fun aSegmentGoneFromThePersonalRelay_failsTheCopy_andNoIndexIsWritten() = runTest {
        val f = Fixture(shared = true)
        f.holdFile()
        assertTrue(f.upload())
        f.store.chunks.remove(manifestContentRef(segments[2].contentId))

        assertNull(f.observer.copyContentOrSegmentsToRealm(contentId, "shared-1", "tenshu/file/sharedFile/data"))
        assertTrue(f.indexRef !in f.sharedStore.chunks)
    }

    @Test
    fun aSegmentThatDisagreesWithTheIndex_failsTheCopy_beforeAnythingIsCopied() = runTest {
        val f = Fixture(shared = true)
        f.holdFile()
        assertTrue(f.upload())
        // Segment 0's manifest served where segment 1's belongs: a manifest of other content.
        f.store.chunks[manifestContentRef(segments[1].contentId)] = f.store.chunks.getValue(manifestContentRef(segments[0].contentId))

        assertNull(f.observer.copyContentOrSegmentsToRealm(contentId, "shared-1", "tenshu/file/sharedFile/data"))
        assertTrue(f.indexRef !in f.sharedStore.chunks)
    }
}
