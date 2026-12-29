package org.tenshu.sync.relay.storage

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.tenshu.sync.relay.mailbox.ContentBlobRegistry

/**
 * ⚠⚠ A content PUT's bytes are read and written OUTSIDE the relay's one database lock.
 *
 * That lock is taken by every request, JWT checks included. It used to be held across an 8 MiB object
 * store PUT and, for a non-chunk body aimed at a stored chunk, a full GET of that chunk — so a stream
 * of 40-byte PUTs queued every tenant behind it. The other half of the change is the invariant the
 * lock used to give for free: never an index row without bytes behind it.
 */
class ContentPutOutsideTheLockTest {

    private lateinit var dbFile: File
    private lateinit var blobDir: File

    @BeforeTest
    fun setup() {
        dbFile = File.createTempFile("relay-put-lock", ".db")
        blobDir = File.createTempFile("relay-put-lock-blobs", "").also { it.delete(); it.mkdirs() }
    }

    @AfterTest
    fun teardown() {
        listOf("", "-wal", "-shm").forEach { File("${dbFile.absolutePath}$it").delete() }
        blobDir.deleteRecursively()
    }

    private val ref = "blob-" + "ab".repeat(32)

    /**
     * Two refs on DIFFERENT stripes of the store's per-ref lock, for the tests that need two PUTs in
     * flight at once. ⚠⚠ Not `"aa".repeat(32)` and `"bb".repeat(32)`: every repeated-pair ref hashes to
     * the same stripe, so those PUTs ran one after the other and the race was never exercised (the
     * test passed by waiting out its latch). Real refs are content hashes; these are SHA-256 too.
     */
    private val refA = "blob-f78bb74b62f773ec2eb8d7c7330fe4a8fb633342621c4de5d72b38a99726750f"
    private val refB = "blob-232835d64b39e4bc737715f0edf30ed377e640f7b94fdfa492310e8f2ca9cce7"

    private fun withStore(blobs: BlobStore, block: (RelayDatabase, SqliteContentBlobStore) -> Unit) =
        RelayDatabase("jdbc:sqlite:${dbFile.absolutePath}").use { db -> block(db, SqliteContentBlobStore(db, blobs)) }

    @Test
    fun aSlowByteWriteDoesNotHoldTheDatabaseLock() {
        val inPut = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slow = object : BlobStore by FileBlobStore(blobDir) {
            override fun put(key: String, bytes: ByteArray) {
                inPut.countDown()
                release.await(10, TimeUnit.SECONDS)
                FileBlobStore(blobDir).put(key, bytes)
            }
        }
        withStore(slow) { db, store ->
            val upload = thread { store.putWithinQuota("alice", ref, ByteArray(8), quotaBytes = 1_000) }
            assertTrue(inPut.await(10, TimeUnit.SECONDS))

            // Another tenant's request needs the lock while the bytes are still in flight.
            val other = thread { db.withConnection { } }
            other.join(2_000)
            assertTrue(!other.isAlive, "the database lock must be free during the byte write")

            release.countDown()
            upload.join(10_000)
            assertEquals(8L, store.storedLength("alice", ref))
        }
    }

    @Test
    fun bytesReclaimedWhileThePutWasInFlight_failThePut_andLeaveNoIndexRow() {
        // Stands in for a drain batch deleting the bytes between the write and the commit: like every
        // deleter, it bumps the deletion counter first.
        lateinit var database: RelayDatabase
        val vanishing = object : BlobStore by FileBlobStore(blobDir) {
            override fun put(key: String, bytes: ByteArray) {
                FileBlobStore(blobDir).put(key, bytes)
                database.contentByteDeletions.incrementAndGet()
                FileBlobStore(blobDir).delete(key)
            }
        }
        withStore(vanishing) { db, store ->
            database = db
            assertFailsWith<IllegalStateException> { store.put("alice", ref, ByteArray(8)) }
            assertNull(store.storedLength("alice", ref), "⚠⚠ never an index row without bytes")
        }
    }

