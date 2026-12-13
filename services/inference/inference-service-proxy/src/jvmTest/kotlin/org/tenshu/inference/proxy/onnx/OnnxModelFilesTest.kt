package org.tenshu.inference.proxy.onnx

import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.inference.proxy.catalog.DefaultModelStore
import org.tenshu.inference.proxy.catalog.InstalledArtifactData
import org.tenshu.inference.proxy.catalog.InstalledModelData
import org.tenshu.inference.proxy.catalog.ModelArtifactRole
import org.tenshu.inference.proxy.catalog.ModelEntryData
import org.tenshu.inference.proxy.catalog.ModelStore
import org.tenshu.inference.proxy.catalog.ModelStoreOwnership
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Which copy of the weights a wired device loads (§22.4).
 *
 * ⚠ Over a real temp directory rather than a fake filesystem: the whole question is what `isFile`
 * says, and a fake that answers it from a map would be testing the map.
 */
class OnnxModelFilesTest {

    private val root: File = Files.createTempDirectory("onnx-model-files").toFile()
    private val modelId = VisionModel.PinnedSigLip.modelId

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    /**
     * A store whose index names [at] (relative to [root]) for the vision role, and nothing else.
     *
     * ⚠ Hand-rolled rather than [InMemoryModelStore]: that one always reports `memory://` paths,
     * which is right for it and useless here — the question is what happens when the index names a
     * real file on disk.
     */
    private fun storeHolding(at: String?): ModelStore = object : ModelStore {
        override fun pathOf(modelId: String, role: String): String? =
            at.takeIf { modelId == this@OnnxModelFilesTest.modelId && role == ModelArtifactRole.VISION }

        override fun installed(): List<InstalledModelData> = emptyList()
        override fun add(entry: ModelEntryData, bytes: Map<String, ByteArray>) = null
        override fun remove(modelId: String) = Unit
        override fun beginStaging(modelId: String, role: String, expectedSha256: String) = 0L
        override fun readStaged(modelId: String, role: String, offset: Long, length: Int) = null
        override fun writeStaged(modelId: String, role: String, offset: Long, bytes: ByteArray) = Unit
        override fun commitStaged(entry: ModelEntryData, stagedBytes: Map<String, Long>) =
            error("not used")
        override fun abortStaging(modelId: String, role: String) = Unit
    }

    private fun write(relative: String): File {
        val file = File(root, relative)
        file.parentFile.mkdirs()
        file.writeBytes(byteArrayOf(1, 2, 3))
        return file
    }

    private fun sideLoaded(): File = write("${OnnxModelFiles.DIRECTORY}/${OnnxModelFiles.fileName()}")

    @Test
    fun withAnEmptyStoreTheSideLoadedFileIsUsed() {
        val expected = sideLoaded()

        val locate = OnnxModelFiles.storeLocator(storeHolding(null), root, ModelArtifactRole.VISION)

        assertEquals(expected.absolutePath, locate())
    }

    /**
     * ⚠⚠ The precedence that matters. A side-loaded file is unverified — nothing checked its digest
     * and nothing ties it to its siblings — so it must never shadow a checkpoint the store vouches
     * for. Both exist here, and the store's copy is the one that must win.
     */
    @Test
    fun anInstalledCheckpointWinsOverASideLoadedFileOfTheSameName() {
        sideLoaded()
        val installed = write("inference/models/$modelId.vision.model")

        val locate = OnnxModelFiles.storeLocator(
            storeHolding("inference/models/$modelId.vision.model"),
            root,
            ModelArtifactRole.VISION,
        )

        assertEquals(installed.absolutePath, locate())
    }

    /**
     * ⚠ An index record whose bytes were deleted from under it must fall through rather than name a
     * file that is not there — the backend would otherwise fail to open a path we handed it.
     */
    @Test
    fun anIndexRecordWithNoBytesFallsBackToTheSideLoadedFile() {
        val expected = sideLoaded()

        val locate = OnnxModelFiles.storeLocator(
            storeHolding("inference/models/$modelId.vision.model"), // never written
            root,
            ModelArtifactRole.VISION,
        )

        assertEquals(expected.absolutePath, locate())
    }

