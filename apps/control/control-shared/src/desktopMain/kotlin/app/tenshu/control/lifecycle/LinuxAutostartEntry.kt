package app.tenshu.control.lifecycle

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions

/**
 * Start at login on Linux (desktop-linux-port.md §3.3): an XDG autostart entry,
 * `app.tenshu.control.desktop` in the user's autostart directory, which the desktop session runs at
 * login and lists under its own "Startup Applications". Control writes it when the switch is turned
 * on and removes it when it is turned off.
 *
 * ⚠ Exists only where a launcher does: a packaged build ([forThisProcess]). A developer run has no
 * binary a desktop could start, so [DesktopShellSupport] hides the switch there.
 *
 * ⚠⚠ The answer is always what is on disk now ([state]), never what was last asked for: the user can
 * switch the entry off or delete it in the desktop's own settings, and another copy of Control can
 * have written one that names its own launcher.
 *
 * ⚠⚠ `Exec` is the launcher alone, with no "start hidden" marker, so a login start opens the window.
 * Starting hidden is safe only once a tray host has taken the icon, and where the window's first
 * visibility is decided nothing shows a hidden window on a desktop without a host (§3.3, *As built*).
 *
 * Every call here is file IO: never from composition or a click handler.
 */
class LinuxAutostartEntry internal constructor(
    private val launcher: String,
    private val directory: Path,
    private val icon: String? = null,
) {
    enum class State {
        /** A regular file whose `Exec` starts this launcher, with nothing in it that switches it off. */
        ENABLED,

        /** Names this launcher, but switched off in the desktop's own settings (`Hidden`, or GNOME's key). */
        DISABLED,

        /**
         * Something else is at the path: an entry for another launcher, a symbolic link, a directory,
         * a file that cannot be read. ⚠ Never "on", and never removed by [disable].
         */
        FOREIGN,
        ABSENT,
    }

    /** Where the entry is, whether or not it exists. */
    val file: Path = directory.resolve(FILE_NAME)

    fun state(): State {
        val content = try {
            read()
        } catch (_: NoSuchFileException) {
            return State.ABSENT
        } catch (_: IOException) {
            null
        }
        val entry = content?.let(::parse) ?: return State.FOREIGN
        return when {
            entry.type != "Application" || firstExecArgument(entry.exec) != launcher -> State.FOREIGN
            entry.hidden || !entry.gnomeEnabled -> State.DISABLED
            else -> State.ENABLED
        }
    }

    /**
     * Writes the entry over whatever is at the path, then answers what is there. ⚠ A symbolic link at
     * the path is replaced, not written through; a directory there makes this fail and stay [State.FOREIGN].
     */
    fun enable(): State {
        runCatching { write() }
        return state()
    }

    /** Removes the entry if it names this launcher, then answers what is there. */
    fun disable(): State {
        val before = state()
        if (before == State.ENABLED || before == State.DISABLED) runCatching { Files.deleteIfExists(file) }
        return state()
    }

    /**
     * The file's text, or null when it is not a plain file of a sane size.
     * ⚠ The type is checked before opening, without following a link: opening a FIFO would block, and
     * the open itself refuses a link swapped in between.
     */
    private fun read(): String? {
        val attributes = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!attributes.isRegularFile || attributes.size() > MAX_BYTES) return null
        Files.newByteChannel(file, setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)).use { channel ->
            val buffer = ByteBuffer.allocate(MAX_BYTES + 1)
            while (buffer.hasRemaining() && channel.read(buffer) >= 0) Unit
            if (!buffer.hasRemaining()) return null
            return String(buffer.array(), 0, buffer.position(), Charsets.UTF_8)
        }
    }

    /**
     * A temporary file in the same directory, synced, then renamed over the target: a reader sees the
     * old entry or the new one, never half of one. ⚠ `rename` replaces a symbolic link itself and
     * never follows it, and refuses a directory.
     */
    private fun write() {
        val posix = "posix" in directory.fileSystem.supportedFileAttributeViews()
        // Owner-only where the file system has permissions; directories that already exist keep theirs.
        // ⚠ Asked first, following links: the directory may be a link to one (dotfile managers), which
        // `createDirectories` refuses on older JDKs.
        if (!Files.isDirectory(directory)) Files.createDirectories(directory, *ownerOnly(posix, "rwx------"))
        val temporary = Files.createTempFile(directory, ".$FILE_NAME.", ".tmp", *ownerOnly(posix, "rw-------"))
        try {
            FileChannel.open(temporary, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { channel ->
                val bytes = ByteBuffer.wrap(render(launcher, icon).toByteArray(Charsets.UTF_8))
                while (bytes.hasRemaining()) channel.write(bytes)
                channel.force(true)
            }
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    internal class Entry(val type: String?, val exec: String, val hidden: Boolean, val gnomeEnabled: Boolean)

    companion object {
        /** The desktop file ID: Control's application ID plus `.desktop`. */
        const val FILE_NAME = "app.tenshu.control.desktop"

        /** Far above any entry this writes (a few hundred bytes): larger is not ours and is not read. */
        private const val MAX_BYTES = 64 * 1024

        private const val GROUP = "[Desktop Entry]"

        /**
         * The entry for this process, or null where the switch cannot work: off Linux, in a developer
         * run (no `jpackage.app-path`), or with no home to write under.
         */
        fun forThisProcess(): LinuxAutostartEntry? {
            if (!System.getProperty("os.name").orEmpty().startsWith("Linux", ignoreCase = true)) return null
            val launcher = System.getProperty("jpackage.app-path")?.takeIf { File(it).isFile } ?: return null
            val directory = autostartDirectory(System.getenv("XDG_CONFIG_HOME"), System.getProperty("user.home"))
            return forLauncher(launcher, directory)
        }

        /**
         * Null for a launcher an entry cannot name: a relative path would be looked up in the
         * session's `PATH`, and a control character cannot be written into a line-based file.
         */
        internal fun forLauncher(launcher: String, directory: Path?): LinuxAutostartEntry? {
            if (directory == null || !launcher.startsWith("/") || launcher.any { it.isISOControl() }) return null
            return LinuxAutostartEntry(launcher, directory, packagedIcon(launcher))
        }

        /**
         * `$XDG_CONFIG_HOME/autostart`, or `~/.config/autostart` when the variable is unset, empty or
         * relative (the Base Directory specification says to ignore a relative one).
         */
        internal fun autostartDirectory(xdgConfigHome: String?, userHome: String?): Path? {
            val config = xdgConfigHome?.takeIf { it.startsWith("/") }?.let { Paths.get(it) }
                ?: userHome?.takeIf { it.startsWith("/") }?.let { Paths.get(it, ".config") }
                ?: return null
            return config.resolve("autostart")
        }

        /** A jpackage app image keeps the launcher's icon at `lib/<Launcher>.png`, beside `bin/`. */
        private fun packagedIcon(launcher: String): String? {
            val file = File(launcher)
            val icon = File(file.parentFile?.parentFile ?: return null, "lib/${file.name}.png")
            return icon.path.takeIf { icon.isFile }
        }

        internal fun render(launcher: String, icon: String?): String = buildString {
            append(GROUP).append('\n')
            append("Type=Application\n")
            append("Name=Tenshu Control\n")
            // What the desktop's own startup list shows under the name; without it GNOME's says
            // "No description". The store listing's subtitle, in the two languages the app ships.
            append("Comment=Sync for your Tenshu apps\n")
            append("Comment[de]=Sync für deine Tenshu-Apps\n")
            append("Exec=").append(execValue(launcher)).append('\n')
            // A package cannot remove a file from a home directory. The specification lets a session
            // skip an entry whose `TryExec` is gone, instead of failing to start it at every login.
            append("TryExec=").append(stringValue(launcher)).append('\n')
            if (icon != null) append("Icon=").append(stringValue(icon)).append('\n')
            append("Terminal=false\n")
            // The key GNOME's Startup Applications flips; written so "on" is said, not implied.
            append("X-GNOME-Autostart-enabled=true\n")
        }

        /**
         * The launcher as one `Exec` argument, per the Desktop Entry specification: always quoted, with
         * `"`, `` ` ``, `$` and `\` escaped inside the quotes, `%` doubled so it is no field code, and
         * then every backslash doubled again, because `Exec` is also a string value.
         */
        internal fun execValue(launcher: String): String {
            val quoted = buildString {
                append('"')
                for (char in launcher) {
                    if (char == '"' || char == '`' || char == '$' || char == '\\') append('\\')
                    append(char)
                }
                append('"')
            }
            return quoted.replace("%", "%%").replace("\\", "\\\\")
        }

        /**
         * A path as a plain string value: backslashes doubled, and a space at either end written as
         * `\s`, since readers drop the spaces around the equals sign and at the end of a line.
         */
        internal fun stringValue(path: String): String {
            val escaped = path.replace("\\", "\\\\")
            val leading = if (escaped.startsWith(" ")) "\\s" + escaped.drop(1) else escaped
            return if (leading.endsWith(" ")) leading.dropLast(1) + "\\s" else leading
        }

        /**
         * The program an `Exec` value starts: its first argument, unquoted and unescaped. Null for
         * anything that cannot be read as one plain path (an open quote, a field code).
         */
        internal fun firstExecArgument(value: String): String? {
            val text = unescapeString(value)
            var index = text.indexOfFirst { !it.isWhitespace() }
            if (index < 0) return null
            val argument = StringBuilder()
            if (text[index] == '"') {
                index++
                while (true) {
                    val char = text.getOrNull(index) ?: return null
                    if (char == '"') break
                    if (char == '\\') {
                        val next = text.getOrNull(index + 1) ?: return null
                        // Only these four are escapes inside quotes; before anything else the backslash is itself.
                        if (next != '"' && next != '`' && next != '$' && next != '\\') argument.append(char)
                        argument.append(next)
                        index += 2
                    } else {
                        argument.append(char)
                        index++
                    }
                }
                // `"a"b` is one argument to a shell. Nothing this writes looks like that.
                if (text.getOrNull(index + 1)?.isWhitespace() == false) return null
            } else {
                while (index < text.length && !text[index].isWhitespace()) argument.append(text[index++])
            }
            return expandPercent(argument)
        }

        /** `%%` is a literal `%`; any other `%x` is a field code, which a launcher path never has. */
        private fun expandPercent(argument: CharSequence): String? {
            val out = StringBuilder()
            var index = 0
            while (index < argument.length) {
                val char = argument[index]
                if (char == '%') {
                    if (argument.getOrNull(index + 1) != '%') return null
                    index++
                }
                out.append(char)
                index++
            }
            return out.toString()
        }

        /** The escapes of a desktop-entry string value: `\s`, `\n`, `\t`, `\r` and `\\`. */
        private fun unescapeString(value: String): String {
            val out = StringBuilder()
            var index = 0
            while (index < value.length) {
                val char = value[index]
                val escaped = if (char == '\\') {
                    when (value.getOrNull(index + 1)) {
                        's' -> ' '
                        'n' -> '\n'
                        't' -> '\t'
                        'r' -> '\r'
                        '\\' -> '\\'
                        else -> null
                    }
                } else {
                    null
                }
                if (escaped != null) {
                    out.append(escaped)
                    index += 2
                } else {
                    out.append(char)
                    index++
                }
            }
            return out.toString()
        }

        /**
         * The keys of the `[Desktop Entry]` group that decide whether this is our entry and whether it
         * is on. Null without the group or without an `Exec`.
         */
        internal fun parse(content: String): Entry? {
            val keys = HashMap<String, String>()
            var inGroup = false
            for (raw in content.lineSequence()) {
                val line = raw.trim()
                when {
                    line.isEmpty() || line.startsWith("#") -> Unit
                    line.startsWith("[") -> inGroup = line == GROUP
                    inGroup -> {
                        val equals = line.indexOf('=')
                        // The first value of a key counts; a repeated key is malformed.
                        if (equals > 0) keys.putIfAbsent(line.substring(0, equals).trim(), line.substring(equals + 1).trim())
                    }
                }
            }
            return Entry(
                type = keys["Type"],
                exec = keys["Exec"] ?: return null,
                hidden = keys["Hidden"] == "true",
                gnomeEnabled = keys["X-GNOME-Autostart-enabled"] != "false",
            )
        }

        private fun ownerOnly(posix: Boolean, permissions: String): Array<FileAttribute<*>> =
            if (posix) arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions))) else emptyArray()
    }
}
