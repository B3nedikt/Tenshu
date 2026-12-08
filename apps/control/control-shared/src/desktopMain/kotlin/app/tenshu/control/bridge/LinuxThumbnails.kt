package app.tenshu.control.bridge

import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.CRC32
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.math.roundToInt

/**
 * The freedesktop thumbnail cache, filled by Control for the Linux mount (`desktop-linux-file-manager.md` §5.3, F2):
 * a file manager that finds a valid entry for a file draws it, and never runs a thumbnailer that would read the file.
 *
 * An entry is `<root>/<size>/<md5 of the file's URI>.png`, valid while its `Thumb::URI`, `Thumb::MTime` and
 * `Thumb::Size` match the file (the freedesktop thumbnail specification; GLib checks all three). Entries are written
 * from the realm's stored still classes, never from the file, mode `0600` like the ones GNOME writes.
 *
 * ⚠ These are plaintext pictures of realm files in a user folder (§7 (a)): [removeUnder] deletes every entry for a
 * file under the mount, whoever wrote it, when the switch goes off.
 */
internal class LinuxThumbnails(private val root: Path) {

    /** Writes every size for the file at [file] from [still], the largest stored class, and answers whether it could. */
    fun write(file: Path, mtimeSeconds: Long, size: Long, still: ByteArray): Boolean {
        val text = textFor(file, mtimeSeconds, size)
        val rendered = render(still) ?: return false
        for ((dir, png) in rendered) put(root.resolve(dir).resolve(nameOf(file)), withText(png, text))
        // A failed entry, ours or one GNOME wrote for a thumbnailer Control refused, is wrong now.
        runCatching { Files.deleteIfExists(root.resolve(FAILED_DIR).resolve(nameOf(file))) }
        return true
    }

    /**
     * Records that [file] has no thumbnail to show: GNOME's thumbnail factory looks for this before running a
     * thumbnailer, and runs none while it matches the file. Marked as ours ([KEY_OURS]), so that a failed entry
     * GNOME wrote itself (a thumbnailer Control refused) never counts as settled.
     */
    fun writeFailed(file: Path, mtimeSeconds: Long, size: Long) {
        val text = textFor(file, mtimeSeconds, size) + (KEY_OURS to "no-still")
        put(root.resolve(FAILED_DIR).resolve(nameOf(file)), withText(ONE_PIXEL_PNG, text))
    }

    /**
     * Whether every size this writes holds a valid entry for the file as it is now, or [writeFailed]'s does and is
     * younger than [NO_STILL_RETRY_MILLIS]: a still can arrive after its file (minted later, or backfilled), so "none"
     * is asked again from time to time rather than kept for good.
     */
    fun isCurrent(file: Path, mtimeSeconds: Long, size: Long, nowMillis: Long = System.currentTimeMillis()): Boolean {
        val want = textFor(file, mtimeSeconds, size)
        val name = nameOf(file)
        val failed = root.resolve(FAILED_DIR).resolve(name)
        if (matches(failed, want + (KEY_OURS to "no-still")) &&
            nowMillis - runCatching { Files.getLastModifiedTime(failed, LinkOption.NOFOLLOW_LINKS).toMillis() }.getOrDefault(0L) < NO_STILL_RETRY_MILLIS
        ) return true
        return SIZES.all { (dir, _) -> matches(root.resolve(dir).resolve(name), want) }
    }

    /** Deletes the entries for [file], at every size and the failed one: it went from the realm, or changed. */
    fun remove(file: Path) {
        val name = nameOf(file)
        for (dir in SIZES.map { it.first } + FAILED_DIR) runCatching { Files.deleteIfExists(root.resolve(dir).resolve(name)) }
    }

