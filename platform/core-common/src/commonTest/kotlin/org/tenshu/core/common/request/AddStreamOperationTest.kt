package org.tenshu.core.common.request

import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import org.tenshu.core.request.RequestChain
import org.tenshu.core.schema.int
import org.tenshu.core.schema.operation
import org.tenshu.core.schema.string
import org.tenshu.core.toTString
import kotlin.test.Test
import kotlin.test.assertNotEquals

/**
 * A stream op called straight on a service sits on an **empty** chain (`TenshuEnvironment.getService`),
 * so an id over the callstack alone was the hash of an empty list, `1`, for every such op, and Photos'
 * map-download progress joined its People & pets revision stream and failed on the first `TInteger`.
 * Ids are minted per subscription now ([mintStreamId]); these pin that no two subscriptions share one,
 * whatever the op and its arguments.
 */
class AddStreamOperationTest {

    @Test
    fun differentOpsOnAServiceChainGetDifferentStreamIds() = runTest {
        val proxy = TestProxy(coroutineScope = backgroundScope)
        val root = LocalRequestChain(proxy.localTaskExecutor, proxy.tContext)

        val revision = root.addStreamOperation(RevisionOp, RevisionOp.id.get() + "/streamId").streamId
        val progress = root.progress("at", proxy).streamId

        assertNotEquals(revision, progress)
    }

    @Test
    fun theSameOpWithDifferentArgumentsGetsDifferentStreamIds() = runTest {
        val proxy = TestProxy(coroutineScope = backgroundScope)
        val root = LocalRequestChain(proxy.localTaskExecutor, proxy.tContext)

        assertNotEquals(root.progress("at", proxy).streamId, root.progress("ch", proxy).streamId)
    }

    /**
     * ⚠⚠ Not one shared stream: a shared one is closed by whichever subscriber leaves last among those
     * that had registered, under one that had not registered yet (`IdenticalObserversStreamIdTest`).
     */
    @Test
    fun theSameOpWithTheSameArgumentsGetsItsOwnStream() = runTest {
        val proxy = TestProxy(coroutineScope = backgroundScope)
        val root = LocalRequestChain(proxy.localTaskExecutor, proxy.tContext)

        assertNotEquals(root.progress("at", proxy).streamId, root.progress("at", proxy).streamId)
    }

    private fun RequestChain.progress(regionId: String, proxy: TestProxy): RequestChain =
        addStreamOperation(
            schema = ProgressOp,
            streamIdParam = PROGRESS_STREAM_ID,
            params = mapOf(PROGRESS_REGION_ID to regionId.toTString(proxy.tContext)),
        )

    private companion object {
        const val PROGRESS_ID = "test/addStreamOperation/progress"
        const val PROGRESS_REGION_ID = "$PROGRESS_ID/regionId"
        const val PROGRESS_STREAM_ID = "$PROGRESS_ID/streamId"

        val ProgressOp = operation(
            id = PROGRESS_ID,
            params = {
                string(PROGRESS_REGION_ID)
                int(PROGRESS_STREAM_ID)
            },
        )

        val RevisionOp = operation(
            id = "test/addStreamOperation/revision",
            params = { int("test/addStreamOperation/revision/streamId") },
        )
    }
}
