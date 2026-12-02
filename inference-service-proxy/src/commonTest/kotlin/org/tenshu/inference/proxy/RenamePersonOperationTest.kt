package org.tenshu.inference.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.proxy.LocalTaskExecutor
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.getDataIdHash
import org.tenshu.inference.FaceGroupsUnavailable
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.InferenceService
import org.tenshu.inference.MediaLabel
import org.tenshu.inference.ModelProvenance
import org.tenshu.inference.client.inferenceServiceClientModule
import org.tenshu.inference.common.inferenceServiceCommonModule
import org.tenshu.inference.nameFaceGroup
import org.tenshu.inference.renamePerson
import org.tenshu.preference.DeviceSetting
import org.tenshu.preference.Preference
import org.tenshu.preference.RealmSetting
import org.tenshu.preference.common.preferenceServiceCommonModule
import org.tenshu.sync.common.TombstoneEmitter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `renamePerson` (IN-6 F6c-1, `photos-people-and-pets.md` §6a F6c.4): the op that DELETES typed names.
 */
class RenamePersonOperationTest {

    private val thisDevice = "device-a"
    private val capability = InferenceCapability.FACE_CLUSTERING

    /** Records what the rename asked to tombstone; [answer] `null` plays a realm that cannot name them. */
    private class RecordingEmitter(var answer: ((List<TombstoneEmitter.Target>) -> List<String>?) = { t -> t.map { "block" } }) :
        TombstoneEmitter {
        val batches = mutableListOf<List<TombstoneEmitter.Target>>()
        override fun emit(targetEntityId: DataId, targetEntityType: String, revokedDeviceId: String?): String? =
            emit(targetEntityId.getDataIdHash().toString(), targetEntityType, revokedDeviceId)
        override fun emit(targetEntityIdHash: String, targetEntityType: String, revokedDeviceId: String?): String = "block"
        override fun emitWithCascade(targetEntityId: DataId, targetEntityType: String, cascadedEntityIds: List<DataId>): String? =
            emit(targetEntityId, targetEntityType)
        override fun emitAll(targets: List<TombstoneEmitter.Target>): List<String>? {
            batches += targets
            return answer(targets)
        }
    }

    private fun proxy(emitter: TombstoneEmitter? = RecordingEmitter()): TestProxy = TestProxy(
        schemaRegistry = createCoreTestRegistry().apply {
            registerConfig(preferenceServiceCommonModule)
            registerConfig(inferenceServiceCommonModule)
            registerConfig(inferenceServiceClientModule)
        },
        implementationFactoryOverride = { id, _ ->
            inferenceServiceProxyImplementationFactory(
                id = id,
                registry = InferenceBackendRegistry(listOf(FakeInferenceBackend())),
                embeddings = InMemoryEmbeddingStore(),
                deviceId = thisDevice,
                tombstoneEmitter = { emitter },
            )
        },
    )

    private fun service(proxy: TestProxy): InferenceService {
        val executor = LocalTaskExecutor(proxy.executionContext)
        val env = TenshuEnvironment(
            taskExecutor = executor,
            schemaRegistry = proxy.schemaRegistry,
            requestChainFactory = { context -> LocalRequestChain(executor, context) },
            tContext = proxy.tContext,
        )
        return env.getService(InferenceService.ID)
    }

    private fun <T> TestProxy.write(preference: Preference<T>, value: T, deviceId: String? = null) {
        executionContext.saveData(
            if (deviceId == null) {
                Entity.create<RealmSetting>(
                    context = tContext,
                    composite = RealmSetting.create(context = tContext, preferenceId = preference.id, value = preference.adapter.toData(value, tContext)),
                )
            } else {
                Entity.create<DeviceSetting>(
                    context = tContext,
                    composite = DeviceSetting.create(
                        context = tContext,
                        deviceId = deviceId,
                        preferenceId = preference.id,
                        value = preference.adapter.toData(value, tContext),
                    ),
                )
            },
        )
    }

    private fun TestProxy.consent() {
        write(capability.realmConsent, true)
        write(capability.deviceConsent, true, deviceId = thisDevice)
    }

    private fun TestProxy.labelId(filePath: String, name: String) = DataId.StringDataId.create(
        context = tContext,
        type = MediaLabel.ID,
        keyValue = MediaLabel.labelKey(filePath, capability, name),
    )

    private fun TestProxy.stored(filePath: String, name: String): Any? = executionContext.database.getData(labelId(filePath, name))

    /** A row a MODEL wrote under a person's name — which no rename may promote or remove. */
    private fun TestProxy.modelRow(filePath: String, name: String) {
        executionContext.saveData(
            Entity.create<MediaLabel>(
                context = tContext,
                composite = MediaLabel.create(
                    context = tContext,
                    filePath = filePath,
                    capability = capability,
                    label = name,
                    confidencePerMille = 640,
                    producedBy = ModelProvenance(modelId = "some-model", modelVersion = 1),
                ),
            ),
        )
    }

    private suspend fun InferenceService.left(from: String, to: String): Long? =
        (renamePerson(from, to) as? TResult.Success)?.value?.get()

