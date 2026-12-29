package org.tenshu.sync.proxy

import kotlinx.coroutines.runBlocking
import org.tenshu.core.Data
import org.tenshu.core.GenericError
import org.tenshu.core.TByteArray
import org.tenshu.core.TResult
import org.tenshu.core.common.SyntheticTestData
import org.tenshu.core.common.content.ContentSegmentCut
import org.tenshu.core.common.content.LargestSegmentedContentBytes
import org.tenshu.core.common.content.LargestUpload
import org.tenshu.core.common.content.contentSegmentBytes
import org.tenshu.core.common.content.contentSegmentsOf
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.ExternalPropertyWriter
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.JvmFileDatabase
import org.tenshu.core.common.util.FileContentChunkSizeBytes
import org.tenshu.core.common.util.WholeFileHashingWriter
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.core.TContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.getDataIdHash
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.core.toTByteArray
import org.tenshu.sync.common.ContentBlobStore
import org.tenshu.sync.common.syncServiceCommonModule
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * One file larger than an array can be, through the real content emit and the real fetch, on the
 * real desktop store: written by range, chunked, encrypted and put, then resolved by content id
 * into a second store and compared by hash. Shaped as a test so it needs no build wiring.
 *
 * ⚠ Opt-in, because it writes twice the file's size to disk and takes minutes: it does nothing
 * unless `TENSHU_LARGE_CONTENT_GIB` names the size.
 *
 * ```
 * TENSHU_LARGE_CONTENT_GIB=2.2 ./gradlew :sync-service-proxy:jvmTest --tests '*ContentAboveTwoGibRun*' -i --rerun
 * ```
 *
 * `TENSHU_LARGE_CONTENT_DIR` picks the disk (default: the system's temp directory).
 *
 * A size over one segment (7.875 GiB) goes out as segments and comes back through their index: `16` is three.
 * `TENSHU_LARGE_CONTENT_CUT_CHUNKS` lowers the cut, for a segmented run on a small disk.
 *
 * ⚠ What it does not cover: the relay (the store here is a directory, and no content is declared
 * to it), the upload op that put the file in the store, the file service's own rows (the entity
 * is a synthetic one), and every reader that is not the fetch.
 * ⚠ Pass `--rerun`: the variable is no input Gradle knows, so a second run can be up to date.
 */
class ContentAboveTwoGibRun {

    private val path = "/large.bin"
    private val cutChunks = System.getenv("TENSHU_LARGE_CONTENT_CUT_CHUNKS")?.toLongOrNull()
    private val contentId = "cid-above-two-gib"
    private val propertyId: String = REPAIRABLE_PROPERTY_IDS.first()

    @Test
    fun aFileLargerThanAnArray_isEmittedAndFetchedWhole() {
        val gib = System.getenv("TENSHU_LARGE_CONTENT_GIB")?.toDoubleOrNull() ?: return
        // ⚠ Not a multiple of the chunk: the last chunk is short, as a real file's is.
        val size = (gib * 1024 * 1024 * 1024).toLong() + 4_321
        check(cutChunks == null || cutChunks > 0) { "TENSHU_LARGE_CONTENT_CUT_CHUNKS=$cutChunks is no cut" }
        check(size > Int.MAX_VALUE) { "TENSHU_LARGE_CONTENT_GIB=$gib is no file larger than an array" }
        val root = File(System.getenv("TENSHU_LARGE_CONTENT_DIR") ?: System.getProperty("java.io.tmpdir"))
            .resolve("tenshu-large-content-${System.nanoTime()}")
        try {
            runBlocking { run(root, size) }
        } finally {
            root.deleteRecursively()
        }
    }

