package org.tenshu.ingest.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.InvalidParameter
import org.tenshu.core.TString
import org.tenshu.core.TenshuException
import org.tenshu.core.ingest.CountSecurityScopedFolderMedia
import org.tenshu.core.ingest.PickSecurityScopedFolder
import org.tenshu.core.number.TInteger
import org.tenshu.core.toTString
import org.tenshu.ingest.test.createIngestProxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SecurityScopedFolderOperationsTest {
    @Test
    fun refusingTenshusOwnLocation_reachesTheCallerAsTheTypedRefusal() = runTest {
        val proxy = createIngestProxy(folderPicker = { SecurityScopedFolderPick.RefusedOwnDrive })

        val failure = assertFailsWith<TenshuException> {
            proxy.executionContext.executeAsync<Data?>(PickSecurityScopedFolder.ID, null, emptyMap())
        }

        assertTrue(PickSecurityScopedFolder.Refusal.isOwnDriveLocation(failure.error))
    }

    @Test
    fun aCancelledPick_isStillTheEmptyAnswer() = runTest {
        val proxy = createIngestProxy(folderPicker = { SecurityScopedFolderPick.Cancelled })

        val answer = proxy.executionContext.executeAsync<Data?>(PickSecurityScopedFolder.ID, null, emptyMap())

        assertEquals("", assertIs<TString>(answer).get())
    }

    @Test
    fun theCountComesFromTheHostHoldingTheGrant() = runTest {
        val proxy = createIngestProxy(folderMediaCounter = { if (it == "grant") 11 else null })

        val answer = proxy.count("grant")

        assertEquals(11L, assertIs<TInteger>(answer).get().toLong())
    }

    @Test
    fun aFolderTheHostCannotOpen_failsRatherThanCountingZero() = runTest {
        val proxy = createIngestProxy(folderMediaCounter = { null })

        val failure = assertFailsWith<TenshuException> { proxy.count("grant") }

        assertEquals(InvalidParameter.Reasons.GONE, assertIs<InvalidParameter>(failure.error).reason.get())
    }

    private suspend fun org.tenshu.core.common.TestProxy.count(grant: String): Data? =
        executionContext.executeAsync(
            operationId = CountSecurityScopedFolderMedia.ID,
            caller = null,
            params = mapOf(
                CountSecurityScopedFolderMedia.Params.GRANT to grant.toTString(executionContext.context),
            ),
        )
}
