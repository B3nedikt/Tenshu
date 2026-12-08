package org.tenshu.sync.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.common.SyntheticListHolder
import org.tenshu.core.common.SyntheticListOwner
import org.tenshu.core.common.SyntheticTestData
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.proxy.ExternalPropertyWriter
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.core.common.util.sha256
import org.tenshu.core.common.util.toHexLower
import org.tenshu.core.common.util.wholeFileHashOf
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.Data as FileData
import org.tenshu.core.file.File
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.shared.SharedFileThumbnails
import org.tenshu.core.schema.propertyRef
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.core.time.HybridLogicalClock
import org.tenshu.core.toTByteArray
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.file.proxy.FileBytesPropertyWriter
import org.tenshu.sync.DataBlockPayload
import org.tenshu.sync.DeltaBatchPayload
import org.tenshu.sync.FileChunkRef
import org.tenshu.sync.FileContentManifestPayload
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.SyncDelta
import org.tenshu.sync.common.BlockPayloadEnvelope
import org.tenshu.sync.common.EnvelopeAuth
import org.tenshu.sync.common.syncServiceCommonModule
import org.tenshu.sync.proxy.impl.OnDemandResolutionImpl
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A shared-realm processor writes only inside its own realm, and a shared file's content arrives only
 * through a manifest (threat model T-GR-09). Each refusal has a control beside it that the same
 * fixture applies, so a refusal cannot pass because the block never opened.
 */
class SharedRealmIngestBoundaryTest {

    private val realm = "realm-a"
    private val otherRealm = "realm-b"
    private val realmKeys = SyncCryptoManager.DerivedKeys(
        sharedIdentityKey = ByteArray(32) { 0x33 },
        sharedVolumeKey = ByteArray(32) { 0x44 },
    )
    private val storedBytes = byteArrayOf(1, 2, 3)
    private val incomingBytes = byteArrayOf(9, 9, 9)

