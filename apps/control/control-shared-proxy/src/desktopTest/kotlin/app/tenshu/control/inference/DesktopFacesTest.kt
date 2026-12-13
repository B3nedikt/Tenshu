package app.tenshu.control.inference

import app.tenshu.control.di.desktopSupportedModelRuntimes
import org.tenshu.inference.proxy.onnx.AwtFaceImageDecoder
import org.tenshu.inference.proxy.onnx.FaceModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * ⚠⚠ People on desktop split on capability, not the OS (`photos-ai-windows.md` §3): Vision's pair where
 * Vision runs, unchanged; YuNet's everywhere else, a Mac without Vision included. Every desktop declares
 * exactly one face runtime, so it sees exactly one `auraface-v1-int8` entry.
 */
class DesktopFacesTest {

    private val nothingInstalled = org.tenshu.inference.proxy.catalog.InMemoryModelStore { "" }

    private val faceRuntimes = setOf(FaceModel.RUNTIME, FaceModel.COREML_VISION_RUNTIME, FaceModel.ONNX_VISION_RUNTIME, FaceModel.ONNX_YUNET_RUNTIME)

    @Test
    fun eachDesktopCapabilityDeclaresExactlyOneFaceRuntime_itsOwn() {
        for ((visionFaces, macOs) in listOf(true to true, false to true, false to false)) {
            val declared = desktopSupportedModelRuntimes(visionFaces, macOs)
            assertEquals(setOf(DesktopFaces.runtimeFor(visionFaces)), declared intersect faceRuntimes, "vision=$visionFaces mac=$macOs")
        }
        assertEquals(FaceModel.ONNX_VISION_RUNTIME, DesktopFaces.runtimeFor(visionFaces = true))
        assertEquals(FaceModel.ONNX_YUNET_RUNTIME, DesktopFaces.runtimeFor(visionFaces = false))
    }

    /**
     * ⚠⚠ The backend the proxy module builds ([DesktopFaces.backendFor], the module's own call) is the
     * pair whose runtime the host declares: off the Vision path, the YuNet backend under `onnx+yunet`.
     */
    @Test
    fun theBackendTheModuleBuildsIsThePairWhoseRuntimeIsDeclared() {
        val root = kotlin.io.path.createTempDirectory("faces").toFile()
        try {
            val backend = DesktopFaces.backendFor(visionFaces = false, store = nothingInstalled, contentRoot = root)
            val pair = DesktopFaces.pairFor(visionFaces = false)
            assertEquals(DesktopFaces.Pair.YUNET, pair)
            assertEquals(pair.backendId, backend.id)
            assertEquals("auraface-v1-int8@1/${FaceModel.ONNX_YUNET_PIPELINE_VERSION}", backend.provenance.asString())
            assertTrue(pair.runtime in desktopSupportedModelRuntimes(visionFaces = false, macOs = false))
            assertTrue(pair.runtime in desktopSupportedModelRuntimes(visionFaces = false, macOs = true))
        } finally {
            root.deleteRecursively()
        }
        assertEquals("vision-onnx-faces", DesktopFaces.pairFor(visionFaces = true).backendId)
        assertEquals(FaceModel.ONNX_VISION_RUNTIME, DesktopFaces.pairFor(visionFaces = true).runtime)
    }

    /** On this host, the module's pair and the declared runtime agree. */
    @Test
    fun onThisHostTheModulesBackendIsTheDeclaredPair() {
        val root = kotlin.io.path.createTempDirectory("faces").toFile()
        try {
            val backend = DesktopFaces.backendFor(MacFaces.runsHere, nothingInstalled, root)
            assertEquals(DesktopFaces.pairFor(MacFaces.runsHere).backendId, backend.id)
            assertTrue(DesktopFaces.pairFor(MacFaces.runsHere).runtime in desktopSupportedModelRuntimes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun offTheVisionPathFacesDecodeOverJavaxImageio() {
        assertIs<AwtFaceImageDecoder>(DesktopFaces.awtDecoder())
    }

    @Test
    fun thisHostAgreesWithItsCapability() {
        assertEquals(DesktopFaces.runtimeFor(MacFaces.runsHere), DesktopFaces.runtime)
        assertTrue(DesktopFaces.runtime in desktopSupportedModelRuntimes())
    }
}
