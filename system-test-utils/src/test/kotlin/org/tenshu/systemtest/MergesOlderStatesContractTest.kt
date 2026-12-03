package org.tenshu.systemtest

import kotlinx.coroutines.runBlocking
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.proxy.ExecutionContext
import org.tenshu.core.common.schema.ServiceVersion
import org.tenshu.core.common.schema.VersionVector
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.getDataIdHash
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailSecurity
import org.tenshu.sync.common.RealmSchemaEpoch
import org.tenshu.sync.common.SemanticMerger
import org.tenshu.sync.common.SemanticMergerRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every merger that declares [SemanticMerger.mergesOlderStates], checked against what the flag
 * claims: that its `merge` is a join.
 *
 * The mergers are the ones a booted device has registered, so the list cannot fall behind the
 * wiring. ⚠⚠ The claimants are pinned by name ([SAMPLES]'s keys): a merger that starts declaring
 * the flag fails [theMergersThatMergeOlderStatesAreTheOnesPinnedHere] until someone adds it here
 * **with sample states**, and those states are then run through the same checks as the others.
 * Read the flag's KDoc before adding one: the checks only see the states they are given.
 *
 * Results are compared in one representation: each is saved, read back as the stored row, and
 * encoded. A merger may return an `Entity` or a bare composite; `equals` sees through neither.
 */
class MergesOlderStatesContractTest {

    @Test
    fun theMergersThatMergeOlderStatesAreTheOnesPinnedHere() = onADevice { _, mergers ->
        // A walk whose input can silently shrink goes green by covering less: name a floor.
        assertTrue(mergers.size >= 5, "the registry looks truncated: only ${mergers.map { it.typeId }}")
        assertEquals(
            SAMPLES.keys,
            mergers.filter { it.mergesOlderStates }.map { it.typeId }.toSet(),
            "the set of mergers declaring mergesOlderStates changed: read the flag's KDoc, then pin the merger here with sample states",
        )
    }

    @Test
    fun mergingTwoStatesGivesTheSameRowWhicheverIsTheIncomingOne() = forEachClaimant { merge, states, same ->
        for (a in states) for (b in states) {
            same(merge(a, b), merge(b, a), "merge(a, b) and merge(b, a) differ")
        }
    }

    @Test
    fun mergingAStateWithItselfOrWithItsOwnResultChangesNothing() = forEachClaimant { merge, states, same ->
        for (a in states) {
            same(a, merge(a, a), "merge(a, a) is not a")
            for (b in states) {
                val joined = merge(a, b)
                for (input in listOf(a, b)) {
                    same(joined, merge(joined, input), "merging an input into the result again changed it")
                    same(joined, merge(input, joined), "merging the result into an input changed it")
                }
            }
        }
    }

    @Test
    fun foldingThreeStatesGivesTheSameRowInEveryOrder() = forEachClaimant { merge, states, same ->
        for (a in states) for (b in states) for (c in states) {
            val expected = merge(merge(a, b), c)
            for ((x, y, z) in listOf(listOf(a, c, b), listOf(b, a, c), listOf(b, c, a), listOf(c, a, b), listOf(c, b, a))) {
                same(expected, merge(merge(x, y), z), "the left fold depends on the order")
            }
            same(expected, merge(a, merge(b, c)), "the grouping changes the result")
        }
    }

    @Test
    fun theMergedRowIsKeyedLikeItsInputs() = forEachClaimant { merge, states, _ ->
        for (a in states) for (b in states) {
            assertEquals(idOf(a), idOf(merge(a, b)), "the merged row has another key than the stored one")
        }
    }

    // ── harness ─────────────────────────────────────────────────────────────

    private lateinit var executionContext: ExecutionContext

    private fun idOf(row: Data) = executionContext.getDataId(row)!!.getDataIdHash()

    /** [row] as the store holds it, encoded: the one representation everything is compared in. */
    private fun stored(row: Data): List<Byte> {
        val id = executionContext.getDataId(row)!!
        // Deleted first, so nothing of the row saved before it can survive into this one.
        executionContext.database.deleteData(id)
        executionContext.database.saveData(row)
        return BinarySerializer().serialize(executionContext.database.getData(id)!!).toList()
    }

    private fun forEachClaimant(
        check: (merge: (Data, Data) -> Data, states: List<Data>, same: (Data, Data, String) -> Unit) -> Unit,
    ) = onADevice { context, mergers ->
        executionContext = context
        val claimants = mergers.filter { it.mergesOlderStates }
        assertTrue(claimants.isNotEmpty(), "no merger declares mergesOlderStates: the checks ran over nothing")
        for (merger in claimants) {
            val states = samplesFor(merger.typeId).invoke(context)
            assertTrue(states.size >= 3, "[${merger.typeId}] needs at least three sample states")
            assertEquals(1, states.map(::idOf).toSet().size, "[${merger.typeId}] the samples are states of ONE row")
            assertEquals(states.size, states.map(::stored).toSet().size, "[${merger.typeId}] two samples are the same state")
            // Each state is handed over bare (as ingest reads and decodes it) and as an entity.
            val inBothShapes = states + states.map { Entity.create<Composite>(context.context, it as Composite) }
            check(
                { existing, incoming -> merger.merge(context, existing, incoming) },
                inBothShapes,
                { expected, actual, what -> assertTrue(stored(expected) == stored(actual), "[${merger.typeId}] $what") },
            )
        }
    }

    private fun samplesFor(typeId: String) =
        SAMPLES[typeId] ?: error("$typeId declares mergesOlderStates and has no sample states here")

    private fun onADevice(block: (ExecutionContext, List<SemanticMerger>) -> Unit) = runBlocking {
        val system = TestSystem.builder().stepped().build()
        try {
            val device = system.client("device", TestClientRole.RealmHost)
            device.bootstrapAsHost(deviceName = "device").valueOrFail("bootstrapAsHost")
            block(device.executionContext, device.koinApp.koin.get<SemanticMergerRegistry>().all())
        } finally {
            system.shutdown()
        }
    }

    private companion object {
        /**
         * Per claimant, states of **one row** that differ in everything its `merge` decides, ties
         * included (equal stamps with different values are where an argument-position rule shows).
         */
        val SAMPLES: Map<String, (ExecutionContext) -> List<Data>> = mapOf(
            MailMessage.ID to ::mailStates,
            RealmSchemaEpoch.ID to ::epochStates,
        )

        fun mailStates(executionContext: ExecutionContext): List<Data> {
            val collected = MailMessageValues(
                messageId = "contract-1",
                threadId = "contract-1",
                origin = MailOrigin.RECEIVED,
                parties = listOf(MailParty(role = MailParty.Role.FROM, fingerprint = "c0ffee", displayName = "Carol")),
                subject = "Hello",
                preview = MailMessageValues.previewOf("Are you there?"),
                body = "Are you there?",
                sizeBytes = 19L,
                security = MailSecurity.CONTACT_SEALED,
                editedAtEpochMs = 1_000L,
                sentAtEpochMs = 1_000L,
                receivedAtEpochMs = 2_000L,
                folder = MailFolder.INBOX,
            )
            return listOf(
                collected,
                // The same message collected later by another device.
                collected.copy(receivedAtEpochMs = 2_500L),
                collected.copy(folder = MailFolder.ARCHIVE, folderChangedAtEpochMs = 3_000L),
                // The same stamp, another folder: only the values can break the tie.
                collected.copy(folder = MailFolder.TRASH, folderChangedAtEpochMs = 3_000L),
                collected.copy(read = true, readChangedAtEpochMs = 4_000L, answered = true),
                collected.copy(read = false, readChangedAtEpochMs = 4_000L, forwarded = true),
                collected.copy(snoozedUntilEpochMs = 9_000L, snoozeChangedAtEpochMs = 5_000L),
                collected.copy(category = "updates", categoryChangedAtEpochMs = 6_000L),
                collected.copy(category = "personal", categoryChangedAtEpochMs = 5_500L, categoryByUser = true),
                // Other content with the same stamps, and a later edit.
                collected.copy(body = "Are you here?"),
                collected.copy(subject = "Hello again", editedAtEpochMs = 7_000L, sentAtEpochMs = 7_000L),
            ).map { MailMessage.create(executionContext.context, it) }
        }

        fun epochStates(executionContext: ExecutionContext): List<Data> {
            fun epoch(coreVersion: Int, vararg services: Pair<String, Int>) = RealmSchemaEpoch.create(
                context = executionContext.context,
                versions = VersionVector.create(
                    context = executionContext.context,
                    coreVersion = coreVersion,
                    services = services.map { (id, version) -> ServiceVersion.create(executionContext.context, id, version) },
                ),
                epochId = "contract::${RealmSchemaEpoch.SINGLETON_KEY}",
            )
            return listOf(
                epoch(1),
                epoch(1, "tenshu/fit/service" to 4),
                epoch(1, "tenshu/file/service" to 3),
                epoch(2, "tenshu/file/service" to 2, "tenshu/fit/service" to 5),
                epoch(1, "tenshu/file/service" to 3, "tenshu/mail/service" to 1),
            )
        }
    }
}
