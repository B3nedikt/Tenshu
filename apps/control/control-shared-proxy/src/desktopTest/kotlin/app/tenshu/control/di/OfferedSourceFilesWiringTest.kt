package app.tenshu.control.di

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Source-text audit over the desktop `PlatformProxyModule`: **the desktop's upload by name is
 * wired, and wired as an upload** (`file-streaming-upload.md` D5).
 *
 * ⚠⚠ `jvmFileServiceProxyImplementationFactory`'s arguments for it all default to `null`. Without
 * `offeredSourceFiles` the two ops do not exist and the Finder bridge is refused; without the
 * others they exist and upload with no sync emit, no quota and another thumbnail path, which
 * reads as a file that never reaches the other devices. Neither fails to compile or to start.
 */
class OfferedSourceFilesWiringTest {

    @Test
    fun `desktop hands the offered files and the upload's own collaborators to its file factory`() {
        val module = File("src/desktopMain/kotlin/app/tenshu/control/di/PlatformProxyModule.kt")
        assertTrue(module.isFile, "the desktop PlatformProxyModule moved; this test is no longer guarding.")
        val text = module.readText()
        val start = text.indexOf("?: jvmFileServiceProxyImplementationFactory(")
        assertTrue(start >= 0, "no jvmFileServiceProxyImplementationFactory( link in the desktop factory chain; the scan is stale.")
        val rest = text.substring(start + 3)
        val arguments = rest.substring(0, CHAIN_LINK.find(rest)?.range?.first ?: rest.length)

        val missing = ARGUMENTS.filterNot { it in arguments }
        assertTrue(missing.isEmpty(), "the desktop's file factory is invoked without $missing")
        assertTrue(
            "single { org.tenshu.core.common.storage.AppUploadStaging.shared() }" in text &&
                "single { org.tenshu.file.proxy.OfferedSourceFiles(staged = get<org.tenshu.core.common.storage.AppUploadStaging>()) }" in text,
            "no single OfferedSourceFiles over the shared app staging in the desktop module: the bridge and the op " +
                "would not share one, or Drive's staged uploads would resolve to nothing.",
        )
        // The ops' client half throws with none bound, before the op is sent.
        assertTrue(
            "single<org.tenshu.core.FileUploader>" in text,
            "no FileUploader in the desktop module: Control's own client cannot call the upload-by-name ops.",
        )
    }

    private companion object {
        val ARGUMENTS = listOf(
            "offeredSourceFiles =",
            "syncBlockEmitterHolder =",
            "deviceId =",
            "storageCapacityHolder =",
            "motionThumbnailRenderer =",
            "thumbnailLadderRenderer =",
        )
        val CHAIN_LINK = Regex("""\n\s*\?:\s""")
    }
}
