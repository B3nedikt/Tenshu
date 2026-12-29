package org.tenshu.inference.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.proxy.LocalTaskExecutor
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.entity.Entity
import org.tenshu.core.get
import org.tenshu.inference.FaceGroupsUnavailable
import org.tenshu.inference.GroupedFace
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.InferenceService
import org.tenshu.inference.ModelProvenance
import org.tenshu.inference.RejectedFace
import org.tenshu.inference.client.inferenceServiceClientModule
import org.tenshu.inference.common.inferenceServiceCommonModule
import org.tenshu.inference.namePetGroup
import org.tenshu.inference.petGroupingCandidates
import org.tenshu.inference.petSuggestionRejections
import org.tenshu.inference.rejectPetGrouping
import org.tenshu.inference.rejectPetSuggestion
import org.tenshu.preference.DeviceSetting
import org.tenshu.preference.Preference
import org.tenshu.preference.RealmSetting
import org.tenshu.preference.common.preferenceServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * PT-5a's two ops over the wire (`photos-pets.md` §11.4–§11.5): `petGroups`' gates and refusals, a Yes
 * (a name) and a No (a cannot-link) each keeping the card from coming back, and the reserved key never
 * crossing the boundary in either direction.
 */
class PetGroupingOperationsTest {

    private val thisDevice = "device-a"
    private val pet = InferenceCapability.PET_RECOGNITION
    private val stamp = ModelProvenance("dinov2-small-zeroshot", 1, 1001)

    /** 0.766 apart: under the automatic cut, over the ask cut. */
    private val dog = floatArrayOf(1f, 0f, 0f)
    private val dogAgain = floatArrayOf(0.766f, 0.643f, 0f)
    private val box = listOf(100, 100, 400, 400)

    private class FakePets(override val provenance: ModelProvenance, var present: Boolean = true) : PetBackend {
        override fun available() = present
        override suspend fun findPets(bytes: ByteArray, orientation: Int?): PetOutcome = PetOutcome.Failed
    }

