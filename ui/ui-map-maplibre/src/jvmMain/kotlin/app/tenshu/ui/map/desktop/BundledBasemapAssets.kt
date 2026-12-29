package app.tenshu.ui.map.desktop

import app.tenshu.basemap.BasemapBounds
import app.tenshu.basemap.basemapBoundsFromPmtilesHeader
import java.io.File
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The demo archive and glyph atlas, copied out of the jar because MapLibre reads `file://` paths.
 * The source of truth stays `ui/ui-map/src/androidMain/assets`, staged into this jar at build time.
 */
internal class BundledBasemapAssets(private val root: File) {

    val archive: File get() = File(root, ARCHIVE)
    val glyphs: File get() = File(root, "glyphs")

    @Volatile
    private var ensured = false

    /**
     * ⚠⚠ Safe to race: a screen can open two maps at once, and every map app shares this directory.
     * Each writer uses its own temp file and an atomic move, so no reader sees a partial asset.
     * Files are compared by content, because an updated asset can keep its size.
     */
    @Synchronized
    fun ensure() {
        if (ensured) return
        RESOURCES.forEach { name ->
            val target = File(root, name)
            val resource = "$RESOURCE_ROOT/$name"
            val bytes = javaClass.classLoader.getResourceAsStream(resource)?.use { it.readBytes() }
                ?: error("Missing bundled basemap resource $resource")
            if (target.isFile && target.length() == bytes.size.toLong() && target.readBytes().contentEquals(bytes)) {
                return@forEach
            }
            target.parentFile.mkdirs()
            val partial = Files.createTempFile(target.parentFile.toPath(), ".asset", ".part")
            try {
                Files.write(partial, bytes)
                try {
                    Files.move(partial, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } catch (refused: FileSystemException) {
                    // ⚠ Windows refuses to replace a file another writer has just moved in, or one a reader
                    // holds open (`AccessDeniedException`). The content is what matters: if it is already right,
                    // the other writer won.
                    val alreadyRight = try {
                        target.isFile && target.readBytes().contentEquals(bytes)
                    } catch (unreadable: java.io.IOException) {
                        refused.addSuppressed(unreadable)
                        false
                    }
                    if (!alreadyRight) throw refused
                }
            } finally {
                Files.deleteIfExists(partial)
            }
        }
        ensured = true
    }

    fun archiveBounds(): BasemapBounds? = archive.inputStream().use {
        basemapBoundsFromPmtilesHeader(it.readNBytes(PMTILES_HEADER_BYTES))
    }

    companion object {
        private const val RESOURCE_ROOT = "tenshu-basemap"
        private const val ARCHIVE = "tenshu_basemap.pmtiles"
        private const val PMTILES_HEADER_BYTES = 127

        /** Every file the style can read. `BundledBasemapAssetsTest` pins this to the staged set. */
        internal val RESOURCES = listOf(
            ARCHIVE,
            "glyphs/Noto Sans Medium/0-255.pbf",
            "glyphs/Noto Sans Medium/256-511.pbf",
            "glyphs/Noto Sans Regular/0-255.pbf",
            "glyphs/Noto Sans Regular/256-511.pbf",
            "glyphs/OFL.txt",
        )
    }
}