    @Test
    fun aRealDrainRunningInsideThePutsWindow_failsThePut_andLeavesNoRowWithoutBytes() {
        // The real deleter, not a stand-in: a sweep re-queues the ref after step 1's dequeue, and a drain
        // deletes its fresh bytes before the commit. The commit must notice — it can only through the
        // deletion counter the drain bumps.
        lateinit var job: ContentReclaimJob
        lateinit var database: RelayDatabase
        var drained = false
        val racing = object : BlobStore by FileBlobStore(blobDir) {
            override fun put(key: String, bytes: ByteArray) {
                FileBlobStore(blobDir).put(key, bytes)
                if (drained) return
                drained = true
                database.withConnection { conn ->
                    conn.prepareStatement(
                        "INSERT INTO content_free_queue(owner_id, ref, enqueued_at, byte_len) VALUES('alice', ?, 0, 4)",
                    ).use { it.setString(1, ref); it.executeUpdate() }
                }
                job.drain("alice")
            }
        }
        withStore(racing) { db, store ->
            database = db
            job = ContentReclaimJob(db, racing)
            assertFailsWith<IllegalStateException> { store.put("alice", ref, ByteArray(8)) }
            assertNull(store.storedLength("alice", ref), "⚠⚠ never an index row without bytes")
        }
    }

    @Test
    fun aStaleSweepNeverDeletesTheBytesOfAPutThatReindexedTheRef() {
        // ⚠⚠ The sweep drops stale rows under the database lock and deletes bytes after it. A PUT of a
        // stale ref, mid-write when the sweep runs, commits a fresh row; deleting after that commit
        // would leave a row with no bytes.
        val inPut = CountDownLatch(1)
        val release = CountDownLatch(1)
        var gate = false
        val gated = object : BlobStore by FileBlobStore(blobDir) {
            override fun put(key: String, bytes: ByteArray) {
                FileBlobStore(blobDir).put(key, bytes)
                if (gate) { inPut.countDown(); release.await(10, TimeUnit.SECONDS) }
            }
        }
        RelayDatabase("jdbc:sqlite:${dbFile.absolutePath}").use { db ->
            val store = SqliteContentBlobStore(db, gated, contentRetentionWindowMs = 1_000)
            store.put("alice", ref, ByteArray(4), nowMs = 0)
            gate = true
            val reput = thread { store.put("alice", ref, ByteArray(4), nowMs = 0) }
            assertTrue(inPut.await(10, TimeUnit.SECONDS))
            val sweep = thread { store.gcSweep(nowMs = 10_000) }
            sweep.join(1_000) // drops the stale row, then waits on the ref's lock
            release.countDown()
            reput.join(10_000); sweep.join(10_000)

            assertEquals(4L, store.storedLength("alice", ref), "the re-PUT's row stands")
            assertTrue(FileBlobStore(blobDir).exists("alice/$ref"), "⚠⚠ and its bytes are behind it")
        }
    }

    @Test
    fun withNoDeletionInFlight_theCommitAsksTheObjectStoreNothing() {
        // ⚠⚠ On S3 `exists` is a HEAD request, and the commit holds the lock every request takes.
        var existsCalls = 0
        val counting = object : BlobStore by FileBlobStore(blobDir) {
            override fun exists(key: String): Boolean {
                existsCalls++
                return FileBlobStore(blobDir).exists(key)
            }
        }
        withStore(counting) { _, store ->
            repeat(3) { i -> store.putWithinQuota("alice", "blob-" + "%02x".format(i).repeat(32), ByteArray(4), quotaBytes = 100) }
            assertEquals(0, existsCalls)
        }
    }