    private inner class Fixture {
        val files = InMemoryFileDatabase()
        val proxy = TestProxy(
            schemaRegistry = createSyntheticTestRegistry().apply {
                registerConfig(syncServiceCommonModule)
                registerConfig(fileServiceCommonModule)
            },
            additionalComponents = mapOf(ExternalPropertyWriter.ID to FileBytesPropertyWriter(files)),
        )
        val context: TContext = proxy.tContext
        val execution = proxy.sessionContext
        val crypto = context.syncCryptoManager()
        val syncManager = SyncManagerImpl(
            context = context,
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
        ).apply { initialize("mock phrase") }
        val wireIds = WireIdResolver(syncManager)
        val tombstones = TombstoneRegistry(execution, wireIdFor = wireIds::ofOrNull)
        val contentStore = InMemoryContentBlobStore(context)
        val repairs = mutableListOf<String>()
        val processor = SyncProcessor(
            wireIdResolver = wireIds,
            sessionContext = execution,
            syncManager = syncManager,
            cryptoManager = crypto,
            tombstoneRegistry = tombstones,
            manifestApplier = FileContentManifestApplier(
                syncManager = syncManager,
                cryptoManager = crypto,
                fileDatabase = files,
                contentBlobStore = contentStore,
                realmKeys = realmKeys,
            ),
            realmKeys = realmKeys,
            realmId = realm,
            contentRepair = ContentRepair { _, _, contentId ->
                repairs += contentId
                true
            },
        )
        val personalProcessor = SyncProcessor(
            wireIdResolver = wireIds,
            sessionContext = execution,
            syncManager = syncManager,
            cryptoManager = crypto,
            tombstoneRegistry = tombstones,
        )
        private var blocks = 0

        fun hlc(at: Long = 9_000_000L) = HybridLogicalClock.create(context, at, 0L, "writer")

        fun seal(payload: Data, target: String? = null, identityKey: ByteArray = realmKeys.sharedIdentityKey): SyncBlock =
            EnvelopeAuth.sealSyncBlock(
                crypto = crypto,
                context = context,
                blockId = "block-${blocks++}",
                ownerId = realm,
                hlc = hlc(),
                targetEntityIdHash = target,
                plaintext = BlockPayloadEnvelope.seal(BinarySerializer().serialize(payload), proxy.versionStampBytes()),
                identityKey = identityKey,
            )

        fun rowBlock(row: Data) = seal(DataBlockPayload.create(context, propertyId = null, value = row))

        fun propertyBlock(target: DataId, propertyId: String, identityKey: ByteArray = realmKeys.sharedIdentityKey) = seal(
            DataBlockPayload.create(context, propertyId = propertyId, value = incomingBytes.toTByteArray(context)),
            target = wireIds.of(target),
            identityKey = identityKey,
        )

        fun rowDelta(row: Data) = SyncDelta.create(
            context = context,
            hlc = hlc(),
            value = row,
            targetEntityIdHash = execution.getDataId(row)?.let(wireIds::of),
            propertyId = null,
            deltaId = "delta-${blocks++}",
        )

        fun propertyDelta(target: DataId, propertyId: String) = SyncDelta.create(
            context = context,
            hlc = hlc(),
            value = incomingBytes.toTByteArray(context),
            targetEntityIdHash = wireIds.of(target),
            propertyId = propertyId,
            deltaId = "delta-${blocks++}",
        )

        fun batch(vararg deltas: SyncDelta) = seal(DeltaBatchPayload.create(context, deltas.toList()))

        fun synthetic(key: String, value: Long) = Entity.create<SyntheticTestData>(
            context = context,
            composite = SyntheticTestData.Factory.create(context, name = key, value = value),
            properties = emptyMap(),
        )

        fun syntheticId(key: String): DataId = DataId.StringDataId.create(context, SyntheticTestData.ID, key)

        fun storedValue(key: String): Long? =
            (execution.database.getData(syntheticId(key)) as? SyntheticTestData)?.value?.get()

        fun sharedFile(
            fileId: String = "file-1",
            realmIdField: String = realm,
            key: String = SharedFile.compositeKey(realm, fileId),
            contentId: String = "",
        ): Entity<SharedFile> = Entity.create(
            context = context,
            composite = context.create<SharedFile>(
                type = SharedFile.ID,
                fields = listOf(realmIdField, fileId, SharedFile.ROOT_PARENT, "name", key, false, contentId),
            ),
            properties = emptyMap(),
        )

        fun sharedFileId(key: String): DataId = DataId.StringDataId.create(context, SharedFile.ID, key)

        /** A local file with a content id and bytes, for the tests that show it stays as it was. */
        fun storeLocalFile(path: String): DataId {
            val file = Entity.create<File>(context = context, composite = File.create(context, path)) {
                set(File.ContentId, "original")
            }
            execution.saveData(file)
            files.writeRawByteArray(path, storedBytes)
            return execution.getDataId(file)!!
        }

        fun contentIdOf(id: DataId): String? = execution.database.getData(id, asEntity = true)
            ?.let { execution.resolveProperty(it, propertyRef(File.ContentId.id)) as? TString }
            ?.get()

        /** A complete manifest whose chunk is in the store: every content gate passes for [incomingBytes]. */
        suspend fun manifest(contentId: String, propertyId: String): FileContentManifestPayload {
            val cek = ByteArray(32) { 0x55 }
            val cipher = crypto.encryptWithAad(incomingBytes, cek, fileChunkAad(contentId, 0, 1))
            val cipherHash = sha256(cipher).toHexLower()
            contentStore.putChunk("blob-$cipherHash", cipher)
            return FileContentManifestPayload.create(
                context = context,
                fileId = contentId,
                propertyId = propertyId,
                chunkCount = 1,
                totalSize = incomingBytes.size.toLong(),
                wholeFileHash = wholeFileHashOf(incomingBytes),
                chunks = listOf(FileChunkRef.create(context, "blob-$cipherHash", cipherHash)),
                wrappedCek = crypto.encryptWithAad(cek, realmKeys.sharedVolumeKey, cekWrapAad(contentId)),
            )
        }

        fun publishManifest(manifest: FileContentManifestPayload) {
            contentStore.chunks[manifestContentRef(manifest.fileId.get())] = crypto.encrypt(
                BlockPayloadEnvelope.seal(BinarySerializer().serialize(manifest), proxy.versionStampBytes()),
                realmKeys.sharedIdentityKey,
            )
        }
    }

    // ---- Rows ------------------------------------------------------------------------------------

    @Test
    fun aRowInThisRealmApplies() {
        val f = Fixture()
        f.processor.processSyncBlock(f.rowBlock(f.synthetic("$realm::row", 7L)))
        assertEquals(7L, f.storedValue("$realm::row"))
    }

    @Test
    fun aRowWithNoRealmNamespaceChangesNothing() {
        val f = Fixture()
        f.execution.saveData(f.synthetic("row", 1L))

        f.processor.processSyncBlock(f.rowBlock(f.synthetic("row", 2L)))

        assertEquals(1L, f.storedValue("row"))
    }

