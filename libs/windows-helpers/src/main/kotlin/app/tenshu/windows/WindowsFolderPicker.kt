package app.tenshu.windows

import java.io.File
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The native Windows folder dialog (`IFileOpenDialog` with `FOS_PICKFOLDERS`) over FFM. AWT's
 * `FileDialog` has no folder mode on Windows: its `apple.awt.fileDialogForDirectories` switch is
 * macOS-only, so there it can only ever return a file.
 *
 * ⚠⚠ **This object must load on a JVM without `java.lang.foreign`**, like [WindowsDpapi]: every FFM
 * type lives in [FolderDialogBindings], reached only inside a `runCatching`.
 *
 * ⚠ [pickFolder] blocks until the dialog closes, so never call it on the AWT event thread. The
 * dialog runs on its own thread because COM must be initialised as a single-threaded apartment
 * there, which a pooled thread cannot be relied on to allow.
 */
object WindowsFolderPicker {

    sealed interface Outcome {
        data class Picked(val path: String) : Outcome
        data object Cancelled : Outcome
        data object Failed : Outcome
    }

    private val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    /** Shows the dialog over [ownerWindowHandle] (an `HWND`; 0 for none). */
    fun pickFolder(ownerWindowHandle: Long, title: String, defaultDirectory: String? = null): Outcome =
        onDialogThread(Outcome.Failed) {
            FolderDialogBindings.show(ownerWindowHandle, title, defaultDirectory)
        }

    /** The dialog's `FOS_*` options as a real instance reports them; `null` when unavailable. */
    internal fun configuredOptions(): Int? = onDialogThread(null) { FolderDialogBindings.configuredOptions() }

    private fun <T> onDialogThread(failure: T, block: () -> T): T {
        if (!isWindows) return failure
        val result = AtomicReference(failure)
        thread(name = "windows-folder-picker", isDaemon = true) {
            runCatching(block).onSuccess(result::set)
        }.join()
        return result.get()
    }
}

/**
 * Where the image picker opens: the folder last used this session, else the user's Pictures, else
 * their home. Without a start, Windows opens whichever folder it last remembered for the app, which
 * on a first run is an arbitrary one.
 */
object WindowsUploadStartDirectory {
    fun resolve(lastUsed: String?, home: String?): String? {
        lastUsed?.takeIf { File(it).isDirectory }?.let { return it }
        if (home == null) return null
        return File(home, "Pictures").takeIf { it.isDirectory }?.path ?: home
    }
}

/** Every `java.lang.foreign` reference of [WindowsFolderPicker]. */
private object FolderDialogBindings {
    const val FOS_PICKFOLDERS = 0x20
    const val FOS_FORCEFILESYSTEM = 0x40
    const val FOS_PATHMUSTEXIST = 0x800

    private const val COINIT_APARTMENTTHREADED_NO_OLE1 = 0x2 or 0x4
    private const val CLSCTX_INPROC_SERVER = 1
    private const val SIGDN_FILESYSPATH = 0x80058000.toInt()
    private const val HRESULT_ERROR_CANCELLED = 0x800704C7.toInt()

    private const val CLSID_FILE_OPEN_DIALOG = "DC1C5A9C-E88A-4DDE-A5A1-60F82A20AEF7"
    private const val IID_FILE_OPEN_DIALOG = "D57C7288-D4AD-4768-BE02-9D969532D960"
    private const val IID_SHELL_ITEM = "43826D1E-E718-42EE-BC55-A1E261C37BFE"

    // Vtable slots, counted from IUnknown through IModalWindow and IFileDialog.
    private const val SLOT_RELEASE = 2
    private const val SLOT_SHOW = 3
    private const val SLOT_SET_OPTIONS = 9
    private const val SLOT_GET_OPTIONS = 10
    private const val SLOT_SET_DEFAULT_FOLDER = 11
    private const val SLOT_SET_TITLE = 17
    private const val SLOT_GET_RESULT = 20
    private const val SLOT_ITEM_GET_DISPLAY_NAME = 5

    private val INT = ValueLayout.JAVA_INT
    private val PTR = ValueLayout.ADDRESS
    private val linker = Linker.nativeLinker()

    private fun symbol(library: String, name: String): MemorySegment =
        SymbolLookup.libraryLookup(library, Arena.global()).find(name).orElseThrow()

    private val coInitializeEx = linker.downcallHandle(
        symbol("ole32.dll", "CoInitializeEx"), FunctionDescriptor.of(INT, PTR, INT),
    )
    private val coUninitialize = linker.downcallHandle(
        symbol("ole32.dll", "CoUninitialize"), FunctionDescriptor.ofVoid(),
    )
    private val coCreateInstance = linker.downcallHandle(
        symbol("ole32.dll", "CoCreateInstance"), FunctionDescriptor.of(INT, PTR, PTR, INT, PTR, PTR),
    )
    private val coTaskMemFree = linker.downcallHandle(
        symbol("ole32.dll", "CoTaskMemFree"), FunctionDescriptor.ofVoid(PTR),
    )
    private val shCreateItem = linker.downcallHandle(
        symbol("shell32.dll", "SHCreateItemFromParsingName"), FunctionDescriptor.of(INT, PTR, PTR, PTR, PTR),
    )