    @Test
    fun concurrentNewRefsCannotTogetherPassTheQuota() {
        val bothWriting = CountDownLatch(2)
        val gated = object : BlobStore by FileBlobStore(blobDir) {
            override fun put(key: String, bytes: ByteArray) {
                FileBlobStore(blobDir).put(key, bytes)
                bothWriting.countDown()
                check(bothWriting.await(10, TimeUnit.SECONDS)) { "the two PUTs never had bytes in flight together" }
            }
        }
        withStore(gated) { _, store ->
            val results = java.util.concurrent.ConcurrentLinkedQueue<ContentBlobRegistry.PutResult>()
            val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
            fun racer(r: String) = thread {
                runCatching { store.putWithinQuota("alice", r, ByteArray(6), quotaBytes = 10) }
                    .onSuccess { results += it }.onFailure { errors += it }
            }
            val racers = listOf(racer(refA), racer(refB))
            racers.forEach { it.join(30_000) }

            assertTrue(racers.none { it.isAlive }, "a racer is still running")
            assertEquals(emptyList(), errors.map { it.toString() })
            assertEquals(
                listOf(ContentBlobRegistry.PutResult.OVER_QUOTA, ContentBlobRegistry.PutResult.STORED),
                results.sortedBy { it.name },
                "both passed the pre-write check; the second commit must be refused",
            )
            assertEquals(6L, store.bytesUsed("alice"))
            assertEquals(1, blobDir.listFiles()!!.count { !it.name.endsWith(".tmp") }, "the refused bytes are removed")
        }
    }

    @Test
    fun aGrowingRePutThatLosesTheQuotaRace_stillRecordsTheBytesItWrote() {
        // ⚠⚠ Its bytes replaced the old ones in step 2; refusing it at commit would leave the index
        // naming the old length for the new bytes — storage the quota never sees.
        val r = refA
        val n = refB
        val growWriting = CountDownLatch(1)
        val newCommitted = CountDownLatch(1)
        val gated = object : BlobStore by FileBlobStore(blobDir) {
            override fun put(key: String, bytes: ByteArray) {
                FileBlobStore(blobDir).put(key, bytes)
                if (key.endsWith(r) && bytes.size == 8) {
                    growWriting.countDown()
                    check(newCommitted.await(10, TimeUnit.SECONDS)) { "the new ref never committed while the grow was in flight" }
                }
            }
        }
        withStore(gated) { _, store ->
            store.put("alice", r, ByteArray(2))
            var grown: ContentBlobRegistry.PutResult? = null
            val grow = thread { grown = store.putWithinQuota("alice", r, ByteArray(8), quotaBytes = 10) }
            assertTrue(growWriting.await(10, TimeUnit.SECONDS))
            // 2 + 3 fits; at the grow's commit 3 + 8 does not, so the commit's quota re-check does fire.
            assertEquals(ContentBlobRegistry.PutResult.STORED, store.putWithinQuota("alice", n, ByteArray(3), quotaBytes = 10))
            newCommitted.countDown()
            grow.join(10_000)

            assertEquals(ContentBlobRegistry.PutResult.STORED, grown)
            assertEquals(8L, store.storedLength("alice", r), "the index names the bytes actually stored")
        }
    }

    @Test
    fun aPutThatCommitsAfterItsOwnerWasErased_leavesNoRowAndNoBytes() {
        lateinit var database: RelayDatabase
        var lockFreeDuringDelete = false
        val erasing = object : BlobStore by FileBlobStore(blobDir) {
            override fun put(key: String, bytes: ByteArray) {
                FileBlobStore(blobDir).put(key, bytes)
                database.withConnection { conn ->
                    conn.prepareStatement("INSERT INTO erased_realm(owner_id, erased_at) VALUES('alice', 1)").use { it.executeUpdate() }
                }
            }

            override fun delete(key: String) {
                // On S3 a delete is a round trip: the refused PUT must clean up after the lock is released.
                val probe = thread { database.withConnection { } }
                probe.join(2_000)
                lockFreeDuringDelete = !probe.isAlive
                FileBlobStore(blobDir).delete(key)
            }
        }
        withStore(erasing) { db, store ->
            database = db
            assertFailsWith<IllegalStateException> { store.put("alice", ref, ByteArray(8)) }
            assertNull(store.storedLength("alice", ref))
            assertEquals(0, blobDir.walk().count { it.isFile })
        }
        assertTrue(lockFreeDuringDelete, "the refused bytes are removed outside the database lock")
    }

