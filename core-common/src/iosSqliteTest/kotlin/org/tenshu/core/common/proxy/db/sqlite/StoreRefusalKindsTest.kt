package org.tenshu.core.common.proxy.db.sqlite

import org.tenshu.core.common.proxy.db.RetryableStoreRefusal
import org.tenshu.core.common.proxy.db.StoreHandleFenced
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Which of the shared store's throws a caller that set something up over it may try again after
 * ([RetryableStoreRefusal]) and which is for good ([StoreHandleFenced]). `ClientRegistry` decides
 * by these two types what a failed system session initialisation means
 * (`sync-runtime-process-owner.md`, "As built (P2c)"): a refusal it does not recognise is final
 * for the process, and after an admission deferred at a background launch nothing would rebuild.
 */
class StoreRefusalKindsTest {

    private fun isRetryable(thrown: Throwable): Boolean = thrown is RetryableStoreRefusal

    private fun isFence(thrown: Throwable): Boolean = thrown is StoreHandleFenced

    @Test
    fun theRefusalsThatFenceNothing_mayBeTriedAgain() {
        val notNow = listOf(
            ReplicaAdmissionDeferred("no time left for the write"),
            WalResetPending("the -wal reset could not be verified"),
            ReplicaGateClosed("the gate is closed"),
            ProtectedDataUnavailable("before first unlock"),
            StoreUnavailable("not now"),
        )
        notNow.forEach { refusal ->
            assertTrue(isRetryable(refusal), "${refusal::class.simpleName} is not marked retryable")
            assertFalse(isFence(refusal), "${refusal::class.simpleName} reads as a fence")
        }
    }

    @Test
    fun anAccessThatFailed_mayBeTriedAgain_andItsNextAttemptMeetsTheFence() {
        val failed = listOf(
            ReplicaAccessFailed(ReplicaFence.COMMIT_FAILED, "a statement failed"),
            RowTooLarge(bytes = 2, limit = 1),
            StoreFull(usedPages = 2, limit = 1),
        )
        failed.forEach { refusal ->
            assertTrue(isRetryable(refusal), "${refusal::class.simpleName} is not marked retryable")
            assertFalse(isFence(refusal))
        }
    }

    @Test
    fun aFencedHandle_isForGood() {
        val fenced = ReplicaReplaced(ReplicaFence.COMMIT_FAILED)

        assertTrue(isFence(fenced))
        assertFalse(isRetryable(fenced), "a fence that also read as retryable would be tried again for ever")
    }
}
