package app.tenshu.drive.integration.utils

import org.tenshu.core.TResult
import org.tenshu.core.common.TenshuClient
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.ModelProvenance
import org.tenshu.inference.proxy.ImageEmbedding
import org.tenshu.inference.proxy.ImageTag
import org.tenshu.inference.proxy.InferenceBackend
import org.tenshu.inference.proxy.ScoreCalibration
import org.tenshu.inference.proxy.TextRegion
import org.tenshu.preference.client.preferenceService
import org.tenshu.preference.client.set
import org.tenshu.preference.client.setForDevice
import kotlin.test.assertIs

/** The vector every query embeds to under [ScriptedPictureBackend]. */
val SCRIPTED_QUERY_VECTOR: FloatArray get() = floatArrayOf(1f, 0f, 0f)

/**
 * A search backend whose query vector is fixed ([SCRIPTED_QUERY_VECTOR]), so a test chooses the
 * ranking by choosing each picture's vector.
 *
 * ⚠ Scripted rather than `FakeInferenceBackend`, whose vectors all lie in the positive orthant and
 * so can never produce a poor match (`SemanticRelevanceFloorTest`).
 */
class ScriptedPictureBackend : InferenceBackend {
    override val id: String get() = "scripted"
    override fun supports(capability: InferenceCapability) = capability == InferenceCapability.SEMANTIC_IMAGE_SEARCH
    override suspend fun embedImage(bytes: ByteArray): ImageEmbedding? = null
    override suspend fun embedText(text: String) = ImageEmbedding(SCRIPTED_QUERY_VECTOR, ModelProvenance.Fake)
    override suspend fun tagImage(bytes: ByteArray, vocabulary: List<String>): List<ImageTag> = emptyList()
    override suspend fun recognizeText(bytes: ByteArray): List<TextRegion> = emptyList()

    // p = 0.5 at cos ≈ 0.11: an orthogonal picture is far below the floor, a near one clears it.
    override fun scoreCalibration() = ScoreCalibration(scale = 100f, bias = -11f)
}

/** Both of picture search's switches, as Settings → Models writes them, for the harness's device. */
suspend fun TenshuClient.switchPictureSearchOn() {
    val search = InferenceCapability.SEMANTIC_IMAGE_SEARCH
    assertIs<TResult.Success<*>>(preferenceService.set(search.realmConsent, true))
    assertIs<TResult.Success<*>>(preferenceService.setForDevice(search.deviceConsent, true, INTEGRATION_DEVICE_ID))
}
