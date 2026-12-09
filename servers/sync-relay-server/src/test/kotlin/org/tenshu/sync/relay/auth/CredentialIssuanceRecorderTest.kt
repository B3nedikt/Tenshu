package org.tenshu.sync.relay.auth

import org.tenshu.sync.relay.mailbox.CredentialIssuanceStore
import kotlin.test.Test
import kotlin.test.assertEquals

/** `latest_credential_issued_at`'s recorder (`shared-realm-lifecycle.md` §7.4) stays off the database on the hot path. */
class CredentialIssuanceRecorderTest {
    @Test
    fun aCredentialNoNewerThanTheValueHeld_asksNothingOfTheMembership() {
        var lookups = 0
        val registry = CredentialIssuanceStore()
        val recorder = CredentialIssuanceRecorder(registry) { _, _ -> lookups++; false }

        recorder.observe("alice", "phone", 1_000)
        recorder.observe("alice", "phone", 1_000)
        recorder.observe("alice", "phone", 900)

        assertEquals(1, lookups, "only the credential that raised it")
        assertEquals(1_000, registry.latest("alice"))
        recorder.observe("alice", "phone", 2_000)
        assertEquals(2, lookups)
    }
}