    /**
     * Deletes every entry, in every size and failed folder, whose `Thumb::URI` is under [folder], unless [keep] wants
     * it; and every temporary file this class left behind, which is a whole picture too. Answers how many went.
     *
     * ⚠ The thumbnail folders are any same-user program's to write: a file that vanishes or cannot be read mid-walk is
     * skipped, never the end of the walk, and links are not followed.
     */
    fun removeUnder(folder: Path, keep: (uri: String) -> Boolean = { false }): Int {
        val prefix = uriOf(folder).trimEnd('/') + "/"
        var removed = 0
        if (!root.isDirectory()) return 0
        Files.walkFileTree(root, emptySet(), 3, object : SimpleFileVisitor<Path>() {
            override fun visitFile(entry: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
                val name = entry.fileName.toString()
                val doomed = when {
                    name.startsWith(".") && name.contains(TEMP_MARK) -> true
                    !name.endsWith(".png") || attrs.size() > MAX_ENTRY_BYTES -> false
                    else -> runCatching { textOf(entry)[KEY_URI] }.getOrNull()?.let { it.startsWith(prefix) && !keep(it) } ?: false
                }
                if (doomed && runCatching { Files.deleteIfExists(entry) }.getOrDefault(false)) removed++
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult = FileVisitResult.CONTINUE
        })
        return removed
    }

    private fun textFor(file: Path, mtimeSeconds: Long, size: Long) =
        linkedMapOf(KEY_URI to uriOf(file), KEY_MTIME to mtimeSeconds.toString(), KEY_SIZE to size.toString())

    private fun matches(entry: Path, want: Map<String, String>): Boolean {
        if (!entry.isRegularFile(LinkOption.NOFOLLOW_LINKS)) return false
        if (runCatching { Files.size(entry) }.getOrDefault(Long.MAX_VALUE) > MAX_ENTRY_BYTES) return false
        val text = runCatching { textOf(entry) }.getOrNull() ?: return false
        return want.all { (k, v) -> text[k] == v }
    }

    private fun nameOf(file: Path) = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(uriOf(file).encodeToByteArray())) + ".png"