    fun show(owner: Long, title: String, defaultDirectory: String?): WindowsFolderPicker.Outcome =
        withDialog { arena, dialog ->
            check(method(dialog, SLOT_SET_TITLE, PTR).invokeWithArguments(dialog, wide(arena, title)) as Int >= 0)
            defaultDirectory?.let { setDefaultFolder(arena, dialog, it) }
            val shown = method(dialog, SLOT_SHOW, PTR)
                .invokeWithArguments(dialog, MemorySegment.ofAddress(owner)) as Int
            if (shown == HRESULT_ERROR_CANCELLED) return@withDialog WindowsFolderPicker.Outcome.Cancelled
            check(shown >= 0)
            WindowsFolderPicker.Outcome.Picked(resultPath(arena, dialog))
        }

    fun configuredOptions(): Int = withDialog { arena, dialog -> options(arena, dialog) }

    private fun <T> withDialog(block: (Arena, MemorySegment) -> T): T {
        check(ValueLayout.ADDRESS.byteSize() == 8L)
        check(coInitializeEx.invokeWithArguments(MemorySegment.NULL, COINIT_APARTMENTTHREADED_NO_OLE1) as Int >= 0)
        try {
            return Arena.ofConfined().use { arena ->
                val out = arena.allocate(PTR)
                val created = coCreateInstance.invokeWithArguments(
                    guid(arena, CLSID_FILE_OPEN_DIALOG),
                    MemorySegment.NULL,
                    CLSCTX_INPROC_SERVER,
                    guid(arena, IID_FILE_OPEN_DIALOG),
                    out,
                ) as Int
                check(created >= 0)
                val dialog = out.get(PTR, 0L)
                try {
                    val wanted = options(arena, dialog) or FOS_PICKFOLDERS or FOS_FORCEFILESYSTEM or FOS_PATHMUSTEXIST
                    check(method(dialog, SLOT_SET_OPTIONS, INT).invokeWithArguments(dialog, wanted) as Int >= 0)
                    block(arena, dialog)
                } finally {
                    release(dialog)
                }
            }
        } finally {
            coUninitialize.invokeWithArguments()
        }
    }

    private fun options(arena: Arena, dialog: MemorySegment): Int {
        val out = arena.allocate(INT)
        check(method(dialog, SLOT_GET_OPTIONS, PTR).invokeWithArguments(dialog, out) as Int >= 0)
        return out.get(INT, 0L)
    }

    /** Best effort: a start folder that no longer resolves must not stop the dialog opening. */
    private fun setDefaultFolder(arena: Arena, dialog: MemorySegment, path: String) {
        val out = arena.allocate(PTR)
        val made = shCreateItem.invokeWithArguments(
            wide(arena, path), MemorySegment.NULL, guid(arena, IID_SHELL_ITEM), out,
        ) as Int
        if (made < 0) return
        val item = out.get(PTR, 0L)
        try {
            method(dialog, SLOT_SET_DEFAULT_FOLDER, PTR).invokeWithArguments(dialog, item)
        } finally {
            release(item)
        }
    }

    private fun resultPath(arena: Arena, dialog: MemorySegment): String {
        val itemOut = arena.allocate(PTR)
        check(method(dialog, SLOT_GET_RESULT, PTR).invokeWithArguments(dialog, itemOut) as Int >= 0)
        val item = itemOut.get(PTR, 0L)
        try {
            val nameOut = arena.allocate(PTR)
            val got = linker.downcallHandle(
                slot(item, SLOT_ITEM_GET_DISPLAY_NAME),
                FunctionDescriptor.of(INT, PTR, INT, PTR),
            ).invokeWithArguments(item, SIGDN_FILESYSPATH, nameOut) as Int
            check(got >= 0)
            val name = nameOut.get(PTR, 0L)
            try {
                return name.reinterpret(Long.MAX_VALUE).getString(0L, Charsets.UTF_16LE)
            } finally {
                coTaskMemFree.invokeWithArguments(name)
            }
        } finally {
            release(item)
        }
    }

    private fun release(instance: MemorySegment) {
        linker.downcallHandle(slot(instance, SLOT_RELEASE), FunctionDescriptor.of(INT, PTR))
            .invokeWithArguments(instance)
    }

    /** A vtable method taking `this` plus one [argument]; every one used here returns an HRESULT. */
    private fun method(instance: MemorySegment, index: Int, argument: java.lang.foreign.MemoryLayout) =
        linker.downcallHandle(slot(instance, index), FunctionDescriptor.of(INT, PTR, argument))

    private fun slot(instance: MemorySegment, index: Int): MemorySegment {
        val table = instance.reinterpret(PTR.byteSize()).get(PTR, 0L)
        return table.reinterpret(PTR.byteSize() * (index + 1)).getAtIndex(PTR, index.toLong())
    }

    private fun wide(arena: Arena, text: String): MemorySegment {
        val bytes = (text + '\u0000').toByteArray(Charsets.UTF_16LE)
        val segment = arena.allocate(bytes.size.toLong(), 2L)
        MemorySegment.copy(MemorySegment.ofArray(bytes), 0L, segment, 0L, bytes.size.toLong())
        return segment
    }

    /** A `GUID`: three little-endian fields, then eight bytes in text order. */
    private fun guid(arena: Arena, text: String): MemorySegment {
        val parts = text.split('-')
        val buffer = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(parts[0].toLong(16).toInt())
            .putShort(parts[1].toInt(16).toShort())
            .putShort(parts[2].toInt(16).toShort())
        (parts[3] + parts[4]).chunked(2).forEach { buffer.put(it.toInt(16).toByte()) }
        val segment = arena.allocate(16L, 8L)
        MemorySegment.copy(MemorySegment.ofArray(buffer.array()), 0L, segment, 0L, 16L)
        return segment
    }
}
