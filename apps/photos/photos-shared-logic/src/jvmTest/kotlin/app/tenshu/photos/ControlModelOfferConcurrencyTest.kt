package app.tenshu.photos

import app.tenshu.photos.ui.setup.ControlModelOffer
import app.tenshu.photos.ui.setup.ModelOfferSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** [ControlModelOffer.refresh] called from many threads at once starts exactly one read. */
class ControlModelOfferConcurrencyTest {

    @Test
    fun racingRefreshesStartOneRead() {
        val reads = AtomicInteger()
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        val source = object : ModelOfferSource {
            override suspend fun offeredCapabilityIds(): Set<String>? {
                reads.incrementAndGet()
                release.await(5, TimeUnit.SECONDS)
                done.countDown()
                return emptySet()
            }
        }
        val offer = ControlModelOffer(source, CoroutineScope(SupervisorJob() + Dispatchers.IO))
        val callers = 16
        val start = CyclicBarrier(callers)
        val threads = List(callers) { thread { start.await(); offer.refresh() } }
        threads.forEach { it.join() }
        release.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(1, reads.get())
    }
}