    private fun put(target: Path, bytes: ByteArray) {
        createPrivateDirectory(target.parent)
        val temp = target.resolveSibling(".${target.fileName}$TEMP_MARK${ProcessHandle.current().pid()}")
        try {
            Files.write(temp, bytes)
            runCatching { Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("rw-------")) }
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            // A picture left under a temporary name would outlive the switch: removeUnder looks for these too.
            runCatching { Files.deleteIfExists(temp) }
        }
    }

    companion object {
        /** The size folders, and the longest edge each may hold. A smaller picture is valid in any of them. */
        val SIZES = listOf("normal" to 128, "large" to 256, "x-large" to 512, "xx-large" to 1024)

        /** GNOME's thumbnail factory's own failed folder: the one Nautilus and GTK consult. */
        const val FAILED_DIR = "fail/gnome-thumbnail-factory"

        private const val KEY_URI = "Thumb::URI"
        private const val KEY_MTIME = "Thumb::MTime"
        private const val KEY_SIZE = "Thumb::Size"
        private const val KEY_OURS = "X-Tenshu"

        /** How long "the realm has no still for this file" stands before it is asked again. */
        const val NO_STILL_RETRY_MILLIS = 60L * 60 * 1000

        /** Marks a temporary file of [put]'s: `.<name>.png.tenshu-<pid>`. */
        private const val TEMP_MARK = ".tenshu-"

        /** Larger than any thumbnail: an entry past this is not one, and is not read. */
        private const val MAX_ENTRY_BYTES = 16L shl 20

        /** `$XDG_CACHE_HOME/thumbnails`, else `~/.cache/thumbnails`. */
        fun defaultRoot(): Path =
            (System.getenv("XDG_CACHE_HOME")?.takeIf { it.startsWith("/") }?.let(Path::of)
                ?: Path.of(System.getProperty("user.home"), ".cache")).resolve("thumbnails")

        /**
         * The `file://` URI GLib makes of [file] (`g_filename_to_uri`), which is what the entry's name and `Thumb::URI`
         * are made of: any other spelling names an entry nobody looks up. Measured against GLib 2.80: letters, digits,
         * `!$&'()*+,-.:=@_~` and `/` stay; every other byte of the UTF-8 path is `%XX`, upper case.
         */
        fun uriOf(file: Path): String {
            val out = StringBuilder("file://")
            for (b in file.toAbsolutePath().normalize().toString().encodeToByteArray()) {
                val c = b.toInt() and 0xff
                if (c < 0x80 && (c.toChar().isLetterOrDigit() || c.toChar() in "!$&'()*+,-.:=@_~/")) out.append(c.toChar())
                else out.append('%').append(HEX[c shr 4]).append(HEX[c and 15])
            }
            return out.toString()
        }

        private const val HEX = "0123456789ABCDEF"

        /**
         * [still] at each size: as stored where it fits, else scaled down, bilinear (⚠ skiko's default sampling is
         * point sampling). Null when it does not decode.
         */
        internal fun render(still: ByteArray): List<Pair<String, ByteArray>>? {
            val image = runCatching { Image.makeFromEncoded(still) }.getOrNull() ?: return null
            try {
                val edge = maxOf(image.width, image.height)
                if (edge <= 0) return null
                val asIs = if (isPng(still)) still else image.encodeToData(EncodedImageFormat.PNG)?.bytes ?: return null
                return SIZES.map { (dir, max) -> dir to if (edge <= max) asIs else scaled(image, max) ?: return null }
            } finally {
                image.close()
            }
        }

        private fun scaled(image: Image, maxEdge: Int): ByteArray? {
            val scale = maxEdge.toFloat() / maxOf(image.width, image.height)
            val w = (image.width * scale).roundToInt().coerceAtLeast(1)
            val h = (image.height * scale).roundToInt().coerceAtLeast(1)
            val surface = Surface.makeRasterN32Premul(w, h)
            var snapshot: Image? = null
            try {
                surface.canvas.drawImageRect(
                    image = image,
                    src = Rect.makeWH(image.width.toFloat(), image.height.toFloat()),
                    dst = Rect.makeWH(w.toFloat(), h.toFloat()),
                    samplingMode = SamplingMode.LINEAR,
                    paint = null,
                    strict = true,
                )
                snapshot = surface.makeImageSnapshot()
                return snapshot.encodeToData(EncodedImageFormat.PNG)?.bytes
            } finally {
                snapshot?.close()
                surface.close()
            }
        }

        private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10)

        private fun isPng(bytes: ByteArray) = bytes.size > 8 && bytes.copyOfRange(0, 8).contentEquals(PNG_SIGNATURE)

        /** [png] with [text] as `tEXt` chunks right after its header, any it had of the same keys dropped. */
        internal fun withText(png: ByteArray, text: Map<String, String>): ByteArray {
            require(isPng(png)) { "not a PNG" }
            val out = ByteArrayOutputStream(png.size + 256)
            out.write(PNG_SIGNATURE)
            for ((type, data) in chunks(png)) {
                if (type == "tEXt" && String(data, Charsets.ISO_8859_1).substringBefore('\u0000') in text) continue
                writeChunk(out, type, data)
                if (type == "IHDR") for ((k, v) in text) writeChunk(out, "tEXt", "$k\u0000$v".toByteArray(Charsets.ISO_8859_1))
            }
            return out.toByteArray()
        }

        /** The `tEXt` chunks of the PNG at [file]. */
        internal fun textOf(file: Path): Map<String, String> =
            chunks(Files.readAllBytes(file)).filter { it.first == "tEXt" }.associate {
                val s = String(it.second, Charsets.ISO_8859_1)
                s.substringBefore('\u0000') to s.substringAfter('\u0000')
            }

        private fun chunks(png: ByteArray): List<Pair<String, ByteArray>> {
            val input = DataInputStream(png.inputStream(8, png.size - 8))
            val out = ArrayList<Pair<String, ByteArray>>()
            while (input.available() >= 12) {
                val length = input.readInt()
                require(length >= 0 && length <= input.available() - 8) { "a PNG chunk runs past the end" }
                val type = String(ByteArray(4).also(input::readFully), Charsets.ISO_8859_1)
                val data = ByteArray(length).also(input::readFully)
                input.readInt()
                out += type to data
                if (type == "IEND") break
            }
            return out
        }

        private fun writeChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
            val typeBytes = type.toByteArray(Charsets.ISO_8859_1)
            val crc = CRC32().apply { update(typeBytes); update(data) }
            out.write(ByteBuffer.allocate(4).putInt(data.size).array())
            out.write(typeBytes)
            out.write(data)
            out.write(ByteBuffer.allocate(4).putInt(crc.value.toInt()).array())
        }

        /** A transparent 1 by 1 PNG: what a failed entry holds, since only its text matters. */
        private val ONE_PIXEL_PNG: ByteArray by lazy {
            Surface.makeRasterN32Premul(1, 1).use { surface ->
                surface.makeImageSnapshot().use { it.encodeToData(EncodedImageFormat.PNG)!!.bytes }
            }
        }

        private fun createPrivateDirectory(path: Path) {
            if (path.isDirectory()) return
            runCatching {
                Files.createDirectories(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            }.getOrElse { Files.createDirectories(path) }
        }
    }
}
