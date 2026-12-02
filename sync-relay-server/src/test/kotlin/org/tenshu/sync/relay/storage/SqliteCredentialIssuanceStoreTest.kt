package org.tenshu.sync.relay.storage

import java.io.File
import org.tenshu.sync.relay.mailbox.CredentialIssuanceRegistry
import org.tenshu.sync.relay.mailbox.CredentialIssuanceStore
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * `owner_credential_issued` (`shared-realm-lifecycle.md` §7.4): only ever raised, durable across a restart (a lost value
 * would let a contested erasure go ahead at its cap although the owner uses the realm), erased with the owner, and the
 * in-memory twin agrees.
 */
class SqliteCredentialIssuanceStoreTest {
    private val dbFile = File.createTempFile("relay-credential-issued", ".db")

    @AfterTest
    fun teardown() {
        dbFile.delete()
        File("${dbFile.absolutePath}-wal").delete()
        File("${dbFile.absolutePath}-shm").delete()
    }

    private fun sqlite() = SqliteCredentialIssuanceStore(RelayDatabase("jdbc:sqlite:${dbFile.absolutePath}"))

    private fun assertContract(store: CredentialIssuanceRegistry) {
        assertNull(store.latest("alice"))
        store.raise("alice", 100)
        store.raise("alice", 50)
        assertEquals(100, store.latest("alice"), "never lowered")
        store.raise("alice", 300)
        assertEquals(300, store.latest("alice"))
        store.raise("bob", 7)
        assertEquals(1, store.eraseOwner("alice"))
        assertNull(store.latest("alice"))
        assertEquals(7, store.latest("bob"), "owner-scoped")
    }

    @Test
    fun theInMemoryStoreHoldsTheContract() = assertContract(CredentialIssuanceStore())

    @Test
    fun theSqliteStoreHoldsTheContract() = assertContract(sqlite())

    @Test
    fun aRaisedValueSurvivesARestart_andAnOlderOneDoesNotLowerIt() {
        sqlite().raise("alice", 500)
        val reopened = sqlite()
        reopened.raise("alice", 400)
        assertEquals(500, reopened.latest("alice"))
        assertEquals(500, sqlite().latest("alice"))
    }
}