    /**
     * A real store over an index it cannot read: JSON that is not this build's record, which is
     * the form of it Android and desktop can meet.
     */
    private fun storeWithAnIndexItCannotRead(): ModelStore {
        val delegate = InMemorySecureStorageDelegate()
        delegate.storeString("inference.models.index", """{"models":[]}""")
        return DefaultModelStore(
            delegate,
            InMemoryFileDatabase(),
            modelsDir = "inference/models",
            digestOf = { it.size.toString() },
            ownership = ModelStoreOwnership.SoleProcess,
        )
    }

    /**
     * ⚠⚠ Not the side-load path: that is for a device whose store holds no verified checkpoint,
     * and an index that cannot be read does not say so. Nothing is claimed, and nothing throws
     * out of a `supports` call.
     */
    @Test
    fun anIndexThatCannotBeReadClaimsNothingAndDoesNotFallBackToTheSideLoadedFile() {
        sideLoaded()

        val locate = OnnxModelFiles.storeLocator(storeWithAnIndexItCannotRead(), root, ModelArtifactRole.VISION)

        assertNull(locate())
    }

    @Test
    fun anIndexThatCannotBeReadClaimsNoFaceModelEither() {
        write("${OnnxModelFiles.DIRECTORY}/${OnnxModelFiles.faceFileName(face, ModelArtifactRole.FACE_DETECTOR)}")

        val locate = OnnxModelFiles.faceStoreLocator(
            storeWithAnIndexItCannotRead(), root, ModelArtifactRole.FACE_DETECTOR, face,
        )

        assertNull(locate())
    }

    @Test
    fun withNeitherCopyNothingIsClaimed() {
        val locate = OnnxModelFiles.storeLocator(storeHolding(null), root, ModelArtifactRole.VISION)

        assertNull(locate())
    }

    /** ⚠ Each role resolves its own file — the text tower must not answer for the vision one. */
    @Test
    fun eachRoleFallsBackToItsOwnSideLoadedName() {
        val text = write("${OnnxModelFiles.DIRECTORY}/${OnnxModelFiles.textFileName()}")
        val vocab = write("${OnnxModelFiles.DIRECTORY}/${OnnxModelFiles.vocabularyFileName()}")
        val store = storeHolding(null)

        assertEquals(
            text.absolutePath,
            OnnxModelFiles.storeLocator(store, root, ModelArtifactRole.TEXT)(),
        )
        assertEquals(
            vocab.absolutePath,
            OnnxModelFiles.storeLocator(store, root, ModelArtifactRole.VOCABULARY)(),
        )
        // ⚠ The vision tower was never written, and neither of the two above may stand in for it.
        assertNull(OnnxModelFiles.storeLocator(store, root, ModelArtifactRole.VISION)())
    }

    /**
     * ⚠ Resolved per call, not captured once: a model pushed or downloaded after the proxy started
     * must be picked up without a restart, and one deleted must stop being claimed.
     */
    @Test
    fun theLocatorReflectsAFileThatAppearsAfterItWasBuilt() {
        val locate = OnnxModelFiles.storeLocator(storeHolding(null), root, ModelArtifactRole.VISION)
        assertNull(locate())

        val arrived = sideLoaded()

        assertEquals(arrived.absolutePath, locate())
    }

    // ---- the face pair --------------------------------------------------------------------------

    private val face = FaceModel.PinnedAuraFace

    /** A store whose index holds the face pair at [version], its embedder at [embedderAt]. */
    private fun faceStore(version: Int, embedderAt: String): ModelStore {
        val record = InstalledModelData(
            modelId = face.modelId,
            modelVersion = version,
            artifacts = listOf(InstalledArtifactData(ModelArtifactRole.FACE_EMBEDDER, embedderAt, 3, "00")),
            labelSetVersion = 0,
            licence = "Apache-2.0",
        )
        val base = storeHolding(null)
        return object : ModelStore by base {
            override fun installed(): List<InstalledModelData> = listOf(record)
            override fun pathOf(modelId: String, role: String): String? =
                record.pathOf(role).takeIf { modelId == face.modelId }
        }
    }

    @Test
    fun theInstalledFaceEmbedderIsLocatedWhenItsVersionIsThePinnedOne() {
        val installed = write("inference/models/${face.modelId}.faceEmbedder.model")

        val locate = OnnxModelFiles.faceStoreLocator(
            faceStore(face.modelVersion, "inference/models/${face.modelId}.faceEmbedder.model"),
            root, ModelArtifactRole.FACE_EMBEDDER, face,
        )

        assertEquals(installed.absolutePath, locate())
    }

