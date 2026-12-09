package org.tenshu.mia.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.Operation
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.Take
import org.tenshu.core.get
import org.tenshu.core.number.TInteger
import org.tenshu.mia.plan.QueryPlan
import org.tenshu.mia.plan.TimeWindow
import org.tenshu.inference.InferenceService
import org.tenshu.inference.PhotosLike
import org.tenshu.mia.MiaSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * MQ-D3's claim, asserted on the artifact rather than on its effects: a plan really does
 * become an ordinary callstack, and the callstack really is walkable.
 */
class QueryPlanLoweringTest {

    private fun lowering(proxy: org.tenshu.core.common.TestProxy) = QueryPlanLowering(proxy.tContext)

    @Test
    fun aNameSearchLowersToTheOrdinaryFilterChain() = runTest {
        val proxy = createMiaProxy(backgroundScope)

        val chain = lowering(proxy).lower(
            QueryPlan.FindFilesNamed(text = "invoice", limit = 5, explanation = ""),
        )!!

        assertEquals(
            listOf(
                "tenshu/core/collection/list/traverse",
                "tenshu/core/collection/list/filter",
                "tenshu/core/collection/list/take",
                "tenshu/core/collection/list/select",
                "tenshu/core/collection/list/getAll",
            ),
            chain.filterIsInstance<Operation>().map { it.schema.id.get() },
        )
    }

    /**
     * ⚠⚠ **The regression this test exists for.** `FilterRo` builds its predicate on a
     * *derived* chain and then appends its own step to the original, which is only correct
     * when the chain copies on write. Lowering through `SimpleRequestChain` (as
     * `CallstackMaterializer` does) mutates instead, stranding the predicate's `TList` as
     * a top-level step — and execution then dies with the thoroughly unhelpful
     * `Could not handle protocol: tenshu/core/list`. Everything above still passed while
     * that was broken; only this shape assertion says why.
     */
    @Test
    fun noPredicateListIsStrandedAtTheTopLevelOfTheChain() = runTest {
        val proxy = createMiaProxy(backgroundScope)

        val chain = lowering(proxy).lower(
            QueryPlan.FindFilesNamed(text = "invoice", limit = 5, explanation = ""),
        )!!

        assertTrue(
            chain.none { it is TList<*> },
            "a predicate rides inside its operation's params, never as a chain step: " +
                chain.map { it::class.simpleName },
        )
    }

    @Test
    fun thePhotoPlanLowersToTheShippedOpWithItsWindowAndBound() = runTest {
        val proxy = createMiaProxy(backgroundScope)

        val chain = lowering(proxy).lower(
            QueryPlan.FindPhotos(TimeWindow(100L, 200L, "a window"), limit = 7, explanation = ""),
        )!!

        val op = chain.filterIsInstance<Operation>().single()
        assertEquals("tenshu/file/system/photosCapturedBetween", op.schema.id.get())
        assertEquals(7L, (op.params["tenshu/file/system/photosCapturedBetween/limit"] as TInteger).get())
    }

    @Test
    fun everyLoweredChainCarriesItsBound() = runTest {
        val proxy = createMiaProxy(backgroundScope)
        val named = lowering(proxy).lower(
            QueryPlan.FindFilesNamed(text = "x", limit = 5, explanation = ""),
        )!!

        val take = named.filterIsInstance<Operation>().single { it.schema.id.get() == Take.ID }
        assertEquals(5L, (take.params[Take.Params.N] as TInteger).get())
    }

    @Test
    fun aNoMatchLowersToNothingAtAll() = runTest {
        val proxy = createMiaProxy(backgroundScope)
        assertNull(lowering(proxy).lower(QueryPlan.NoMatch("nope")))
    }

    /**
     * The chains the planner actually emits must pass the policy — MQ-D10's "in v1 it
     * should never reject anything the planner emits" stated as a test rather than as a
     * hope.
     */
    @Test
    fun everyPlannerChainPassesTheValidator() = runTest {
        val proxy = createMiaProxy(backgroundScope)
        val window = TimeWindow(0L, 1L, "w")
        val plans = listOf<QueryPlan>(
            QueryPlan.FindFilesNamed(text = "invoice", limit = 5, explanation = ""),
            QueryPlan.FindPhotos(window, limit = 5, explanation = ""),
            QueryPlan.FindPlaces(text = "cafe", limit = 5, explanation = ""),
            QueryPlan.RecallMoments(window, limit = 5, explanation = ""),
            QueryPlan.FindWorkouts(window, limit = 5, explanation = ""),
            QueryPlan.FindDevices(text = "lamp", limit = 5, explanation = ""),
            QueryPlan.SumPaid(text = "marmalade", explanation = ""),
        )
        // ⚠⚠ The field-use table fails closed, so a lowering missing from this list is one whose
        // first real question could be refused in production. Every chain the proxy runs, the
        // second stages of the joins included, is here.
        val lowering = lowering(proxy)
        val chains = plans.map { plan -> plan.toString() to lowering.lower(plan)!! } + listOf(
            "momentsAtPlace" to lowering.lowerMomentsAtPlace("place-1", limit = 1),
            "labelSearch" to lowering.lowerLabelSearch("dog", limit = 5),
            "photosLike" to lowering.lowerPhotosLike("a beach", limit = 5),
            "photosNear" to lowering.lowerPhotosNear(latE7 = 1, lngE7 = 2, radiusM = 3, limit = 5),
            "calendar" to lowering.lowerCalendarOccurrences(
                kotlinx.datetime.LocalDate(2026, 11, 17),
                kotlinx.datetime.LocalDate(2026, 11, 18),
                limit = 5,
            ),
        )

        chains.forEach { (name, chain) ->
            assertEquals(
                MiaChainValidator.Verdict.Allowed,
                MiaChainValidator.validate(chain, QueryPlanLowering.policyFor(MiaSource.entries.toSet())),
                "planner emitted a chain its own policy refuses: $name",
            )
        }
        assertEquals(
            MiaChainValidator.Verdict.Allowed,
            MiaChainValidator.validate(lowering.lowerLiveFiles(listOf("/a.jpg")), QueryPlanLowering.EXISTENCE_POLICY),
        )
    }

