package org.tenshu.inference.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.inference.ModelProvenance
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * PT-5a's rule (`photos-pets.md` §11.2) over hand-placed unit templates. In the plane a template at
 * `θ°` makes cosine `cos(Δθ)` with another, so 40° apart is 0.766 — at the ask cut (0.65) and under the
 * automatic one (0.85); 10° apart is 0.985 — one automatic group.
 */
class PetGroupingCandidatesTest {

    private val stamp = ModelProvenance("dinov2-small-zeroshot", 1, 1001)
    private val box = FaceBox(0.1f, 0.1f, 0.4f, 0.4f, 0.9f)

    private fun at(degrees: Double, dims: Int = 2): FloatArray = FloatArray(dims).also {
        it[0] = cos(degrees * PI / 180).toFloat()
        it[1] = sin(degrees * PI / 180).toFloat()
    }

    private fun row(path: String, vararg vectors: FloatArray) =
        FaceRow(path, vectors.mapIndexed { i, v -> StoredFace(box.copy(left = 0.1f + i * 0.4f, right = 0.4f + i * 0.4f), v) }, stamp)

    private fun candidates(
        rows: List<FaceRow>,
        named: Set<String> = emptySet(),
        no: Set<Pair<PetEndpoint, PetEndpoint>> = emptySet(),
        rules: PetCandidateRules = PetCandidateRules.BestGuess,
    ): List<List<String>> = petGroupingCandidates(rows, PetClustering.BestGuess, named, no, rules)
        .map { card -> card.faces.map { it.filePath } }

    private fun endpoint(path: String) = PetEndpoint.of(path, box)

    @Test
    fun twoLookalikesTheAutomaticCutLeftAloneAreAsked() {
        assertEquals(listOf(listOf("/a.jpg", "/b.jpg")), candidates(listOf(row("/a.jpg", at(0.0)), row("/b.jpg", at(40.0)))))
    }

    @Test
    fun aStarNeverChains_everyMemberIsMeasuredAgainstTheAnchor() {
        // A~B, B~C and C~D at 0.70; A~C and B~D at −0.02. Single-link would take all four.
        val rows = listOf(row("/a.jpg", at(0.0)), row("/b.jpg", at(45.6)), row("/c.jpg", at(91.2)), row("/d.jpg", at(136.8)))
        val cards = candidates(rows)
        // B and C tie at two neighbours; the address breaks it, so B anchors A and C. D is left alone.
        assertEquals(listOf(listOf("/b.jpg", "/a.jpg", "/c.jpg")), cards)
    }

    @Test
    fun aPhotographHoldingTwoAnimalsNeverReachesACard() {
        val crowded = row("/m.jpg", at(40.0), at(200.0))
        assertEquals(emptyList(), candidates(listOf(row("/a.jpg", at(0.0)), crowded)))
        // ⚠ The control: the same animal alone in its photograph is asked about.
        assertEquals(listOf(listOf("/a.jpg", "/m.jpg")), candidates(listOf(row("/a.jpg", at(0.0)), row("/m.jpg", at(40.0)))))
    }

    @Test
    fun aPhotographAlreadyNamedNeverReachesACard_soAYesDoesNotComeBack() {
        val rows = listOf(row("/a.jpg", at(0.0)), row("/b.jpg", at(40.0)))
        assertEquals(emptyList(), candidates(rows, named = setOf("/b.jpg")))
        assertEquals(emptyList(), candidates(rows, named = setOf("/a.jpg", "/b.jpg")))
    }

    @Test
    fun aTemplateCloseToAnAutomaticGroupJoinsIt_andSeedsNoCard() {
        // ⚠⚠ Rule 2 is load-bearing (§11.3's M7): X is that group's question (PT-5b's), not a card with Y.
        val group = listOf(row("/g1.jpg", at(0.0)), row("/g2.jpg", at(10.0)))
        val x = row("/x.jpg", at(40.0)) // 0.819 to the group, 0.819 to Y
        val y = row("/y.jpg", at(75.0))
        assertEquals(emptyList(), candidates(group + x + y))
        // ⚠ The control: with the margin off nothing joins, and X and Y form exactly the card rule 2 prevents.
        assertEquals(listOf(listOf("/x.jpg", "/y.jpg")), candidates(group + x + y, rules = PetCandidateRules.BestGuess.copy(joinMargin = -1f)))
    }

    @Test
    fun aTemplateNearerItsPoolNeighbourThanTheGroupStaysInThePool() {
        val group = listOf(row("/g1.jpg", at(0.0)), row("/g2.jpg", at(10.0)))
        // X: 0.707 to the group's centroid, 0.819 to Y — more than the margin closer to Y.
        val cards = candidates(group + row("/x.jpg", at(50.0)) + row("/y.jpg", at(85.0)))
        assertEquals(listOf(listOf("/x.jpg", "/y.jpg")), cards)
    }

    @Test
    fun theSameStoreAsksTheSameCardsInAnyOrder() {
        val rows = listOf(
            row("/a.jpg", at(0.0)), row("/b.jpg", at(40.0)), row("/c.jpg", at(-40.0)),
            row("/p.jpg", at(180.0)), row("/q.jpg", at(220.0)),
        )
        val first = candidates(rows)
        assertEquals(listOf(listOf("/a.jpg", "/b.jpg", "/c.jpg"), listOf("/p.jpg", "/q.jpg")), first)
        repeat(5) { seed -> assertEquals(first, candidates(rows.shuffled(kotlin.random.Random(seed)))) }
    }