    /**
     * ⚠⚠ An installed version this build did not pin is REFUSED — loading it under the pinned
     * stamp would mix two embedding spaces in one template store. ⚠ Refused outright, not sent to
     * the side-load path: the store's record is the truth about what this device holds under that
     * id.
     */
    @Test
    fun anInstalledFaceModelOfAnotherVersionIsRefused() {
        write("inference/models/${face.modelId}.faceEmbedder.model")
        write("${OnnxModelFiles.DIRECTORY}/${OnnxModelFiles.faceFileName(face, ModelArtifactRole.FACE_EMBEDDER)}")

        val locate = OnnxModelFiles.faceStoreLocator(
            faceStore(face.modelVersion + 1, "inference/models/${face.modelId}.faceEmbedder.model"),
            root, ModelArtifactRole.FACE_EMBEDDER, face,
        )

        assertNull(locate())
    }

    @Test
    fun withNoInstalledFaceModelTheSideLoadedPairIsUsed() {
        val detector = write(
            "${OnnxModelFiles.DIRECTORY}/${OnnxModelFiles.faceFileName(face, ModelArtifactRole.FACE_DETECTOR)}",
        )

        val locate = OnnxModelFiles.faceStoreLocator(storeHolding(null), root, ModelArtifactRole.FACE_DETECTOR, face)

        assertEquals(detector.absolutePath, locate())
    }

    /**
     * ⚠⚠ A file whose size is not the record's — truncated or replaced under it — is refused,
     * never loaded under the record's stamp.
     */
    @Test
    fun aFaceFileWhoseSizeIsNotTheRecordsIsRefused() {
        val file = write("inference/models/${face.modelId}.faceEmbedder.model")
        file.writeBytes(ByteArray(7)) // the record says 3

        val locate = OnnxModelFiles.faceStoreLocator(
            faceStore(face.modelVersion, "inference/models/${face.modelId}.faceEmbedder.model"),
            root, ModelArtifactRole.FACE_EMBEDDER, face,
        )

        assertNull(locate())
    }

    // ---- the animal detector (pets PT-2c) -------------------------------------------------------

    /** A descriptor whose size is [write]'s three bytes, so the size check can be exercised. */
    private val animals = AnimalDetectorModel("rfdetr-test", 1, sha256 = "00", byteSize = 3, minConfidence = 0.3f)

    private fun animalStore(version: Int, at: String?): ModelStore {
        val record = InstalledModelData(
            modelId = animals.modelId,
            modelVersion = version,
            artifacts = listOfNotNull(at?.let { InstalledArtifactData(ModelArtifactRole.ANIMAL_DETECTOR, it, 3, "00") }),
            labelSetVersion = 0,
            licence = "Apache-2.0",
        )
        val base = storeHolding(null)
        return object : ModelStore by base {
            override fun installed(): List<InstalledModelData> = listOf(record)
        }
    }

    @Test
    fun theInstalledAnimalDetectorIsLocated() {
        val installed = write("inference/models/${animals.modelId}.animalDetector.model")
        val locate = OnnxModelFiles.animalDetectorStoreLocator(animalStore(1, "inference/models/${animals.modelId}.animalDetector.model"), root, animals)
        assertEquals(installed.absolutePath, locate())
    }

    /** ⚠⚠ Another installed version is refused, never answered by the side-load: the stamp names the detector. */
    @Test
    fun anotherInstalledAnimalDetectorVersionIsRefusedEvenWithASideLoad() {
        write("${OnnxModelFiles.DIRECTORY}/${OnnxModelFiles.animalDetectorFileName(animals)}")
        val locate = OnnxModelFiles.animalDetectorStoreLocator(animalStore(2, "inference/models/x.model"), root, animals)
        assertNull(locate())
    }

