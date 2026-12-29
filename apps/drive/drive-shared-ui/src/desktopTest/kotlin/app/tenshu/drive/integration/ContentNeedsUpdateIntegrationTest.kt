package app.tenshu.drive.integration

import app.tenshu.drive.data.FilesRepository
import app.tenshu.drive.data.RepositoryError
import app.tenshu.drive.data.RepositoryResult
import app.tenshu.drive.integration.utils.AppIntegrationKoin
import app.tenshu.drive.integration.utils.startAppIntegrationKoin
import app.tenshu.error.ErrorCopyKey
import app.tenshu.error.errorCopyKeyForId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.koin.core.qualifier.named
import org.koin.dsl.module
import org.tenshu.core.Data
import org.tenshu.core.TenshuException
import org.tenshu.core.common.proxy.OperationContext
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.executor.AsyncOperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementation
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.file.FileService
import org.tenshu.sync.OpenContentStream
import org.tenshu.sync.ReadNeedsUpdateError
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A file whose content a newer build wrote does not open as "may still be syncing"
 * (`core-schema-fence-relaxation.md` §8.3). A read that brings no bytes cannot say why, so the
 * repository asks the content stream, which can.
 */
class ContentNeedsUpdateIntegrationTest {

    private var appKoin: AppIntegrationKoin? = null

    @After
    fun tearDown() {
        appKoin?.stop()
    }

    @Test
    fun bytesWrittenByANewerBuildAreReportedAsNeedingAnUpdate() = runBlocking {
        val repository = repository(streamRefusal = true)

        val error = assertIs<RepositoryResult.Error>(repository.getRemoteFile("/later.txt")).error

        assertEquals(
            errorCopyKeyForId(ReadNeedsUpdateError.ID),
            assertIs<RepositoryError.Unknown>(error).copyKey,
        )
    }

    /** The control: with nothing refusing, absent bytes stay the "not here yet" sentence. */
    @Test
    fun bytesThatAreOnlyAbsentStayContentUnavailable() = runBlocking {
        val repository = repository(streamRefusal = false)

        val error = assertIs<RepositoryResult.Error>(repository.getRemoteFile("/later.txt")).error

        assertEquals(ErrorCopyKey.CONTENT_UNAVAILABLE, assertIs<RepositoryError.Unknown>(error).copyKey)
    }

    private fun repository(streamRefusal: Boolean): FilesRepository {
        val koin = startAppIntegrationKoin(
            clientId = "app.tenshu.drive.test",
            additionalModules = listOf(
                module {
                    single<OperationImplementationFactory> {
                        val platform =
                            get<(String) -> OperationImplementation>(named("platformImplementationFactory"))
                        OperationImplementationFactory { id ->
                            if (streamRefusal && id == OpenContentStream.ID) RefusingStream else platform(id)
                        }
                    }
                },
            ),
        )
        appKoin = koin
        return koin.get()
    }

    /** What the proxy answers for a manifest written ahead of this build. */
    private object RefusingStream : AsyncOperationImplementation {
        override suspend fun <T : Data?> execute(
            sessionContext: SessionContext,
            operationContext: OperationContext?,
            implementationFactory: OperationImplementationFactory,
            caller: Any?,
            params: Map<String, Data>?,
        ): T = throw TenshuException(ReadNeedsUpdateError.create(sessionContext.context, listOf(FileService.ID)))
    }
}
