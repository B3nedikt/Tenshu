package app.tenshu.photos

import app.tenshu.photos.ui.setup.ControlModelOffer
import app.tenshu.photos.ui.setup.ModelOfferSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.tenshu.inference.InferenceCapability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** What the Control beside Photos can offer (`photos-ai-windows.md` §3.5), read for the app run. */
class ControlModelOfferTest {

    private class Answers(vararg val answers: Set<String>?) : ModelOfferSource {
        var reads = 0
        override suspend fun offeredCapabilityIds(): Set<String>? = answers[minOf(reads++, answers.size - 1)]
    }

    private val faces = InferenceCapability.FACE_CLUSTERING
    private val search = InferenceCapability.SEMANTIC_IMAGE_SEARCH.id

    private var now: Duration = Duration.ZERO

    private fun offer(source: ModelOfferSource) =
        ControlModelOffer(source, CoroutineScope(Dispatchers.Unconfined), clock = { now })

    @Test
    fun unknownIsNotNoAndNeverReplacesAKnownAnswer() {
        val source = Answers(null, setOf(search), null)
        val offer = offer(source)
        offer.refresh()
        assertNull(ControlModelOffer.offers(offer.offered.value, faces), "a failed read is unknown")
        offer.refresh()
        assertEquals(false, ControlModelOffer.offers(offer.offered.value, faces), "an older Control: no face model")
        now += ControlModelOffer.MIN_INTERVAL
        offer.refresh()
        assertEquals(false, ControlModelOffer.offers(offer.offered.value, faces), "a slow Control is not an old one")
        assertEquals(3, source.reads)
    }

    /** Once faces are offered nothing can change the lines, so it stops asking; until then it asks again. */
    @Test
    fun itAsksAgainOnlyUntilFacesAreOffered() {
        val source = Answers(setOf(search), setOf(search, faces.id))
        val offer = offer(source)
        offer.refresh()
        now += ControlModelOffer.MIN_INTERVAL
        offer.refresh()
        assertEquals(true, ControlModelOffer.offers(offer.offered.value, faces), "a Control updated mid-run counts")
        now += ControlModelOffer.MIN_INTERVAL
        offer.refresh()
        offer.refresh()
        assertEquals(2, source.reads)
    }

    /**
     * ⚠⚠ Every focus gain refreshes; a known "no faces" is asked again only once [ControlModelOffer.MIN_INTERVAL]
     * has passed since it was answered, so a Control that never lists faces is not fetched on every focus.
     */
    @Test
    fun aKnownNoIsAskedAgainAtMostOncePerInterval() {
        val source = Answers(setOf(search))
        val offer = offer(source)
        offer.refresh()
        assertEquals(1, source.reads, "the first show always reads")
        repeat(5) {
            now += 1.minutes
            offer.refresh()
        }
        assertEquals(1, source.reads, "focus gains within the interval read nothing")
        now += 5.minutes
        offer.refresh()
        assertEquals(2, source.reads, "ten minutes on, it asks again")
        offer.refresh()
        assertEquals(2, source.reads)
    }

    /** An unknown answer is not throttled: Control unreachable at first show is asked again on the next focus. */
    @Test
    fun anUnknownAnswerIsAskedAgainAtOnce() {
        val source = Answers(null, null, setOf(search))
        val offer = offer(source)
        offer.refresh()
        offer.refresh()
        offer.refresh()
        assertEquals(3, source.reads)
        assertEquals(false, ControlModelOffer.offers(offer.offered.value, faces))
    }

    /** At most one read in flight: a refresh while one is running starts none, and the next one after it does. */
    @Test
    fun aReadInFlightIsNotDoubled() {
        val gate = CompletableDeferred<Unit>()
        var reads = 0
        val source = object : ModelOfferSource {
            override suspend fun offeredCapabilityIds(): Set<String>? {
                reads++
                gate.await()
                return null
            }
        }
        val offer = offer(source)
        offer.refresh()
        offer.refresh()
        assertEquals(1, reads)
        gate.complete(Unit)
        offer.refresh()
        assertEquals(2, reads, "the slot is free once the read completed")
    }
}