    @Test
    fun withNothingInstalledTheSideLoadAnswersAndAWrongSizeDoesNot() {
        val side = write("${OnnxModelFiles.DIRECTORY}/${OnnxModelFiles.animalDetectorFileName(animals)}")
        val locate = OnnxModelFiles.animalDetectorStoreLocator(storeHolding(null), root, animals)
        assertEquals(side.absolutePath, locate())
        side.writeBytes(byteArrayOf(1, 2, 3, 4))
        assertNull(locate(), "a file of another size is another detector")
    }

    @Test
    fun anUnreadableIndexLocatesNoAnimalDetector() {
        write("${OnnxModelFiles.DIRECTORY}/${OnnxModelFiles.animalDetectorFileName(animals)}")
        assertNull(OnnxModelFiles.animalDetectorStoreLocator(storeWithAnIndexItCannotRead(), root, animals)())
    }

    // ---- the YuNet face detector (`photos-ai-windows.md` §3) -----------------------------------

    /** A descriptor whose size is [write]'s three bytes, so the size check can be exercised. */
    private val yunet = YuNetModel("yunet-test", 1, "yunet-test.onnx", sha256 = "00", byteSize = 3)

    /** The Mac's embedder-only face record (`onnx+vision`): what a Mac that loses Vision already holds. */
    private val macEmbedder = InstalledModelData(
        modelId = FaceModel.AuraFaceOnnxYuNet.modelId,
        modelVersion = FaceModel.AuraFaceOnnxYuNet.modelVersion,
        artifacts = listOf(InstalledArtifactData(ModelArtifactRole.FACE_EMBEDDER, "inference/models/embedder.model", 3, "00")),
        labelSetVersion = 0,
        licence = "Apache-2.0",
    )

    private fun yunetStore(version: Int, at: String?, size: Long = 3, alsoHeld: List<InstalledModelData> = emptyList()): ModelStore {
        val record = InstalledModelData(
            modelId = yunet.modelId,
            modelVersion = version,
            artifacts = listOfNotNull(at?.let { InstalledArtifactData(ModelArtifactRole.FACE_DETECTOR, it, size, "00") }),
            labelSetVersion = 0,
            licence = "MIT",
        )
        val base = storeHolding(null)
        return object : ModelStore by base {
            override fun installed(): List<InstalledModelData> = alsoHeld + record
        }
    }

    @Test
    fun theYuNetSideLoadIsNamedAfterItsOwnEntry() {
        assertEquals("yunet-2023mar.onnx", OnnxModelFiles.yunetDetectorFileName())
        assertEquals("auraface-v1-int8.detector.task", OnnxModelFiles.faceFileName(FaceModel.AuraFaceOnnxYuNet, ModelArtifactRole.FACE_DETECTOR))
    }

    @Test
    fun theInstalledYuNetDetectorIsLocated() {
        val installed = write("inference/models/${yunet.modelId}.faceDetector.model")
        val locate = OnnxModelFiles.yunetDetectorStoreLocator(yunetStore(1, "inference/models/${yunet.modelId}.faceDetector.model"), root, yunet)
        assertEquals(installed.absolutePath, locate())
        installed.writeBytes(byteArrayOf(1, 2, 3, 4))
        assertNull(locate(), "an installed file of another size is another detector, never the side-load")
    }

    /**
     * ⚠⚠ The detector is its own entry, so the AuraFace record a Mac kept from `onnx+vision` neither hides
     * it nor stands in for it: with both installed it is found, and with the embedder alone it is not.
     */
    @Test
    fun theMacsEmbedderRecordIsNotTheDetector() {
        val installed = write("inference/models/${yunet.modelId}.faceDetector.model")
        val both = yunetStore(1, "inference/models/${yunet.modelId}.faceDetector.model", alsoHeld = listOf(macEmbedder))
        assertEquals(installed.absolutePath, OnnxModelFiles.yunetDetectorStoreLocator(both, root, yunet)())
        val embedderOnly = object : ModelStore by storeHolding(null) {
            override fun installed(): List<InstalledModelData> = listOf(macEmbedder)
        }
        assertNull(OnnxModelFiles.yunetDetectorStoreLocator(embedderOnly, root, yunet)())
    }

