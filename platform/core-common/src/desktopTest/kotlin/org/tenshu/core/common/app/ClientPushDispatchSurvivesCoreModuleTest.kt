package org.tenshu.core.common.app

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.tenshu.core.StreamElementDispatcher
import org.tenshu.core.common.request.TaskExecutor
import org.tenshu.core.app.OpenTargetRequest
import org.tenshu.core.common.DefaultInteractorProvider
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.createTestContext
import org.tenshu.core.common.di.coreCommonModule
import org.tenshu.core.common.parser.BinaryParser
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.transport.RemoteBinaryTaskExecutor
import org.tenshu.core.common.transport.TaskTransport
import org.tenshu.core.entity.DataId
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A desktop app wires its executor's pushes with [wireClientPushDispatch], and `coreCommonModule`'s interactor provider
 * used to replace that handler with one that passes stream elements only, once the provider was built after the
 * executor (every app: the provider resolves the executor). Every cross-app open pushed to a desktop app was then
 * dropped without a trace (found opening a file from Nautilus, `desktop-linux-file-manager.md` F4).
 */
class ClientPushDispatchSurvivesCoreModuleTest {

    private class Transport : TaskTransport {
        override val isConnected = true
        override fun bind() {}
        override fun unbind() {}
        override suspend fun call(request: ByteArray): ByteArray = ByteArray(0)
        override fun sendFile(uri: String) {}
        override var onCallback: ((ByteArray) -> Unit)? = null
    }

    @Test
    fun anOpenTargetPushedToAWiredAppReachesItsInbox() = runBlocking {
        val registry = createCoreTestRegistry()
        val context = createTestContext()
        val inbox = OpenTargetInbox()
        val transport = Transport()
        val koin = koinApplication {
            modules(
                coreCommonModule(),
                module {
                    single<TaskExecutor> {
                        RemoteBinaryTaskExecutor(
                            serializer = BinarySerializer(),
                            parser = BinaryParser(registry, registry),
                            transport = transport,
                            context = context,
                            externalScope = this@runBlocking,
                        ).also { it.wireClientPushDispatch(streams = { get<StreamElementDispatcher>() }, openTargets = { inbox }) }
                    }
                },
            )
        }.koin
        // The order every app gets: the provider is built after, and by resolving, the executor.
        koin.get<DefaultInteractorProvider>()

        val target = DataId.StringDataId.create(context = context, type = "tenshu/test/file", keyValue = "/F4/a.txt")
        transport.onCallback!!.invoke(BinarySerializer().serialize(OpenTargetRequest.create(context, target)))
        assertEquals(target, withTimeout(5_000) { inbox.targets.first() })
        koin.close()
    }
}
