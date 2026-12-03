package org.tenshu.systemtest

import kotlinx.coroutines.runBlocking
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TByteArray
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.collection.list.fields
import org.tenshu.core.collection.list.relations
import org.tenshu.core.collection.list.search
import org.tenshu.core.collection.list.select
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.onDemandResolution
import org.tenshu.core.common.util.sha256
import org.tenshu.core.common.util.toHexLower
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.equalTo
import org.tenshu.core.file.Data as FileData
import org.tenshu.core.file.File
import org.tenshu.core.file.files
import org.tenshu.core.file.path
import org.tenshu.core.file.shared.SharedFile
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.listSharedFolder
import org.tenshu.core.file.system.readSharedFile
import org.tenshu.core.file.system.shareFolderIntoRealm
import org.tenshu.core.file.system.uploadFile
import org.tenshu.core.get
import org.tenshu.core.resolve
import org.tenshu.file.client.fileService
import org.tenshu.sync.approvePairingRequest
import org.tenshu.sync.client.syncService
import org.tenshu.sync.createSharedRealm
import org.tenshu.sync.getPairingStatus
import org.tenshu.sync.getPendingPairingRequests
import org.tenshu.sync.initiatePairing
import org.tenshu.sync.startPairing
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A relay holding no keys can exchange two stored manifest blobs (threat model T-R-09). Both still
 * decrypt under the realm key, so what stops file B being delivered as file A is the reader
 * comparing the manifest's `fileId` with the content id it asked for.
 *
 * Each test proves the read works first, so a refusal cannot pass because the harness delivered
 * nothing, and restores the blobs afterwards, so a refusal is shown to leave nothing behind.
 */
class ManifestSubstitutionSystemTest {

    private val fileA = ByteArray(4096) { 0x41 }
    private val fileB = ByteArray(4096) { 0x42 }

    @Test
    fun aSwappedManifestNeverDeliversTheOtherFile_inAPersonalRealm(): Unit = runBlocking {
        val system = TestSystem.builder().build()
        try {
            val (host, joiner) = pair(system)
            val hostFiles = host.tenshuClient.fileService.defaultFileSystem
            hostFiles.uploadFile("/", "a.bin", fileA)
            hostFiles.uploadFile("/", "b.bin", fileB)
            val owner = host.syncManager.currentOwnerId!!
            val entityA = DataId.StringDataId.create(type = File.ID, keyValue = "/a.bin")
            system.advanceUntil(timeout = 20.seconds) {
                manifestRefs(system, owner).size == 2 &&
                    listOf("/a.bin", "/b.bin").all {
                        joiner.executionContext.database.getData(
                            DataId.StringDataId.create(type = File.ID, keyValue = it),
                        ) != null
                    }
            }
            system.advanceUntil(timeout = 15.seconds) { stream(joiner, entityA, File.FileData.id) != null }
            assertContentEquals(fileA, stream(joiner, entityA, File.FileData.id), "control: A streams as A")

            swapManifests(system, owner)
            val relayBefore = relayContents(system, owner)

            readWholeFile(joiner)
            assertNull(joiner.fileDatabase.readBytes("/a.bin")?.get()?.let(::label), "a swapped manifest must deliver nothing")
            assertNull(stream(joiner, entityA, File.FileData.id)?.let(::label), "a swapped manifest must open no stream")
            assertEquals(relayBefore, relayContents(system, owner), "a refusal must not write to the relay")

            swapManifests(system, owner)
            readWholeFile(joiner)
            assertContentEquals(fileA, joiner.fileDatabase.readBytes("/a.bin")?.get(), "restored: A reads as A")
        } finally {
            system.shutdown()
        }
    }