    private suspend fun run(root: File, size: Long) {
        val uploaderRoot = root.resolve("uploader")
        val uploaderFiles = JvmFileDatabase(uploaderRoot)
        val written = timed("write $size bytes by range") { writePatterned(uploaderFiles, size) }
        assertEquals(size, uploaderFiles.fileSize(path))

        val address = Address(written)
        val proxy = TestProxy(
            schemaRegistry = createSyntheticTestRegistry().apply { registerConfig(syncServiceCommonModule) },
            additionalComponents = buildMap {
                put(ExternalPropertyWriter.ID, address)
                put(LargestUpload.ID, LargestUpload(LargestSegmentedContentBytes))
                cutChunks?.let { put(ContentSegmentCut.ID, ContentSegmentCut(it * FileContentChunkSizeBytes)) }
            },
        )
        val crypto = proxy.tContext.syncCryptoManager()
        val syncManager = SyncManagerImpl(
            context = proxy.tContext,
            cryptoManager = crypto,
            storageDelegate = InMemorySecureStorageDelegate(),
        ).apply { initialize("mock phrase") }
        val relay = DirectoryContentBlobStore(proxy.tContext, root.resolve("relay"))
        val entity: DataId = DataId.StringDataId.create(proxy.tContext, SyntheticTestData.ID, path)
        address.entityHash = entity.getDataIdHash()

        val emitted = timed("emit") {
            SyncObserver(
                sessionContext = proxy.sessionContext,
                syncManager = syncManager,
                cryptoManager = crypto,
                tombstoneRegistry = TombstoneRegistry(proxy.sessionContext, wireIdFor = localTestNaming),
                contentBlobStore = relay,
                fileDatabase = uploaderFiles,
            ).emitFileContent(entity, propertyId, path)
        }
        assertTrue(emitted, "the emit reports that every chunk landed")
        val chunks = (size + FileContentChunkSizeBytes - 1) / FileContentChunkSizeBytes
        val segments = contentSegmentsOf(contentId, size, proxy.tContext.contentSegmentBytes()).size
        check(cutChunks == null || segments > 0) { "a cut of $cutChunks chunks is more segments than a row names" }
        println("[large content] relay holds ${relay.count()} objects for $chunks chunks in $segments segments, ${relay.bytes()} bytes")
        // Unsegmented: the chunks and one manifest. Segmented: the chunks, a manifest per segment, and the index.
        assertEquals(chunks + if (segments == 0) 1 else segments + 1, relay.count().toLong())

        // The reader has none of the uploader's bytes, and the disk gets them back.
        uploaderRoot.deleteRecursively()

        val readerFiles = JvmFileDatabase(root.resolve("reader"))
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
                contentBlobStore = relay,
            ),
            contentRepair = ContentRepair { _, _, _ -> error("a complete emit needs no repair") },
        )
        processor.rememberEntity(entity)
        timed("fetch") { processor.resolveContentManifest(entity, contentId, propertyId) }

        assertEquals(size, readerFiles.fileSize(path), "the fetched file is the size that was emitted")
        val read = timed("hash the fetched file by range") { hashByRange(readerFiles, size) }
        assertEquals(written, read, "and it is the same bytes")
    }

    /**
     * Each chunk opens with its own index, so a chunk in the wrong place is a different file.
     * ⚠ The index itself, not a pattern of it: a byte pattern repeats, and one that repeats every
     * 2 GiB or 4 GiB cannot see an offset that wrapped there.
     */
    private fun writePatterned(files: FileDatabase, size: Long): String {
        val writer = WholeFileHashingWriter { offset, bytes -> files.writeBytesRange(path, offset, bytes) }
        var offset = 0L
        while (offset < size) {
            val index = offset / FileContentChunkSizeBytes
            val length = minOf(FileContentChunkSizeBytes.toLong(), size - offset).toInt()
            writer.append(ByteArray(length) { if (it < 8) (index ushr (8 * it)).toByte() else (index * 131 + it * 31L).toByte() })
            offset += length
        }
        return writer.finish()
    }

    private fun hashByRange(files: FileDatabase, size: Long): String {
        val writer = WholeFileHashingWriter { _, _ -> }
        var offset = 0L
        while (offset < size) {
            val chunk = files.readBytesRange(path, offset, FileContentChunkSizeBytes) ?: error("no bytes at $offset")
            check(chunk.isNotEmpty()) { "an empty read at $offset of $size" }
            writer.append(chunk)
            offset += chunk.size
        }
        return writer.finish()
    }

    private inline fun <T> timed(what: String, block: () -> T): T {
        val start = System.nanoTime()
        return block().also { println("[large content] $what: ${(System.nanoTime() - start) / 1_000_000} ms") }
    }

    private inner class Address(private val hash: String) : ExternalPropertyWriter {
        var entityHash: Long = 0

        override fun supports(propertyId: String): Boolean = true
        override fun write(sessionContext: SessionContext, targetEntityId: DataId, propertyId: String, value: Data) = Unit
        override fun resolveExternalPath(sessionContext: SessionContext, targetEntityId: DataId, propertyId: String) =
            path.takeIf { targetEntityId.getDataIdHash() == entityHash }
        override fun resolveContentId(sessionContext: SessionContext, targetEntityId: DataId, propertyId: String) =
            contentId.takeIf { targetEntityId.getDataIdHash() == entityHash }
        override fun resolveContentHash(sessionContext: SessionContext, targetEntityId: DataId, propertyId: String) = hash
    }

    /** A relay that is a directory: nothing of the file is held in this process. */
    private class DirectoryContentBlobStore(private val context: TContext, private val root: File) : ContentBlobStore {
        init {
            root.mkdirs()
        }

        private fun file(ref: String) = File(root, ref.replace(Regex("[^A-Za-z0-9._-]"), "_"))

        fun count(): Int = root.list()?.size ?: 0
        fun bytes(): Long = root.listFiles()?.sumOf { it.length() } ?: 0L

        override suspend fun putChunk(ref: String, ciphertext: ByteArray): TResult<Data?> {
            file(ref).writeBytes(ciphertext)
            return TResult.Success.create(context, null)
        }

        override suspend fun hasChunk(ref: String): Boolean = file(ref).exists()

        override suspend fun getChunk(ref: String): TResult<TByteArray> {
            val file = file(ref)
            if (!file.exists()) {
                return TResult.Failure.create(context, GenericError.create(context, "content blob not found: $ref"))
            }
            return TResult.Success.create(context, file.readBytes().toTByteArray(context))
        }
    }
}