    /**
     * ⚠ The installed file is sized against its record, which the installer verified against the signed
     * catalog, not against the pin: a re-published file of another size is still the installed detector.
     */
    @Test
    fun theInstalledYuNetDetectorIsSizedAgainstItsRecord() {
        val at = "inference/models/${yunet.modelId}.faceDetector.model"
        val installed = write(at)
        installed.writeBytes(byteArrayOf(1, 2, 3, 4))
        val locate = OnnxModelFiles.yunetDetectorStoreLocator(yunetStore(1, at, size = 4), root, yunet)
        assertEquals(installed.absolutePath, locate(), "the record's 4 bytes, not the pin's 3")
        installed.writeBytes(byteArrayOf(1, 2, 3))
        assertNull(locate(), "truncated under its record")
    }

    @Test
    fun anotherInstalledVersionLocatesNoYuNetEvenWithASideLoad() {
        write("${OnnxModelFiles.DIRECTORY}/${OnnxModelFiles.yunetDetectorFileName(yunet)}")
        assertNull(OnnxModelFiles.yunetDetectorStoreLocator(yunetStore(2, "inference/models/x.model"), root, yunet)())
    }

    @Test
    fun withNothingInstalledTheYuNetSideLoadAnswersAtItsSizeOnly() {
        val side = write("${OnnxModelFiles.DIRECTORY}/${OnnxModelFiles.yunetDetectorFileName(yunet)}")
        val locate = OnnxModelFiles.yunetDetectorStoreLocator(storeHolding(null), root, yunet)
        assertEquals(side.absolutePath, locate())
        side.writeBytes(byteArrayOf(1, 2, 3, 4))
        assertNull(locate(), "a file of another size is another detector")
    }

    @Test
    fun anUnreadableIndexLocatesNoYuNetDetector() {
        write("${OnnxModelFiles.DIRECTORY}/${OnnxModelFiles.yunetDetectorFileName(yunet)}")
        assertNull(OnnxModelFiles.yunetDetectorStoreLocator(storeWithAnIndexItCannotRead(), root, yunet)())
    }

    // ---- the text-recognition engine (`drive-content-search.md` CS-5c) --------------------------

    /** Every artifact [write]'s three bytes, so the size check can be exercised. */
    private fun textArtifact(role: String, name: String) = TextRecognitionModel.Artifact(role, name, sha256 = "00", byteSize = 3)

    private val text = TextRecognitionModel(
        modelId = "ocr-test",
        modelVersion = 1,
        detector = textArtifact(ModelArtifactRole.TEXT_DETECTOR, "ocr-test.detector.onnx"),
        recogniser = textArtifact(ModelArtifactRole.TEXT_RECOGNISER, "ocr-test.recogniser.onnx"),
        dictionary = textArtifact(ModelArtifactRole.TEXT_DICTIONARY, "ocr-test.dictionary.txt"),
    )

    /** §26.11: the next version, the same three files and the line orientation classifier. */
    private val oriented = TextRecognitionModel(
        modelId = text.modelId,
        modelVersion = 2,
        detector = text.detector,
        recogniser = text.recogniser,
        dictionary = text.dictionary,
        orientation = textArtifact(ModelArtifactRole.TEXT_ORIENTATION, "ocr-test.orientation.onnx"),
    )

    private val versions = listOf(oriented, text)

    private fun textStore(version: Int, roles: List<String>): ModelStore {
        val record = InstalledModelData(
            modelId = text.modelId,
            modelVersion = version,
            artifacts = roles.map { InstalledArtifactData(it, "inference/models/${text.modelId}.$it.model", 3, "00") },
            labelSetVersion = 0,
            licence = "Apache-2.0",
        )
        val base = storeHolding(null)
        return object : ModelStore by base {
            override fun installed(): List<InstalledModelData> = listOf(record)
        }
    }

    private val allTextRoles = text.artifacts.map { it.role }
    private val allOrientedRoles = oriented.artifacts.map { it.role }

    private fun installTextFiles(roles: List<String> = allTextRoles) = roles.map { write("inference/models/${text.modelId}.$it.model") }

    private fun sideLoadTextFiles(model: TextRecognitionModel = text) = model.artifacts.map { write("${OnnxModelFiles.DIRECTORY}/${it.sideLoadName}") }

    private fun located(files: List<File>, model: TextRecognitionModel = text) =
        TextRecognitionFiles(files[0].absolutePath, files[1].absolutePath, files[2].absolutePath, files.getOrNull(3)?.absolutePath, model)