    @Test
    fun aRenameMovesEveryPhotographAndTombstonesTheOldRows() = runTest {
        val emitter = RecordingEmitter()
        val proxy = proxy(emitter).apply { consent() }
        val service = service(proxy)
        service.nameFaceGroup(listOf("/a.jpg", "/b.jpg"), "Ana")

        assertEquals(0L, service.left("Ana", "Anna"), "nothing still carries the old name")

        assertNotNull(proxy.stored("/a.jpg", "Anna"))
        assertNotNull(proxy.stored("/b.jpg", "Anna"))
        assertNull(proxy.stored("/a.jpg", "Ana"), "the old row is gone")
        assertNull(proxy.stored("/b.jpg", "Ana"))
        // ⚠⚠ Through the wire, not only locally: a bare local delete is resurrected by the relay's echo.
        assertEquals(
            setOf(proxy.labelId("/a.jpg", "Ana"), proxy.labelId("/b.jpg", "Ana")),
            emitter.batches.single().map { it.entityId }.toSet(),
        )
        assertTrue(emitter.batches.single().all { it.entityType == MediaLabel.ID })
    }

    @Test
    fun aMergeFoldsIntoThePersonWhoAlreadyHasTheName() = runTest {
        val proxy = proxy().apply { consent() }
        val service = service(proxy)
        service.nameFaceGroup(listOf("/a.jpg"), "Anna")
        service.nameFaceGroup(listOf("/both.jpg", "/b.jpg"), "Anne")

        assertEquals(0L, service.left("Anna", "Anne"))

        assertNotNull(proxy.stored("/a.jpg", "Anne"))
        assertNotNull(proxy.stored("/both.jpg", "Anne"))
        assertNull(proxy.stored("/a.jpg", "Anna"))
    }

    @Test
    fun theOldNameMatchesIgnoringCaseAsPeopleGroupsIt() = runTest {
        val proxy = proxy().apply { consent() }
        val service = service(proxy)
        service.nameFaceGroup(listOf("/a.jpg"), "anna")
        service.nameFaceGroup(listOf("/b.jpg"), "Anna")

        assertEquals(0L, service.left("Anna", "Anna Schmidt"))

        assertNull(proxy.stored("/a.jpg", "anna"))
        assertNull(proxy.stored("/b.jpg", "Anna"))
        assertNotNull(proxy.stored("/a.jpg", "Anna Schmidt"))
        assertNotNull(proxy.stored("/b.jpg", "Anna Schmidt"))
    }

    @Test
    fun aRowAModelProducedIsNeverTouched() = runTest {
        val proxy = proxy().apply { consent() }
        val service = service(proxy)
        service.nameFaceGroup(listOf("/a.jpg"), "Anna")
        proxy.modelRow("/m.jpg", "Anna")

        assertEquals(0L, service.left("Anna", "Anne"))

        assertNotNull(proxy.stored("/m.jpg", "Anna"), "the model's row stays")
        assertNull(proxy.stored("/m.jpg", "Anne"), "and is never promoted to a person's name")
    }

    @Test
    fun theNewRowKeepsThePersonsStamp() = runTest {
        val proxy = proxy().apply { consent() }
        val service = service(proxy)
        service.nameFaceGroup(listOf("/a.jpg"), "Anna")

        service.left("Anna", "Anne")

        val row = proxy.stored("/a.jpg", "Anne") as org.tenshu.core.Composite
        assertEquals(ModelProvenance.User.asString(), row.getField<org.tenshu.core.TString>(MediaLabel.Fields.PRODUCED_BY).get())
        assertEquals(1_000L, row.getField<org.tenshu.core.number.TInteger>(MediaLabel.Fields.CONFIDENCE_PER_MILLE).get())
    }

    @Test
    fun aRealmThatCannotNameTheTombstonesKeepsBothNamesAndTheSameRenameFinishesIt() = runTest {
        val emitter = RecordingEmitter(answer = { null })
        val proxy = proxy(emitter).apply { consent() }
        val service = service(proxy)
        service.nameFaceGroup(listOf("/a.jpg", "/b.jpg"), "Anna")

        // ⚠⚠ A superset, never a loss: the new rows are there, the old ones were not deleted.
        assertEquals(2L, service.left("Anna", "Anne"))
        assertNotNull(proxy.stored("/a.jpg", "Anne"))
        assertNotNull(proxy.stored("/a.jpg", "Anna"))

        emitter.answer = { t -> t.map { "block" } }
        assertEquals(0L, service.left("Anna", "Anne"), "repeating it finishes")
        assertNull(proxy.stored("/a.jpg", "Anna"))
        assertNotNull(proxy.stored("/a.jpg", "Anne"))
    }

    @Test
    fun withoutConsentNothingIsWrittenOrDeleted() = runTest {
        val proxy = proxy().apply { consent() }
        val service = service(proxy)
        service.nameFaceGroup(listOf("/a.jpg"), "Anna")
        proxy.write(capability.deviceConsent, false, deviceId = thisDevice)

        val result = service.renamePerson("Anna", "Anne")

        val error = (result as TResult.Failure<*>).error as FaceGroupsUnavailable
        assertEquals(FaceGroupsUnavailable.Reasons.NO_CONSENT, error.reason.get())
        assertNotNull(proxy.stored("/a.jpg", "Anna"))
        assertNull(proxy.stored("/a.jpg", "Anne"))
    }

    @Test
    fun aBlankOrUnchangedNameIsNotARename() = runTest {
        val emitter = RecordingEmitter()
        val proxy = proxy(emitter).apply { consent() }
        val service = service(proxy)
        service.nameFaceGroup(listOf("/a.jpg"), "Anna")

        service.renamePerson("Anna", "  ")
        service.renamePerson("Anna", "Anna")

        assertNotNull(proxy.stored("/a.jpg", "Anna"))
        assertTrue(emitter.batches.isEmpty())
    }
}