    @Test
    fun aSwappedManifestNeverDeliversTheOtherFile_inASharedRealm(): Unit = runBlocking {
        val system = TestSystem.builder().build()
        try {
            val (host, joiner) = pair(system)
            system.advanceUntil(timeout = 15.seconds) { joiner.syncManager.currentOwnerId != null }
            val realm = ((host.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()
            val hostFiles = host.tenshuClient.fileService.defaultFileSystem
            hostFiles.createFolder("/s")
            hostFiles.uploadFile("/s", "a.bin", fileA)
            hostFiles.uploadFile("/s", "b.bin", fileB)
            hostFiles.shareFolderIntoRealm("/s", realm)

            val aId = awaitSharedFileId(system, joiner, realm)
            system.advanceUntil(timeout = 25.seconds) {
                manifestRefs(system, realm).size == 2 && readShared(joiner, realm, aId) != null
            }
            assertContentEquals(fileA, readShared(joiner, realm, aId), "control: A reads as A")
            val entityA = DataId.StringDataId.create(
                type = SharedFile.ID,
                keyValue = SharedFile.compositeKey(realm, aId),
            )
            assertContentEquals(fileA, stream(joiner, entityA, SharedFile.DATA_PROPERTY_ID), "control: A streams as A")

            // The control read materialised A; only a fresh fetch can show what the swap delivers.
            joiner.fileDatabase.deleteFile("/.shared/$realm/$aId")
            swapManifests(system, realm)
            val relayBefore = relayContents(system, realm)

            assertNull(readShared(joiner, realm, aId)?.let(::label), "a swapped manifest must deliver nothing")
            assertNull(stream(joiner, entityA, SharedFile.DATA_PROPERTY_ID)?.let(::label), "a swapped manifest must open no stream")
            assertEquals(relayBefore, relayContents(system, realm), "a refusal must not write to the relay")

            swapManifests(system, realm)
            assertContentEquals(fileA, readShared(joiner, realm, aId), "restored: A reads as A")
        } finally {
            system.shutdown()
        }
    }

    /** Sharing re-wraps a personal manifest into the realm, so it must not launder a swapped one. */
    @Test
    fun aSwappedPersonalManifestIsNotCarriedIntoASharedRealm(): Unit = runBlocking {
        val system = TestSystem.builder().build()
        try {
            val (host, joiner) = pair(system)
            system.advanceUntil(timeout = 15.seconds) { joiner.syncManager.currentOwnerId != null }
            val realm = ((host.tenshuClient.syncService.createSharedRealm() as TResult.Success).value as TString).get()
            val hostFiles = host.tenshuClient.fileService.defaultFileSystem
            hostFiles.createFolder("/s")
            hostFiles.uploadFile("/s", "a.bin", fileA)
            hostFiles.uploadFile("/s", "b.bin", fileB)
            val owner = host.syncManager.currentOwnerId!!
            system.advanceUntil(timeout = 20.seconds) { manifestRefs(system, owner).size == 2 }

            swapManifests(system, owner)
            val shared = hostFiles.shareFolderIntoRealm("/s", realm)

            assertTrue(shared is TResult.Failure<*>, "a manifest that fails its check must fail the share: $shared")
            assertTrue(manifestRefs(system, realm).isEmpty(), "no swapped manifest may reach the realm's store")
            assertEquals(0, system.syncMailbox.getChanges(realm, 0L).blocks.size, "and no row may name it")
        } finally {
            system.shutdown()
        }
    }

    /** Names what arrived, so a failure says which file was delivered. */
    private fun label(bytes: ByteArray): String = when {
        bytes.contentEquals(fileA) -> "file A"
        bytes.contentEquals(fileB) -> "file B"
        else -> "${bytes.size} other bytes"
    }

    private suspend fun pair(system: TestSystem): Pair<TestClient, TestClient> {
        val host = system.client("host", TestClientRole.RealmHost)
        val joiner = system.client("joiner", TestClientRole.JoiningDevice)
        host.bootstrapAsHost(deviceName = "Host")
        host.tenshuClient.syncService.startPairing()
        val pairing = PairingUri.parse(host.syncManager.getPairingString()!!)
        joiner.tenshuClient.syncService.initiatePairing(
            pairing.ownerId,
            pairing.secret,
            "Joiner",
            pairing.hostPairingPublicKey,
        )
        val request = (host.tenshuClient.syncService.getPendingPairingRequests() as TResult.Success)
            .value!!.toList().single()
        host.tenshuClient.syncService.approvePairingRequest(request.deviceId.get())
        system.advanceUntil(timeout = 20.seconds) {
            val status = joiner.tenshuClient.syncService.getPairingStatus(pairing.secret, pairing.hostPairingPublicKey)
            status is TResult.Success && status.value?.get() == true
        }
        return host to joiner
    }

    /** A chunk's ref is the hash of its ciphertext. A manifest's is not, which is how it is told apart. */
    private fun manifestRefs(system: TestSystem, owner: String): List<String> {
        val store = system.contentBlobs
        return store.blobIndex(owner).keys.filter { ref ->
            "blob-" + sha256(store.get(owner, ref)!!).toHexLower() != ref
        }
    }

    /** What a relay with no keys can do: exchange two stored blobs. */
    private fun swapManifests(system: TestSystem, owner: String) {
        val refs = manifestRefs(system, owner).sorted()
        assertEquals(2, refs.size, "expected exactly the two files' manifests")
        val store = system.contentBlobs
        val first = store.get(owner, refs[0])!!
        val second = store.get(owner, refs[1])!!
        store.put(owner, refs[0], second)
        store.put(owner, refs[1], first)
    }

    private fun relayContents(system: TestSystem, owner: String): Map<String, String> {
        val store = system.contentBlobs
        return store.blobIndex(owner).keys.associateWith { sha256(store.get(owner, it)!!).toHexLower() }
    }

    private suspend fun readWholeFile(joiner: TestClient) {
        joiner.tenshuClient.fileService.defaultFileSystem.root.files
            .select { fields(File.Field.PATH); relations(File.FileData) }
            .search<File> { this.path equalTo "/a.bin" }
            .resolve()
    }

    private suspend fun readShared(joiner: TestClient, realm: String, fileId: String): ByteArray? {
        val result = joiner.tenshuClient.fileService.defaultFileSystem.readSharedFile(realm, fileId)
        return ((result as? TResult.Success)?.value as? TByteArray)?.get()
    }

    /** Every byte a stream of [entity] yields, or null when none opens. */
    private suspend fun stream(joiner: TestClient, entity: DataId, propertyId: String): ByteArray? {
        val resolver = joiner.executionContext.context.onDemandResolution()!!
        val opening = resolver.openContentStream(joiner.executionContext, entity, propertyId) ?: return null
        try {
            return resolver.readContentRange(opening.handle, 0, opening.totalSize.toInt())
        } finally {
            resolver.closeContentStream(opening.handle)
        }
    }

    private suspend fun awaitSharedFileId(system: TestSystem, joiner: TestClient, realm: String): String {
        val files = joiner.tenshuClient.fileService.defaultFileSystem
        suspend fun children(parent: String) =
            (files.listSharedFolder(realm, parent) as? TResult.Success)?.value?.toList().orEmpty()
        var id: String? = null
        system.advanceUntil(timeout = 25.seconds) {
            val root = children(SharedFile.ROOT_PARENT).firstOrNull() ?: return@advanceUntil false
            val entries = children(root.string(SharedFile.Field.FILE_ID))
            id = entries.firstOrNull { it.string(SharedFile.Field.NAME) == "a.bin" }
                ?.string(SharedFile.Field.FILE_ID)
            entries.size == 2 && id != null
        }
        return id!!
    }

    private fun Data.string(fieldId: String): String = when (this) {
        is Entity<*> -> getFieldValue<TString>(fieldId).get()
        is Composite -> getField<TString>(fieldId).get()
        else -> error("unexpected row shape")
    }
}
