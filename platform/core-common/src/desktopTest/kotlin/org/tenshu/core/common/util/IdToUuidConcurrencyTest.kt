package org.tenshu.core.common.util

import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * `idToUuid`'s memo is read lock-free while other threads insert and republish it — the parser
 * asks from every decoding thread at once. Every answer must be the hash, whoever got there first.
 */
class IdToUuidConcurrencyTest {

    @Test
    fun everyThreadGetsTheHash_whileOthersGrowTheMemo() {
        val threads = 8
        val start = CyclicBarrier(threads)
        val failure = AtomicReference<Throwable>()
        val workers = List(threads) { n ->
            thread {
                try {
                    start.await()
                    for (i in 0 until 3_000) {
                        // Shared ids every thread races on, between ids only this thread adds.
                        for (id in listOf("tenshu/concurrency/shared/${i % 500}", "tenshu/concurrency/own-$n/$i")) {
                            assertEquals(reference(id), idToUuid(id).toHexString(), id)
                        }
                    }
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                }
            }
        }
        workers.forEach { it.join() }
        assertNull(failure.get())
    }

    /** The hash computed outright, with no memo in the way. */
    private fun reference(id: String): String {
        val namespace = md5Hash("tenshu".encodeToByteArray()).also(::stamp)
        return md5Hash(namespace + id.encodeToByteArray()).also(::stamp).toHexString()
    }

    private fun stamp(hash: ByteArray) {
        hash[6] = (hash[6].toInt() and 0x0F or 0x30).toByte()
        hash[8] = (hash[8].toInt() and 0x3F or 0x80).toByte()
    }
}
