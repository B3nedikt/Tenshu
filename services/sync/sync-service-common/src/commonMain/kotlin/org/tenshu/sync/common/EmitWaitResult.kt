package org.tenshu.sync.common

/**
 * How a wait on an emit consumer ended ([SyncBlockEmitter.awaitEmitIdleResult],
 * [SyncBlockEmitter.closeSyncLaneResult]).
 *
 * In-process only: never stored, never on the wire.
 */
enum class EmitWaitResult {
    /** The consumer reached the wait: everything handed to it before is sealed, or was refused and logged by it. */
    Sealed,

    /**
     * The consumer's scope ended, before the wait or during it. Nothing can be said about what was
     * handed to it: a caller that records "this went out" records nothing, and tries again later.
     */
    ConsumerGone;

    companion object {
        /** One answer for several consumers: sealed only when every one of them says so. */
        fun of(results: Iterable<EmitWaitResult>): EmitWaitResult =
            if (results.all { it == Sealed }) Sealed else ConsumerGone
    }
}
