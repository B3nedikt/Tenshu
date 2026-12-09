package app.tenshu.takeout

import org.tenshu.zip.ByteArrayZipSource
import org.tenshu.zip.ZipArchive
import org.tenshu.zip.jvmInflate
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry as JvmZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals

/** The router over an archive `java.util.zip` wrote, read back through the real reader. */
class RealExportLayoutTest {

    private fun realZip(entries: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(JvmZipEntry(name))
                zip.write(content.encodeToByteArray())
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun theRouterClassifiesARealExportsLayout() {
        val bytes = realZip(
            mapOf(
                "Takeout/Standortverlauf/2023_JANUAR.json" to "{\"timelineObjects\":[]}",
                "Takeout/Google Fotos/IMG_1.jpg" to "ÿØ not really a jpeg",
                "Takeout/Google Fotos/IMG_1.jpg.json" to "{\"photoTakenTime\":{}}",
                "Takeout/Chrome/Verlauf.json" to "{\"Browser History\":[]}",
            ),
        )
        val archive = ZipArchive.open(ByteArrayZipSource(bytes), jvmInflate)!!

        val scan = TakeoutRouter.classify(archive.entries) { entry ->
            // ⚠ The sniff reads a *prefix*, not the entry: an export's JSONs run to tens of MB.
            archive.read(entry)?.copyOf(minOf(512, entry.uncompressedSize.toInt()))
        }

        assertEquals(3, scan.understood)
        assertEquals(listOf("Takeout/Chrome/Verlauf.json"), scan.unmatched)
        assertEquals(
            listOf("Takeout/Standortverlauf/2023_JANUAR.json"),
            scan.of(TakeoutEntryKind.TIMELINE).map { it.name },
        )
    }
}