    @Test
    fun aRowInAnotherRealmChangesNothing() {
        val f = Fixture()
        f.execution.saveData(f.synthetic("$otherRealm::row", 1L))

        f.processor.processSyncBlock(f.rowBlock(f.synthetic("$otherRealm::row", 2L)))
        f.processor.processSyncBlock(f.rowBlock(f.synthetic("$otherRealm::new", 2L)))

        assertEquals(1L, f.storedValue("$otherRealm::row"))
        assertNull(f.storedValue("$otherRealm::new"))
    }

    @Test
    fun aKeyThatOnlyStartsWithTheRealmIdIsNotInTheRealm() {
        val f = Fixture()
        f.processor.processSyncBlock(f.rowBlock(f.synthetic("${realm}x::row", 2L)))
        f.processor.processSyncBlock(f.rowBlock(f.synthetic("$realm:row", 2L)))

        assertNull(f.storedValue("${realm}x::row"))
        assertNull(f.storedValue("$realm:row"))
    }

    @Test
    fun aLocalFileRowIsNotChangedByARealmBlock() {
        val f = Fixture()
        val id = f.storeLocalFile("/notes.txt")
        val incoming = Entity.create<File>(context = f.context, composite = File.create(f.context, "/notes.txt")) {
            set(File.ContentId, "replaced")
        }

        f.processor.processSyncBlock(f.rowBlock(incoming))

        assertEquals("original", f.contentIdOf(id))
    }

    @Test
    fun aFileRowIsNotRealmDataEvenUnderTheRealmNamespace() {
        val f = Fixture()
        val path = "$realm::/notes.txt"

        f.processor.processSyncBlock(f.rowBlock(File.create(f.context, path)))

        assertNull(f.execution.database.getData(DataId.StringDataId.create(f.context, File.ID, path)))
    }

    @Test
    fun aNestedRowIsHeldToTheSameBoundaryAsItsParent() {
        val f = Fixture()
        fun owner(itemKey: String) = SyntheticListOwner.Factory.create(
            f.context,
            name = "$realm::owner-$itemKey",
            holder = SyntheticListHolder.Factory.create(
                f.context,
                name = "$realm::holder-$itemKey",
                items = listOf(SyntheticTestData.Factory.create(f.context, name = itemKey, value = 5L)),
            ),
        )

        f.processor.processSyncBlock(f.rowBlock(owner("$realm::inside")))
        assertEquals(5L, f.storedValue("$realm::inside"), "control: a member inside the realm is stored")

        f.processor.processSyncBlock(f.rowBlock(owner("outside")))
        assertNull(f.storedValue("outside"))
    }

    @Test
    fun aDeltaBatchIsHeldToTheBoundaryDeltaByDelta() {
        val f = Fixture()
        f.execution.saveData(f.synthetic("row", 1L))

        f.processor.processSyncBlock(
            f.batch(f.rowDelta(f.synthetic("row", 2L)), f.rowDelta(f.synthetic("$realm::row", 7L))),
        )

        assertEquals(1L, f.storedValue("row"))
        assertEquals(7L, f.storedValue("$realm::row"), "control: the batch's in-realm delta applies")
    }

    // ---- Shared files ----------------------------------------------------------------------------

    @Test
    fun aConsistentSharedFileApplies() {
        val f = Fixture()
        f.processor.processSyncBlock(f.rowBlock(f.sharedFile()))
        assertNotNull(f.execution.database.getData(f.sharedFileId("$realm::file-1")))
    }

    @Test
    fun aSharedFileNamingAnotherRealmIsRefused() {
        val f = Fixture()
        f.processor.processSyncBlock(f.rowBlock(f.sharedFile(realmIdField = otherRealm)))
        assertNull(f.execution.database.getData(f.sharedFileId("$realm::file-1")))
    }

    @Test
    fun aSharedFileWhoseKeyIsNotDerivedFromItsIdIsRefused() {
        val f = Fixture()
        f.processor.processSyncBlock(f.rowBlock(f.sharedFile(fileId = "file-1", key = "$realm::file-2")))
        assertNull(f.execution.database.getData(f.sharedFileId("$realm::file-2")))
    }

    @Test
    fun aSharedFileIdMustBeOnePathSegment() {
        val f = Fixture()
        listOf("a/b", "a\\b", "..", ".", "", "a\u0000b", SharedFileThumbnails.DIRECTORY).forEach { fileId ->
            f.processor.processSyncBlock(f.rowBlock(f.sharedFile(fileId = fileId)))
            assertNull(
                f.execution.database.getData(f.sharedFileId(SharedFile.compositeKey(realm, fileId))),
                "file id '$fileId'",
            )
        }
    }