    @Test
    fun aRecordedNoIsNeverAskedAcross() {
        val pair = listOf(row("/a.jpg", at(0.0)), row("/b.jpg", at(40.0)))
        assertEquals(emptyList(), candidates(pair, no = setOf(endpoint("/a.jpg") to endpoint("/b.jpg"))))
        // Either order of the pair is the same No.
        assertEquals(emptyList(), candidates(pair, no = setOf(endpoint("/b.jpg") to endpoint("/a.jpg"))))

        // ⚠ An unticked member's No is with the TICKED ones, not with the anchor: B and C may not share a card.
        val star = listOf(row("/a.jpg", at(0.0)), row("/b.jpg", at(35.0)), row("/c.jpg", at(-40.0)))
        assertEquals(listOf(listOf("/a.jpg", "/b.jpg")), candidates(star, no = setOf(endpoint("/b.jpg") to endpoint("/c.jpg"))))
    }

    @Test
    fun aCardHoldsAtMostTwelve_andItsOverflowAsksNoSecondCard() {
        // The anchor at 0.8 to thirteen others that are 0.64 to each other: one pet, one card.
        val dims = 16
        val anchor = FloatArray(dims).also { it[0] = 1f }
        val others = (1..13).map { i -> FloatArray(dims).also { it[0] = 0.8f; it[i] = 0.6f } }
        val rows = listOf(row("/a00.jpg", anchor)) + others.mapIndexed { i, v -> row("/m${(i + 1).toString().padStart(2, '0')}.jpg", v) }
        val cards = candidates(rows)
        assertEquals(1, cards.size)
        assertEquals(12, cards.single().size)
        assertEquals("/a00.jpg", cards.single().first())
    }

    @Test
    fun atMostFiveCards_largestFirst() {
        val dims = 20
        fun unit(i: Int, w: Float = 1f, j: Int = -1, wj: Float = 0f) = FloatArray(dims).also { it[i] = w; if (j >= 0) it[j] = wj }
        val pairs = (0 until 7).flatMap { k ->
            listOf(row("/p$k-1.jpg", unit(2 * k)), row("/p$k-2.jpg", unit(2 * k, 0.766f, 2 * k + 1, 0.643f)))
        }
        // A trio along dimension 14/15/16/17: the anchor is 0.766 to both, they are 0.587 to each other.
        val trio = listOf(
            row("/t-1.jpg", unit(14)),
            row("/t-2.jpg", unit(14, 0.766f, 15, 0.643f)),
            row("/t-3.jpg", unit(14, 0.766f, 16, 0.643f)),
        )
        val cards = candidates(pairs + trio)
        assertEquals(5, cards.size)
        assertEquals(3, cards.first().size)
        assertTrue(cards.drop(1).all { it.size == 2 })
    }

    @Test
    fun aPairIsForgottenWhenEitherPhotographGoes() = runTest {
        val a = PetEndpoint("/a.jpg", 100, 100, 400, 400)
        val b = PetEndpoint("/dir#1/b.jpg", 10, 20, 30, 40)
        val pair = PetPairs.record(a, b)!!
        val other = FaceRejection("/c.jpg", "Mochi", 1, 2, 3, 4)

        for (gone in listOf("/a.jpg", "/dir#1/b.jpg")) {
            val rejections = FaceRejections(file = null, path = null)
            rejections.add(listOf(pair, other))
            rejections.forget(listOf(gone))
            assertEquals(listOf(other), rejections.all(), "forgotten from $gone")
        }
    }

    @Test
    fun aPairKeyIsCanonicalAndReadsBack() {
        val a = PetEndpoint("/a.jpg", 100, 100, 400, 400)
        val b = PetEndpoint("/dir#1/b.jpg", 10, 20, 30, 40)
        val record = PetPairs.record(b, a)!!
        assertEquals(PetPairs.record(a, b), record)
        assertEquals("/a.jpg", record.filePath)
        assertEquals("/dir#1/b.jpg", record.pairedPath)
        assertEquals(a to b, PetPairs.pairOf(record))
        assertTrue(PetPairs.isReserved(record.name))
        assertNull(PetPairs.record(a, a), "a pair of one is no pair")
        assertNull(FaceRejection("/a.jpg", "Mochi", 1, 2, 3, 4).pairedPath, "an ordinary No is no pair")
    }

    @Test
    fun aStoreRecordsAPairOnlyWhileItHoldsBothPhotographs() = runTest {
        val store = InMemoryFaceTemplateStore().apply {
            put("/a.jpg", listOf(StoredFace(box, at(0.0))), stamp)
            put("/b.jpg", listOf(StoredFace(box, at(40.0))), stamp)
        }
        val held = PetPairs.record(endpoint("/a.jpg"), endpoint("/b.jpg"))!!
        val halfGone = PetPairs.record(endpoint("/a.jpg"), endpoint("/z.jpg"))!!
        assertEquals(1, store.reject(listOf(held, halfGone)))
        assertEquals(listOf(held), store.rejections())

        store.remove("/b.jpg")
        assertEquals(emptyList(), store.rejections(), "⚠⚠ the second endpoint's removal takes the pair")
    }
}
