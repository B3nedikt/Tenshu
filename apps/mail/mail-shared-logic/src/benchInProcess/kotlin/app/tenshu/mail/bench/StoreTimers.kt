package app.tenshu.mail.bench

import org.tenshu.core.Data
import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.ObserverPhase
import org.tenshu.core.common.proxy.ProxyContext
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.proxy.db.DatabaseLock
import org.tenshu.core.entity.DataId
import java.util.concurrent.atomic.AtomicLong

/**
 * Every **outermost** hold of the store's lock, timed: what MR-0 asks of the build ("how long it
 * holds the store per slice or transaction") and of a change. ⚠ The hold, not the wait for it:
 * timing starts once [delegate] has granted the lock. A nested `withLock` (a read inside a
 * transaction) is part of its outer hold.
 */
class HoldRecorder(private val delegate: DatabaseLock) : DatabaseLock {
    private val depth = ThreadLocal.withInitial { IntArray(1) }
    private val holds = ArrayList<Long>()

    override fun <R> withLock(block: () -> R): R = delegate.withLock {
        val d = depth.get()
        if (d[0]++ > 0) {
            try {
                block()
            } finally {
                d[0]--
            }
        } else {
            val start = System.nanoTime()
            try {
                block()
            } finally {
                val held = System.nanoTime() - start
                d[0]--
                synchronized(holds) { holds += held }
            }
        }
    }

    /** A position to measure [since] from. */
    fun mark(): Int = synchronized(holds) { holds.size }

    fun since(mark: Int): Holds = Holds(synchronized(holds) { holds.subList(mark, holds.size).toLongArray() })
}

/** A set of store holds, in nanoseconds. */
class Holds(private val nanos: LongArray) {
    private val sorted = nanos.sortedArray()
    val count: Int get() = nanos.size
    val totalMs: Double get() = nanos.sum() / 1e6
    val maxMs: Double get() = (sorted.lastOrNull() ?: 0L) / 1e6
    fun percentileMs(p: Double): Double = if (sorted.isEmpty()) 0.0 else sorted[((sorted.size - 1) * p).toInt()] / 1e6
    fun over(ms: Long): Int = nanos.count { it > ms * 1_000_000 }

    override fun toString(): String =
        "holds=$count total=${fmt(totalMs)}ms p50=${fmt(percentileMs(0.5))}ms p99=${fmt(percentileMs(0.99))}ms " +
            "max=${fmt(maxMs)}ms >100ms=${over(100)} >1s=${over(1_000)}"
}

/**
 * Times one observer: put around the thread index's maintainer, it says what the maintainer
 * itself costs a write, apart from the save and the relation maintenance around it.
 */
class TimedObserver(private val delegate: DataObserver) : DataObserver {
    private val nanos = AtomicLong()

    val ms: Double get() = nanos.get() / 1e6

    fun reset() = nanos.set(0)

    private inline fun <R> timed(block: () -> R): R {
        val start = System.nanoTime()
        try {
            return block()
        } finally {
            nanos.addAndGet(System.nanoTime() - start)
        }
    }

    override fun onDataSaved(data: Data, origin: WriteOrigin) = timed { delegate.onDataSaved(data, origin) }

    override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) = timed { delegate.onDataDeleted(dataId, origin) }

    override fun beforeDataDeleted(dataId: DataId, origin: WriteOrigin) = timed { delegate.beforeDataDeleted(dataId, origin) }

    companion object {
        /**
         * Swaps the proxy's thread-index maintainer (an `internal` class of `:mail-service-proxy`,
         * found by name) for a timed one in the same phase. ⚠ Nothing may install it again after.
         */
        fun aroundThreadIndex(proxy: ProxyContext): TimedObserver {
            val maintainer = proxy.observerRegistry.snapshot().single { it::class.simpleName == "MailThreadIndexMaintainer" }
            proxy.observerRegistry.remove(maintainer)
            return TimedObserver(maintainer).also { proxy.observerRegistry.add(it, ObserverPhase.RELATION_MAINTENANCE) }
        }
    }
}