    // ---- Property blocks -------------------------------------------------------------------------

    @Test
    fun aPropertyBlockWritesNoSharedFileContent() {
        val f = Fixture()
        f.processor.processSyncBlock(f.rowBlock(f.sharedFile()))
        val id = f.sharedFileId("$realm::file-1")
        val path = "/.shared/$realm/file-1"
        f.files.writeRawByteArray(path, storedBytes)

        f.processor.processSyncBlock(f.propertyBlock(id, SharedFile.DATA_PROPERTY_ID))
        f.processor.processSyncBlock(f.batch(f.propertyDelta(id, SharedFile.DATA_PROPERTY_ID)))

        assertContentEquals(storedBytes, f.files.readBytes(path)?.get())
    }

    @Test
    fun aPropertyBlockWritesNoLocalFileContent() {
        val f = Fixture()
        val id = f.storeLocalFile("/notes.txt")

        f.processor.processSyncBlock(f.propertyBlock(id, File.FileData.id))
        f.processor.processSyncBlock(f.batch(f.propertyDelta(id, File.FileData.id)))

        assertContentEquals(storedBytes, f.files.readBytes("/notes.txt")?.get())
    }

    /** The boundary is the shared realm's alone: the user's own devices keep this path. */
    @Test
    fun thePersonalStreamStillAppliesAFilePropertyBlock() {
        val f = Fixture()
        val id = f.storeLocalFile("/notes.txt")

        f.personalProcessor.processSyncBlock(
            f.propertyBlock(id, File.FileData.id, identityKey = f.syncManager.getDerivedKeys()!!.sharedIdentityKey),
        )

        assertContentEquals(incomingBytes, f.files.readBytes("/notes.txt")?.get())
    }

    // ---- Manifests -------------------------------------------------------------------------------

    @Test
    fun aManifestBlockMaterialisesAnAdmittedSharedFile() = runTest {
        val f = Fixture()
        f.processor.processSyncBlock(f.rowBlock(f.sharedFile()))
        val id = f.sharedFileId("$realm::file-1")
        val path = "/.shared/$realm/file-1"
        f.files.writeRawByteArray(path, storedBytes)

        f.processor.processSyncBlockAsync(
            f.seal(f.manifest("c1", SharedFile.DATA_PROPERTY_ID), target = f.wireIds.of(id)),
        )

        assertContentEquals(incomingBytes, f.files.readBytes(path)?.get(), "control: the manifest applied")
    }

    @Test
    fun aManifestBlockForALocalFileWritesNothing() = runTest {
        val f = Fixture()
        val id = f.storeLocalFile("/notes.txt")

        listOf(File.FileData.id, SharedFile.DATA_PROPERTY_ID).forEach { property ->
            f.processor.processSyncBlockAsync(f.seal(f.manifest("c1", property), target = f.wireIds.of(id)))
        }

        assertContentEquals(storedBytes, f.files.readBytes("/notes.txt")?.get())
    }

    @Test
    fun aManifestBlockForAnotherPropertyOfASharedFileWritesNothing() = runTest {
        val f = Fixture()
        f.processor.processSyncBlock(f.rowBlock(f.sharedFile()))
        val id = f.sharedFileId("$realm::file-1")
        val path = "/.shared/$realm/file-1"
        f.files.writeRawByteArray(path, storedBytes)

        f.processor.processSyncBlockAsync(f.seal(f.manifest("c1", File.FileData.id), target = f.wireIds.of(id)))

        assertContentEquals(storedBytes, f.files.readBytes(path)?.get())
    }

    @Test
    fun aContentManifestMaterialisesAnAdmittedSharedFile() = runTest {
        val f = Fixture()
        f.processor.processSyncBlock(f.rowBlock(f.sharedFile(contentId = "c1")))
        val id = f.sharedFileId("$realm::file-1")
        val path = "/.shared/$realm/file-1"
        f.files.writeRawByteArray(path, storedBytes)
        f.publishManifest(f.manifest("c1", SharedFile.DATA_PROPERTY_ID))

        f.processor.resolveContentManifest(id, "c1", SharedFile.DATA_PROPERTY_ID)

        assertContentEquals(incomingBytes, f.files.readBytes(path)?.get(), "control: the manifest applied")
    }