    /** The file store's delete fails silently, S3 names the key: either way the rest goes, and the one left is tried again. */
    @Test
    fun oneUndeletableObject_doesNotKeepTheRestOfAnErasedOwner() {
        val stuckRef = "blob-" + "%02x".format(1).repeat(32)
        var stuck = true
        val stubborn = object : BlobStore by FileBlobStore(blobDir) {
            override fun deleteAll(keys: Collection<String>) =
                FileBlobStore(blobDir).deleteAll(keys.filterNot { stuck && it.endsWith(stuckRef) })
            override fun deleteByPrefix(prefix: String) { if (!stuck) FileBlobStore(blobDir).deleteByPrefix(prefix) }
        }
        withStore(stubborn) { db, store ->
            repeat(3) { i -> store.put("alice", "blob-" + "%02x".format(i).repeat(32), ByteArray(4)) }
            db.inTransaction { store.eraseOwner("alice") }

            val failure = assertFailsWith<BlobsNotDeletedException> { store.eraseOwnerBytes("alice") }
            assertEquals(setOf("alice/$stuckRef"), failure.keys)
            assertEquals(1, blobDir.walk().count { it.isFile })

            stuck = false
            assertEquals(1, store.eraseOwnerBytes("alice").blobsDropped, "its queue row was kept")
            assertEquals(0, blobDir.walk().count { it.isFile })
        }
    }

    /** More refs than one batch holds, the first of them stuck: the rest of the batches still go. */
    @Test
    fun anErasureLargerThanOneBatch_getsPastAStuckObject() {
        val stuckKey = "alice/ref-0000"
        val asked = mutableListOf<Int>()
        val stubborn = object : BlobStore by FileBlobStore(blobDir) {
            override fun deleteAll(keys: Collection<String>) {
                asked += keys.size
                if (stuckKey in keys) throw BlobsNotDeletedException(setOf(stuckKey), "1 object was not deleted")
            }
            override fun deleteByPrefix(prefix: String) = Unit
        }
        withStore(stubborn) { db, store ->
            db.inTransaction { conn ->
                conn.prepareStatement(
                    "INSERT INTO content_free_queue(owner_id, ref, enqueued_at, byte_len) VALUES('alice', ?, 0, 1)",
                ).use { ps ->
                    repeat(1_001) { i -> ps.setString(1, "ref-%04d".format(i)); ps.executeUpdate() }
                }
            }
            val failure = assertFailsWith<BlobsNotDeletedException> { store.eraseOwnerBytes("alice") }
            assertEquals(setOf(stuckKey), failure.keys)
            assertEquals(listOf(1_000, 1), asked)
            val left = db.withConnection { conn ->
                conn.createStatement().use { st ->
                    st.executeQuery("SELECT ref FROM content_free_queue").use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } }
                }
            }
            assertEquals(listOf("ref-0000"), left)
        }
    }

    @Test
    fun erasureListsTheOwnersObjectsOnce_andNotUnderTheLock() {
        var listings = 0
        var lockFreeDuringListing = false
        lateinit var database: RelayDatabase
        val watching = object : BlobStore by FileBlobStore(blobDir) {
            override fun deleteByPrefix(prefix: String) {
                listings++
                val probe = thread { database.withConnection { } }
                probe.join(2_000)
                lockFreeDuringListing = !probe.isAlive
                FileBlobStore(blobDir).deleteByPrefix(prefix)
            }
        }
        withStore(watching) { db, store ->
            database = db
            repeat(3) { i -> store.put("alice", "blob-" + "%02x".format(i).repeat(32), ByteArray(4)) }
            db.inTransaction { store.eraseOwner("alice") }
            store.eraseOwnerBytes("alice")
        }
        assertEquals(1, listings)
        assertTrue(lockFreeDuringListing, "the owner-wide listing must not hold the lock every request needs")
    }
}