    private fun proxy(pets: FaceTemplateStore, backend: PetBackend? = FakePets(stamp)): TestProxy = TestProxy(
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
                faceGrouping = FaceGroupingComponents(InMemoryFaceTemplateStore(), FaceClustering.Measured),
                petGrouping = FaceGroupingComponents(pets, PetClustering.BestGuess),
                petBackend = backend,
            )
        },
    )

    private fun service(proxy: TestProxy): InferenceService {
        val executor = LocalTaskExecutor(proxy.sessionContext)
        return TenshuEnvironment(
            taskExecutor = executor,
            schemaRegistry = proxy.schemaRegistry,
            requestChainFactory = { context -> LocalRequestChain(executor, context) },
            tContext = proxy.tContext,
        ).getService(InferenceService.ID)
    }

    private fun <T> TestProxy.write(preference: Preference<T>, value: T, deviceId: String? = null) {
        sessionContext.saveData(
            if (deviceId == null) {
                Entity.create<RealmSetting>(context = tContext, composite = RealmSetting.create(context = tContext, preferenceId = preference.id, value = preference.adapter.toData(value, tContext)))
            } else {
                Entity.create<DeviceSetting>(context = tContext, composite = DeviceSetting.create(context = tContext, deviceId = deviceId, preferenceId = preference.id, value = preference.adapter.toData(value, tContext)))
            },
        )
    }

    private fun TestProxy.consentToPets() {
        write(pet.realmConsent, true)
        write(pet.deviceConsent, true, deviceId = thisDevice)
    }

    private fun face(vector: FloatArray) = StoredFace(FaceBox(0.1f, 0.1f, 0.4f, 0.4f, 0.9f), vector)

    private suspend fun twoPhotosOfOneDog(): FaceTemplateStore = InMemoryFaceTemplateStore().apply {
        put("/a.jpg", listOf(face(dog)), stamp)
        put("/b.jpg", listOf(face(dogAgain)), stamp)
    }

    private fun TResult<TList<GroupedFace>>.cards(): List<List<String>> =
        (this as TResult.Success<TList<GroupedFace>>).value!!.toList().filterIsInstance<GroupedFace>()
            .groupBy({ it.groupId.get() }, { it.filePath.get() }).values.toList()

    private fun TResult<*>.reason(): String =
        ((this as TResult.Failure).error as FaceGroupsUnavailable).reason.get()

    private fun TResult<*>.count(): Long = ((this as TResult.Success<*>).value as org.tenshu.core.number.TInteger).get()

    @Test
    fun theCandidatesAreTheLookalikesTheAutomaticCutLeftAlone() = runTest {
        val proxy = proxy(twoPhotosOfOneDog()).apply { consentToPets() }
        assertEquals(listOf(listOf("/a.jpg", "/b.jpg")), service(proxy).petGroupingCandidates(10).cards())
    }

    @Test
    fun refusedAsPetGroupsIs_andAWithdrawalDeletesFirst() = runTest {
        val noConsent = proxy(twoPhotosOfOneDog())
        assertEquals(FaceGroupsUnavailable.Reasons.NO_CONSENT, service(noConsent).petGroupingCandidates(10).reason())
        val noModels = proxy(twoPhotosOfOneDog(), backend = FakePets(stamp, present = false)).apply { consentToPets() }
        assertEquals(FaceGroupsUnavailable.Reasons.NO_BACKEND, service(noModels).petGroupingCandidates(10).reason())

        val pets = twoPhotosOfOneDog()
        val withdrawn = proxy(pets).apply {
            consentToPets()
            write(pet.deviceConsent, false, deviceId = thisDevice)
        }
        assertEquals(FaceGroupsUnavailable.Reasons.NO_CONSENT, service(withdrawn).petGroupingCandidates(10).reason())
        assertNull(pets.provenance(), "⚠⚠ pets.log cleared before the refusal")
    }

    @Test
    fun aYesIsANameAndTheCardDoesNotComeBack() = runTest {
        val proxy = proxy(twoPhotosOfOneDog()).apply { consentToPets() }
        val service = service(proxy)
        assertEquals(2L, service.namePetGroup(listOf("/a.jpg", "/b.jpg"), "Rex").count())
        assertEquals(emptyList(), service.petGroupingCandidates(10).cards())
    }

    @Test
    fun aNoIsACannotLinkAndTheCardDoesNotComeBack() = runTest {
        val pets = twoPhotosOfOneDog()
        val proxy = proxy(pets).apply { consentToPets() }
        val service = service(proxy)

        assertEquals(1L, service.rejectPetGrouping(listOf("/a.jpg", "/b.jpg"), box + box).count())
        assertEquals(emptyList(), service.petGroupingCandidates(10).cards())
        // ⚠⚠ Held beside the pet templates, and never served as a pet's name.
        assertEquals(1, pets.rejections().size)
        val served = (service.petSuggestionRejections() as TResult.Success<TList<RejectedFace>>).value!!.toList()
        assertTrue(served.isEmpty(), "a cannot-link is not a \"not Mochi\"")
        // A repeated No folds.
        assertEquals(0L, service.rejectPetGrouping(listOf("/b.jpg", "/a.jpg"), box + box).count())
    }

    @Test
    fun aDeletedPhotographTakesItsNoWithIt() = runTest {
        val pets = twoPhotosOfOneDog()
        val proxy = proxy(pets).apply { consentToPets() }
        service(proxy).rejectPetGrouping(listOf("/a.jpg", "/b.jpg"), box + box)
        pets.forget(listOf("/b.jpg"))
        assertEquals(emptyList(), pets.rejections())
    }

    @Test
    fun theReservedKeyIsRefusedFromACaller() = runTest {
        val pets = twoPhotosOfOneDog()
        val proxy = proxy(pets).apply { consentToPets() }
        val forged = service(proxy).rejectPetSuggestion("\u0001same:/b.jpg#100,100,400,400", listOf("/a.jpg"), box)
        assertEquals(0L, forged.count())
        assertEquals(emptyList(), pets.rejections())
        // The candidates are still asked: no No was recorded.
        assertEquals(1, service(proxy).petGroupingCandidates(10).cards().size)
    }

    @Test
    fun aMalformedNoWritesNothingAndClaimsNothing() = runTest {
        val pets = twoPhotosOfOneDog()
        val service = service(proxy(pets))
        // ⚠ Before consent: none of these is a switch that is off.
        assertEquals(0L, service.rejectPetGrouping(listOf("/a.jpg"), box).count(), "half a pair")
        assertEquals(0L, service.rejectPetGrouping(listOf("/a.jpg", "/a.jpg"), box + box).count(), "a pair of one")
        assertEquals(0L, service.rejectPetGrouping(listOf("/a.jpg", "/b.jpg"), box).count(), "boxes short")
        assertEquals(FaceGroupsUnavailable.Reasons.NO_CONSENT, service.rejectPetGrouping(listOf("/a.jpg", "/b.jpg"), box + box).reason())
        assertEquals(emptyList(), pets.rejections())
    }
}
