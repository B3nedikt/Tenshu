package org.tenshu.inference.proxy.catalog

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.proxy.onnx.FaceModel
import org.tenshu.inference.proxy.onnx.TextRecognitionModel
import org.tenshu.models.ModelCatalogBuilder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * CS-5c (`drive-content-search.md` §26): the manifest's text engine IS one of the versions this
 * build reads with ([TextRecognitionModel.PpOcrV5MobileLatinVersions]), and only a device with no OS
 * engine sees it. ⚠ Version 1 until the maintainer re-signs the catalog with version 2 (§26.11);
 * this test holds either to its descriptor.
 *
 * ⚠⚠ The failure this exists for is silent: an id, version, role or size that drifts from the
 * descriptor downloads fine, and `textRecognitionLocator`, keyed by the descriptor, never finds it,
 * so a model the Models screen shows as installed reads no scan.
 */
class TextRecognitionCatalogEntryTest {

    private val versions = TextRecognitionModel.PpOcrV5MobileLatinVersions
    private val model = versions.first()
    private val manifestText = File(repoRoot(), "deploy/models/models.json").readText()
    private val manifest = ModelCatalogBuilder.parseManifest(manifestText)

    @Test
    fun theEntryIsTheDescriptorsEngine() {
        val entry = manifest.models.single { it.id == model.modelId }
        val model = versions.singleOrNull { it.modelVersion == entry.version }
            ?: throw AssertionError("version ${entry.version} is not one this build reads: ${versions.map { it.modelVersion }}")
        assertEquals(TextRecognitionModel.RUNTIME, entry.runtime)
        assertEquals(listOf(InferenceCapability.TEXT_IN_IMAGES.id), entry.capabilities)
        assertEquals("Apache-2.0", entry.licence)
        assertEquals(model.artifacts.map { it.role }, entry.artifacts.map { it.role })
        for ((artifact, listed) in model.artifacts.zip(entry.artifacts)) {
            assertEquals(artifact.sha256, listed.sha256, artifact.role)
            assertEquals(artifact.byteSize, listed.byteSize, artifact.role)
            assertTrue(listed.path.startsWith("${model.modelId}/${model.modelVersion}/"), listed.path)
        }
    }

    /**
     * ⚠⚠ Windows, Linux and Android: a Mac and an iPhone read with Vision (CS5-D23) and must not be
     * offered a download they would never use. Plain `onnx` would offer it to a Mac.
     */
    @Test
    fun onlyADeviceWithNoOsEngineSeesIt() {
        val listed = parseModelCatalog(asSigned(manifestText)).models
        fun seen(runtimes: Set<String>) = usableModels(listed, supportedRuntimes = runtimes).count { it.modelId == model.modelId }
        assertEquals(1, seen(SUPPORTED_RUNTIMES + TextRecognitionModel.RUNTIME), "Windows / Linux")
        assertEquals(0, seen(SUPPORTED_RUNTIMES + FaceModel.ONNX_VISION_RUNTIME), "macOS")
        assertEquals(1, seen(SUPPORTED_RUNTIMES + FaceModel.RUNTIME + TextRecognitionModel.RUNTIME), "Android")
        assertEquals(0, seen(setOf("coreml", FaceModel.COREML_VISION_RUNTIME)), "iOS")
    }

    /**
     * §26.11: version 2 is version 1's three files, byte for byte, and the classifier. ⚠ A changed
     * file under the same role would be another engine reading under version 2's revision.
     */
    @Test
    fun theOrientedVersionAddsOnlyTheClassifier() {
        val (oriented, first) = versions
        assertEquals(listOf(2, 1), versions.map { it.modelVersion }, "newest first")
        assertEquals(first.artifacts.map { Triple(it.role, it.sha256, it.byteSize) }, oriented.artifacts.dropLast(1).map { Triple(it.role, it.sha256, it.byteSize) })
        assertEquals(ModelArtifactRole.TEXT_ORIENTATION, oriented.orientation?.role)
        assertEquals(null, first.orientation)
    }

    @Test
    fun theSignersOwnChecksAcceptTheManifest() {
        ModelCatalogBuilder.checkManifest(manifest)
    }

    /** `AnimalDetectorCatalogEntryTest`'s placeholder digests: the client drops an artifact without one. */
    private fun asSigned(manifest: String): String {
        val doc = Json.parseToJsonElement(manifest).jsonObject
        val models = doc.getValue("models").jsonArray.map { entry ->
            val artifacts = entry.jsonObject.getValue("artifacts").jsonArray.map { artifact ->
                JsonObject(artifact.jsonObject + ("sha256" to JsonPrimitive("00")))
            }
            JsonObject(entry.jsonObject + ("artifacts" to JsonArray(artifacts)))
        }
        return JsonObject(doc + ("models" to JsonArray(models))).toString()
    }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile
        return checkNotNull(dir) { "no settings.gradle.kts above ${System.getProperty("user.dir")}" }
    }
}