    @Test
    fun aContentManifestForAnotherPropertyWritesNothing() = runTest {
        val f = Fixture()
        f.processor.processSyncBlock(f.rowBlock(f.sharedFile(contentId = "c1")))
        val id = f.sharedFileId("$realm::file-1")
        val path = "/.shared/$realm/file-1"
        f.files.writeRawByteArray(path, storedBytes)
        f.publishManifest(f.manifest("c1", File.FileData.id))

        f.processor.resolveContentManifest(id, "c1", SharedFile.DATA_PROPERTY_ID)

        assertContentEquals(storedBytes, f.files.readBytes(path)?.get())
    }

    @Test
    fun aContentManifestForALocalFileWritesNothing() = runTest {
        val f = Fixture()
        val id = f.storeLocalFile("/notes.txt")
        f.publishManifest(f.manifest("c1", SharedFile.DATA_PROPERTY_ID))

        f.processor.resolveContentManifest(id, "c1", SharedFile.DATA_PROPERTY_ID)

        assertContentEquals(storedBytes, f.files.readBytes("/notes.txt")?.get())
    }

    /** The rule holds at the point of use too, for a row stored before it existed. */
    @Test
    fun aStoredSharedFileOutsideTheRuleReceivesNoContent() = runTest {
        val f = Fixture()
        val fileId = "nested/file"
        f.execution.saveData(f.sharedFile(fileId = fileId, contentId = "c1"))
        val id = f.sharedFileId(SharedFile.compositeKey(realm, fileId))
        f.publishManifest(f.manifest("c1", SharedFile.DATA_PROPERTY_ID))

        f.processor.resolveContentManifest(id, "c1", SharedFile.DATA_PROPERTY_ID)
        f.processor.processSyncBlockAsync(
            f.seal(f.manifest("c2", SharedFile.DATA_PROPERTY_ID), target = f.wireIds.of(id)),
        )

        assertNull(f.files.readBytes("/.shared/$realm/$fileId"))
    }

    /** A stream hands bytes to the member just as materialising does, so it answers to the same rule. */
    @Test
    fun aStreamOpensOnlyForAnAdmittedSharedFile() = runTest {
        val f = Fixture()
        f.processor.processSyncBlock(f.rowBlock(f.sharedFile(contentId = "c1")))
        val admitted = f.sharedFileId("$realm::file-1")
        val outsideFileId = "nested/file"
        f.execution.saveData(f.sharedFile(fileId = outsideFileId, contentId = "c2"))
        val outside = f.sharedFileId(SharedFile.compositeKey(realm, outsideFileId))
        f.publishManifest(f.manifest("c1", SharedFile.DATA_PROPERTY_ID))
        f.publishManifest(f.manifest("c2", SharedFile.DATA_PROPERTY_ID))
        val resolver = OnDemandResolutionImpl(
            relay = MockSyncRelay(f.context),
            syncProcessorHolder = SyncProcessorHolder().apply { processor = f.processor },
        )

        assertNotNull(
            resolver.openContentStream(f.execution, admitted, SharedFile.DATA_PROPERTY_ID),
            "control: an admitted file streams",
        )
        assertNull(resolver.openContentStream(f.execution, outside, SharedFile.DATA_PROPERTY_ID))
        assertNull(resolver.openContentStream(f.execution, admitted, File.FileData.id))
    }

    @Test
    fun aMissingManifestRepairsOnlyAnAdmittedTarget() = runTest {
        val f = Fixture()
        f.processor.processSyncBlock(f.rowBlock(f.sharedFile(contentId = "c1")))
        val local = f.storeLocalFile("/notes.txt")

        f.processor.processSyncBlock(f.rowBlock(f.synthetic("$realm::row", 7L)))

        f.processor.resolveContentManifest(local, "absent-local", File.FileData.id)
        f.processor.resolveContentManifest(f.syntheticId("$realm::row"), "absent-row", SharedFile.DATA_PROPERTY_ID)
        assertEquals(emptyList(), f.repairs)

        f.processor.resolveContentManifest(f.sharedFileId("$realm::file-1"), "absent-shared", SharedFile.DATA_PROPERTY_ID)
        assertEquals(listOf("absent-shared"), f.repairs, "control: an admitted target still repairs")
    }

    // ---- Wiring ----------------------------------------------------------------------------------

    @Test
    fun aProcessorHoldingRealmKeysMustKnowItsRealm() {
        val f = Fixture()
        assertFailsWith<IllegalArgumentException> {
            SyncProcessor(
                wireIdResolver = f.wireIds,
                sessionContext = f.execution,
                syncManager = f.syncManager,
                cryptoManager = f.crypto,
                tombstoneRegistry = f.tombstones,
                realmKeys = realmKeys,
            )
        }
    }
}