    @Test
    fun theInstalledTextEngineIsLocated_allThreeFiles() {
        val files = installTextFiles()
        sideLoadTextFiles()

        val located = OnnxModelFiles.textRecognitionLocator(textStore(1, allTextRoles), root, listOf(text))()

        assertEquals(located(files), located)
    }

    /**
     * ⚠⚠ All three from one source: an install missing its dictionary is answered by the side-load
     * set whole, never by a verified detector beside a side-loaded dictionary.
     */
    @Test
    fun anInstallMissingAFileIsAnsweredByTheWholeSideLoad_neverAMix() {
        installTextFiles(allTextRoles.dropLast(1))
        val side = sideLoadTextFiles()

        val located = OnnxModelFiles.textRecognitionLocator(textStore(1, allTextRoles.dropLast(1)), root, listOf(text))()

        assertEquals(located(side), located)
    }

    /** ⚠⚠ Another installed version is refused, never answered by the side-load: the stamp names the revision. */
    @Test
    fun anotherInstalledTextEngineVersionIsRefusedEvenWithASideLoad() {
        installTextFiles()
        sideLoadTextFiles()
        assertNull(OnnxModelFiles.textRecognitionLocator(textStore(2, allTextRoles), root, listOf(text))())
        assertNull(OnnxModelFiles.textRecognitionLocator(textStore(3, allOrientedRoles), root, versions)(), "a version this build does not read")
    }

    @Test
    fun aSideLoadIsUsedWholeAndOnlyAtTheDescribedSizes() {
        val locate = OnnxModelFiles.textRecognitionLocator(storeHolding(null), root, listOf(text))
        assertNull(locate(), "nothing there")
        val side = sideLoadTextFiles()
        assertEquals(side[2].absolutePath, locate()?.dictionary)
        side[2].writeBytes(byteArrayOf(1, 2, 3, 4))
        assertNull(locate(), "a dictionary of another size is another engine's")
    }

    @Test
    fun anUnreadableIndexLocatesNoTextEngine() {
        sideLoadTextFiles()
        assertNull(OnnxModelFiles.textRecognitionLocator(storeWithAnIndexItCannotRead(), root, listOf(text))())
    }

    /** §26.11: version 2 installed is its four files, and names version 2, whose revision the readings carry. */
    @Test
    fun theInstalledOrientedVersionIsLocated_withItsClassifier() {
        val files = installTextFiles(allOrientedRoles)

        val located = OnnxModelFiles.textRecognitionLocator(textStore(2, allOrientedRoles), root, versions)()

        assertEquals(located(files, oriented), located)
        assertEquals("ocr-test-2", located?.model?.revision)
    }

    /**
     * ⚠⚠ Version 1 installed still reads, as before the classifier: a device that has not taken the
     * update, or a catalog not yet re-signed, loses nothing.
     */
    @Test
    fun theFirstVersionInstalled_stillReads_withNoClassifier() {
        val files = installTextFiles()

        val located = OnnxModelFiles.textRecognitionLocator(textStore(1, allTextRoles), root, versions)()

        assertEquals(located(files, text), located)
        assertNull(located?.orientation)
    }

    /** ⚠⚠ Version 2 installed without its classifier is not version 2: the whole side-load, or nothing. */
    @Test
    fun anOrientedInstallMissingItsClassifier_isNeverReadAsVersion2() {
        installTextFiles(allTextRoles)

        assertNull(OnnxModelFiles.textRecognitionLocator(textStore(2, allTextRoles), root, versions)(), "no side-load")
        val side = sideLoadTextFiles()
        assertEquals(located(side, text), OnnxModelFiles.textRecognitionLocator(textStore(2, allTextRoles), root, versions)())
    }

    /** A side-load is the newest version whose files are all there: three files are 1, four are 2. */
    @Test
    fun aSideLoadIsTheNewestCompleteVersion() {
        val locate = OnnxModelFiles.textRecognitionLocator(storeHolding(null), root, versions)
        val three = sideLoadTextFiles()
        assertEquals(located(three, text), locate())
        val four = sideLoadTextFiles(oriented)
        assertEquals(located(four, oriented), locate())
        four[3].writeBytes(byteArrayOf(1, 2, 3, 4))
        assertEquals(located(three, text), locate(), "a classifier of another size is not version 2's")
    }
}

