package app.tenshu.control.inference

import app.tenshu.control.di.desktopSupportedModelRuntimes
import org.tenshu.inference.proxy.catalog.SUPPORTED_RUNTIMES
import org.tenshu.inference.proxy.onnx.AwtFaceImageDecoder
import org.tenshu.inference.proxy.onnx.FaceModel
import org.tenshu.inference.proxy.onnx.PetEmbedderModel
import org.tenshu.inference.proxy.onnx.TextRecognitionModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/**
 * ⚠⚠ Pets on desktop split on capability, not the OS (`photos-ai-windows.md` A2): the Vision path where
 * Vision runs, unchanged; the `javax.imageio` path and `onnx+pets` everywhere else — a Mac without
 * Vision included, which before offered a Pets switch over nothing.
 */
class DesktopPetsTest {

    @Test
    fun whereVisionRunsPetsShareItsDecodeAndRuntime_unchanged() {
        assertSame(MacFaces.Decoder, DesktopPets.decoderFor(visionFaces = true))
        assertEquals(FaceModel.ONNX_VISION_RUNTIME, DesktopPets.runtimeFor(visionFaces = true))
        assertEquals(SUPPORTED_RUNTIMES + FaceModel.ONNX_VISION_RUNTIME, desktopSupportedModelRuntimes(visionFaces = true, macOs = true))
    }

    @Test
    fun aMacWithoutVisionRunsTheJavaxImageioPath() {
        assertIs<AwtFaceImageDecoder>(DesktopPets.decoderFor(visionFaces = false))
        assertEquals(PetEmbedderModel.RUNTIME, DesktopPets.runtimeFor(visionFaces = false))
        // The pet runtime and YuNet's, and still no text model: a Mac reads text with Vision or not at all.
        assertEquals(
            SUPPORTED_RUNTIMES + PetEmbedderModel.RUNTIME + FaceModel.ONNX_YUNET_RUNTIME,
            desktopSupportedModelRuntimes(visionFaces = false, macOs = true),
        )
    }

    @Test
    fun windowsAndLinuxDeclareTheTextModelThePetRuntimeAndYuNets() {
        assertEquals(
            SUPPORTED_RUNTIMES + TextRecognitionModel.RUNTIME + PetEmbedderModel.RUNTIME + FaceModel.ONNX_YUNET_RUNTIME,
            desktopSupportedModelRuntimes(visionFaces = false, macOs = false),
        )
    }

    @Test
    fun thisHostAgreesWithItsCapability() {
        assertEquals(DesktopPets.runtimeFor(MacFaces.runsHere), DesktopPets.runtime)
        assertEquals(true, DesktopPets.runtime in desktopSupportedModelRuntimes())
    }
}