    /**
     * A4's fixed-policy reads (`core-chain-aggregates.md` §4.4): each passes its own policy, and each
     * policy is no wider than its read — a chain from another read is refused under it.
     */
    @Test
    fun theSumPaidReadsPassTheirOwnPolicies_andThosePoliciesStayNarrow() = runTest {
        val proxy = createMiaProxy(backgroundScope)
        val lowering = lowering(proxy)
        val hashes = lowering.lowerLiveFilesWithHashes(listOf("/docs/rewe.txt"))
        val onLines = lowering.lowerMentionsOnLines(listOf("c1"), "marmalade", QueryPlanLowering.MENTIONS_LIMIT)
        val totals = lowering.lowerTotalMentions(listOf("c1"), QueryPlanLowering.MENTIONS_LIMIT)

        assertEquals(MiaChainValidator.Verdict.Allowed, MiaChainValidator.validate(hashes, QueryPlanLowering.CONTENT_HASH_POLICY))
        assertEquals(MiaChainValidator.Verdict.Allowed, MiaChainValidator.validate(onLines, QueryPlanLowering.MENTIONS_POLICY))
        assertEquals(MiaChainValidator.Verdict.Allowed, MiaChainValidator.validate(totals, QueryPlanLowering.MENTIONS_POLICY))
        assertEquals(
            MiaChainValidator.Verdict.Allowed,
            MiaChainValidator.validate(lowering.lowerDocumentFacts(listOf("c1"), QueryPlanLowering.MENTIONS_LIMIT), QueryPlanLowering.MENTIONS_POLICY),
        )

        // ⚠ The hash is a projection the plain existence read may not make.
        assertTrue(MiaChainValidator.validate(hashes, QueryPlanLowering.EXISTENCE_POLICY) is MiaChainValidator.Verdict.Refused)
        // ⚠ The mention policy reaches mentions only: not labels, not the file plane.
        assertTrue(
            MiaChainValidator.validate(lowering.lowerLabelSearch("dog", limit = 5), QueryPlanLowering.MENTIONS_POLICY)
                is MiaChainValidator.Verdict.Refused,
        )
        assertTrue(MiaChainValidator.validate(hashes, QueryPlanLowering.MENTIONS_POLICY) is MiaChainValidator.Verdict.Refused)
        // ⚠ And a planned chain may not read mentions at all: the user's policy grants no mention field.
        assertTrue(
            MiaChainValidator.validate(onLines, QueryPlanLowering.policyFor(MiaSource.entries.toSet()))
                is MiaChainValidator.Verdict.Refused,
        )
        // ⚠ Stage one carries the document grant: revoked, the search is refused.
        assertTrue(
            MiaChainValidator.validate(
                lowering.lower(QueryPlan.SumPaid(text = "marmalade", explanation = ""))!!,
                QueryPlanLowering.policyFor(MiaSource.entries.toSet() - MiaSource.DOCUMENT_TEXT),
            ) is MiaChainValidator.Verdict.Refused,
        )
    }

    @Test
    fun revokingVisualSearchRemovesTheOpFromThePolicy() {
        val all = MiaSource.entries.toSet()

        assertTrue(PhotosLike.ID in QueryPlanLowering.policyFor(all).allowedOperationIds)
        assertTrue(
            PhotosLike.ID !in QueryPlanLowering.policyFor(all - MiaSource.VISUAL_SEARCH).allowedOperationIds,
        )
    }

    @Test
    fun theLabelsGrantAloneDoesNotOpenTheVisualSearchOp() {
        // ⚠⚠ The check the SERVICE allowlist cannot make. `LABELS` and `VISUAL_SEARCH` share
        // `InferenceService`, so with only the first granted the service check still passes — and
        // before MQ-4 narrowed the op set, that was the *whole* validator opinion. The op is the
        // only thing that tells the two chains apart.
        val labelsOnly = setOf(MiaSource.LABELS)
        val policy = QueryPlanLowering.policyFor(labelsOnly)

        assertTrue(
            InferenceService.ID in policy.allowedServiceIds,
            "the service is reachable on the labels grant alone, which is the point",
        )
        assertTrue(PhotosLike.ID !in policy.allowedOperationIds)
    }
}
