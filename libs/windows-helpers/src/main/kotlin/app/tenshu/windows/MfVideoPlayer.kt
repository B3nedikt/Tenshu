package app.tenshu.windows

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * In-process video playback on Windows through Media Foundation's **`IMFMediaEngine` in frame-server
 * mode**, over FFM — the Windows twin of `:macos-helpers`' `MacVideoPlayer` (`photos-video-support.md`
 * §18.6, `drive-content-preview.md` §5.1).
 *
 * **The shape.** The media engine owns the source, the decoders, the clock and **the audio** (it
 * renders sound to the default endpoint itself); we only take pictures off it. No window is given to
 * it, so it runs in frame-server mode: each `OnVideoStreamTick` that answers a new frame is copied by
 * `TransferVideoFrame` into a WIC bitmap — the software destination, no Direct3D device — and out of
 * that into a [Frame] the composable draws. `TransferVideoFrame` also **scales**, so a 4K phone
 * video is drawn into a bitmap no longer than [MAX_LONG_EDGE] and the per-frame copy stays bounded.
 *
 * ⚠⚠ **One thread per session owns every COM call.** The session's own thread joins the MTA,
 * creates the engine, pumps frames and runs the caller's [MfVideoSession.play] / `pause` / `seekTo`
 * as commands; the caller's thread (Compose's) never touches COM and only reads volatile state. The
 * engine is shut down, every reference released and the apartment left on that same thread when
 * [MfVideoSession.close] stops it, so a closed session leaves no thread and no COM object behind.
 *
 * ⚠⚠ **This object must load on a JVM without `java.lang.foreign`** (`:ui-core` asks [isAvailable] on
 * its JDK 17 test JVM): every FFM type is reached through [MfEngineBindings], inside a `runCatching`.
 *
 * ⚠ The plaintext is the caller's temp file (the D2a path, `drive-streaming-preview.md`): the engine
 * reads the file by URL and keeps nothing of it beyond its own decode buffers. Deleting the file after
 * [MfVideoSession.close] is the caller's (threat model A5).
 */
object MfVideoPlayer {

    /** The longest edge a frame is delivered at; a bigger video is scaled down by the engine. */
    const val MAX_LONG_EDGE: Int = 1920

    private val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    /**
     * Whether in-process playback can be attempted here: Windows, a 64-bit JVM with FFM, and Media
     * Foundation's media engine present (`mfplat.dll` and `mfmediaengine.dll` load and export what
     * this uses). ⚠ A Windows **N** edition without the Media Feature Pack has neither DLL and answers
     * `false`, so the screens offer no player rather than one that always fails.
     *
     * Decided without creating anything — loading two DLLs and resolving symbols. ⚠ Even that is too slow
     * for the UI thread the first time, so the apps warm it at startup (`warmVideoPlaybackProbe`) and
     * Drive's preview asks it on its IO context. A file the engine then refuses is that session's
     * [MfVideoSession.failure], not this.
     */
    val isAvailable: Boolean by lazy {
        isWindows && runCatching { MfEngineBindings.instance != null }.getOrDefault(false)
    }

    /**
     * Opens [filePath] — a decrypted local file — and starts loading it on the session's own thread.
     * `null` when [isAvailable] is false. ⚠ Not a promise the file plays: a codec Windows lacks (HEVC
     * without the Store extension) or a corrupt file shows up later as [MfVideoSession.failure].
     */
    fun open(filePath: String, maxLongEdge: Int = MAX_LONG_EDGE): MfVideoSession? {
        if (!isAvailable) return null
        val bindings = runCatching { MfEngineBindings.instance }.getOrNull() ?: return null
        return MfVideoSession(filePath, maxLongEdge) { session, path, use ->
            bindings.inMta { bindings.withEngine(session, path, use) }
        }
    }

    /**
     * One picture: [width] × [height] BGRA bytes, rows of `width * 4`, opaque, newest [serial] wins.
     *
     * The bytes are the taker's until it hands them back with [MfVideoSession.recycle], after which it must
     * not read them again.
     */
    class Frame(val width: Int, val height: Int, val bgra: ByteArray, val serial: Long)
}

/**
 * One open video. The public members are safe from any thread: commands are queued to the session's
 * own thread, and state is read from volatile fields it writes.
 *
 * ⚠⚠ [close] is not optional housekeeping: a media engine that is never shut down keeps its decoders
 * and its audio renderer alive, so a leaked one goes on making sound after its screen is gone.
 */
class MfVideoSession internal constructor(
    filePath: String,
    private val maxLongEdge: Int,
    /**
     * Opens the engine over the file on the calling (session) thread, runs the pump with it and tears it
     * down after — [MfEngineBindings.withEngine] inside the MTA, or a fake in a test.
     */
    private val runEngine: (session: MfVideoSession, filePath: String, pump: (MfEngineOps) -> Unit) -> Unit,
) {
    private val commands = LinkedBlockingQueue<Command>()
    private val closed = AtomicBoolean(false)
    private val finished = CountDownLatch(1)
    private val latest = AtomicReference<MfVideoPlayer.Frame?>(null)
    private val serial = AtomicLong(0)

    /**
     * One buffer the taker handed back ([recycle]), reused for the next frame of the same size. ⚠ One, not a
     * pool: the pump only copies while [latest] is empty, so at most two buffers are ever alive — the one being
     * drawn and the one being filled.
     */
    private val spare = AtomicReference<ByteArray?>(null)

    /** Frame transfers that failed in a row; reset by one that succeeds. Session thread only. */
    private var transferFailures = 0

    /** A frame the engine announced while the last one was still untaken: copy it once that is taken. */
    private var frameDue = false

    /**
     * Commands the engine refused (`Play`, `Pause`, `SetCurrentTime`) — dropped, the session goes on. Read by
     * the tests; the engine's own failure still arrives through `GetError`.
     */
    @Volatile internal var refusedCommands: Int = 0
        private set

    /** How long the pump's last wait for a command was — the back-off, as the tests see it. */
    @Volatile internal var lastPumpWaitMs: Long = 0L
        private set

    @Volatile private var duration: Double? = null
    @Volatile private var position: Double? = null
    @Volatile private var ended: Boolean = false
    @Volatile private var paused: Boolean = true
    @Volatile private var failed: String? = null

    /** Set by [MfEngineNotify] from the engine's own threads; read and cleared on the session thread. */
    internal val pendingError = AtomicReference<String?>(null)

    /** `true` once the engine has let go of the notify object it was given — the test's leak check. */
    @Volatile internal var notifyReleased: Boolean = false

    private val thread = Thread({ run(filePath) }, "mf-video-player-${COUNTER.incrementAndGet()}").apply {
        isDaemon = true
        start()
    }

    /** Total length in seconds, or `null` until the engine knows it (or for a live source). */
    val durationSeconds: Double? get() = duration

    /**
     * Where playback is now, in seconds, or `null` until the session thread has first asked the engine —
     * which it does within a pump of the engine being created, before the media has loaded, when the
     * answer is `0.0`. So `null` means "no engine yet", never "not loaded yet".
     */
    val positionSeconds: Double? get() = position

    /** Whether playback reached the end; a [play] after it starts again from the beginning. */
    val isEnded: Boolean get() = ended

    /** Whether the engine is paused (it is, until the first [play]). */
    val isPaused: Boolean get() = paused

    /**
     * Why the engine gave up on this file, or `null`. ⚠ A diagnostic (the engine's error code and
     * `HRESULT`), never user copy: the screen shows its own sentence.
     */
    val failure: String? get() = failed

    fun play() = post(Command.Play)

    fun pause() = post(Command.Pause)

    /** Seek to [seconds]; the engine clamps it to the media. */
    fun seekTo(seconds: Double) = post(Command.Seek(seconds))

    /**
     * The newest decoded frame not yet taken, or `null` when there is none since the last call — the
     * ordinary answer at Compose's frame rate. The bytes are the caller's from here on, until it hands
     * them back with [recycle]. ⚠ While a frame waits here untaken, no newer one is copied (the engine
     * is still ticked): a screen that stops asking costs no copies.
     */
    fun nextFrame(): MfVideoPlayer.Frame? = latest.getAndSet(null)

    /**
     * Hands [frame]'s bytes back for the next frame to be copied into, once the taker has copied them out
     * (the desktop adapter does, into a Skia bitmap). Optional: a frame never handed back is simply garbage.
     * ⚠⚠ The caller must not touch [frame] after this — its bytes are about to be overwritten.
     */
    fun recycle(frame: MfVideoPlayer.Frame) {
        spare.set(frame.bgra)
    }

    /**
     * Stop playback and release everything, on the session thread. Idempotent and non-blocking; the
     * release finishes shortly after (see [awaitClosed]).
     */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        commands.offer(Command.Close)
    }

    /** Waits up to [timeoutMs] for [close]'s release to finish; `true` when the thread has ended. */
    fun awaitClosed(timeoutMs: Long): Boolean = finished.await(timeoutMs, TimeUnit.MILLISECONDS) && run {
        thread.join(timeoutMs)
        !thread.isAlive
    }

    private fun post(command: Command) {
        if (!closed.get()) commands.offer(command)
    }

    private sealed interface Command {
        data object Play : Command
        data object Pause : Command
        data object Close : Command
        class Seek(val seconds: Double) : Command
    }

    private fun run(filePath: String) {
        try {
            runEngine(this, filePath, ::pump)
        } catch (e: Throwable) {
            if (e is VirtualMachineError && e !is OutOfMemoryError) throw e
            failed = failed ?: e.toString()
        } finally {
            latest.set(null)
            finished.countDown()
        }
    }

    /**
     * The session thread's loop. Each turn: run a command if one came, check for the engine's failure, take
     * a frame if one is due, publish the clock.
     *
     * ⚠ What ends a session: the engine's own failure (`GetError`, or an `EventNotify` ERROR) and nothing
     * else. A refused `Play` / `Pause` / `SetCurrentTime` is dropped — the engine's state is unchanged, and
     * the published [isPaused] / [positionSeconds] keep telling the truth — and a failed frame copy is a
     * skipped frame, until [MAX_TRANSFER_FAILURES] in a row says the picture is gone for good.
     */
    private fun pump(engine: MfEngineOps) {
        while (true) {
            val wait = pumpIntervalMs(paused = paused, ended = ended)
            lastPumpWaitMs = wait
            val command = commands.poll(wait, TimeUnit.MILLISECONDS)
            if (command == Command.Close) return
            if (command != null) runCommand(engine, command)
            pendingError.getAndSet(null)?.let { failed = failed ?: it }
            engine.error()?.let { failed = failed ?: it }
            if (failed != null) {
                // Nothing more will come; wait for the close, the only command that still matters.
                while (commands.take() != Command.Close) Unit
                return
            }
            if (closed.get()) return
            takeFrame(engine)
            engine.duration().let { if (it.isFinite() && it > 0.0) duration = it }
            position = engine.position()
            ended = engine.isEnded()
            paused = engine.isPaused()
        }
    }

    private fun runCommand(engine: MfEngineOps, command: Command) {
        try {
            when (command) {
                Command.Play -> engine.play()
                Command.Pause -> engine.pause()
                is Command.Seek -> engine.seek(command.seconds)
                Command.Close -> Unit
            }
        } catch (_: MfException) {
            refusedCommands++
        }
    }

    /**
     * `OnVideoStreamTick` on every turn — it is what moves the frame server along — but the copy only while
     * the last frame has been taken: a frame nobody has drawn yet is replaced by nothing, so an idle or
     * hidden screen costs no copies and no garbage. A frame announced meanwhile is copied once it is taken.
     */
    private fun takeFrame(engine: MfEngineOps) {
        if (engine.onVideoStreamTick()) frameDue = true
        if (!frameDue || latest.get() != null) return
        val copied = try {
            engine.transferFrame(maxLongEdge) { size -> spare.getAndSet(null)?.takeIf { it.size == size } ?: ByteArray(size) }
        } catch (e: MfException) {
            if (++transferFailures >= MAX_TRANSFER_FAILURES) {
                failed = failed ?: "TransferVideoFrame failed $transferFailures times in a row (${e.message})"
            }
            // ⚠ Still due: the next turn tries the same picture again rather than waiting for a new one.
            return
        }
        transferFailures = 0
        frameDue = false
        copied?.let { latest.set(MfVideoPlayer.Frame(it.width, it.height, it.bgra, serial.incrementAndGet())) }
    }

    internal companion object {
        /** How often the session thread looks for a new frame while playing: faster than any video, slower than a spin. */
        const val PUMP_INTERVAL_MS = 4L

        /**
         * The same, paused or at the end: nothing new comes but a seek's one picture, and a command wakes the
         * thread at once (it waits on the command queue), so this only bounds how late that picture shows.
         */
        const val IDLE_PUMP_INTERVAL_MS = 60L

        /**
         * Failed frame copies in a row that end the session: about a quarter of a second of pumping while
         * playing, about 3.6 s at the paused back-off ([IDLE_PUMP_INTERVAL_MS]).
         */
        const val MAX_TRANSFER_FAILURES = 60

        fun pumpIntervalMs(paused: Boolean, ended: Boolean): Long =
            if (paused || ended) IDLE_PUMP_INTERVAL_MS else PUMP_INTERVAL_MS

        private val COUNTER = AtomicInteger()
    }
}

/**
 * What the session thread asks of one live media engine — [MfEngineBindings.Engine], or a fake in a test.
 * Every call is made on the session thread. ⚠ No FFM type in here: this file must load without it.
 */
internal interface MfEngineOps {
    /** ⚠ Each of the three throws [MfException] when the engine refuses. */
    fun play()
    fun pause()
    fun seek(seconds: Double)

    fun position(): Double

    /** NaN while unknown, +∞ for an unbounded source. */
    fun duration(): Double
    fun isEnded(): Boolean
    fun isPaused(): Boolean

    /** The engine's error as a diagnostic, or `null`. */
    fun error(): String?

    /** `OnVideoStreamTick`: whether the engine has a new frame for now. Called every pump. */
    fun onVideoStreamTick(): Boolean

    /**
     * The engine's current frame, scaled to fit [maxLongEdge], copied into a buffer from [buffer] (asked for
     * the exact byte size); `null` when there is no video size yet. ⚠ Throws [MfException] when
     * `TransferVideoFrame` or `CopyPixels` fails.
     */
    fun transferFrame(maxLongEdge: Int, buffer: (size: Int) -> ByteArray): CopiedFrame?

    class CopiedFrame(val width: Int, val height: Int, val bgra: ByteArray)
}

/**
 * Every `java.lang.foreign` reference of [MfVideoPlayer]. Slots and ids are the Windows SDK's
 * (`mfmediaengine.h`, `wincodec.h`, `mfapi.h`), each counted from `IUnknown` — see [MfFfm].
 */
internal class MfEngineBindings private constructor(
    private val coInitializeEx: MethodHandle,
    private val coUninitialize: MethodHandle,
    private val coCreateInstance: MethodHandle,
    private val mfStartup: MethodHandle,
    private val mfCreateAttributes: MethodHandle,
    private val sysAllocString: MethodHandle,
    private val sysFreeString: MethodHandle,
) {
    private val started = AtomicBoolean(false)
    private val startLock = Any()

    /** Runs [block] with this thread in the MTA, balanced. */
    fun <T> inMta(block: () -> T): T {
        val joined = (coInitializeEx.invokeWithArguments(MemorySegment.NULL, COINIT_MULTITHREADED) as Int) >= 0
        try {
            return block()
        } finally {
            if (joined) coUninitialize.invokeWithArguments()
        }
    }

    /**
     * `MFStartup` once for the process, never matched by `MFShutdown` — the same rule as
     * [MfBindings.load]. ⚠ Full, not `MFSTARTUP_LITE`: the reference count is shared, and a lite
     * start is enough for a file, but asking for less than another caller may need is never right.
     */
    private fun startOnce() {
        if (started.get()) return
        synchronized(startLock) {
            if (started.get()) return
            MfFfm.hr(mfStartup.invokeWithArguments(MF_VERSION, MFSTARTUP_FULL) as Int)
            started.set(true)
        }
    }

    /**
     * Creates the engine over [filePath], starts loading it, hands it to [use] and shuts it down after,
     * whatever happens: `Shutdown`, then every reference released in reverse order.
     */
    fun withEngine(session: MfVideoSession, filePath: String, use: (MfEngineOps) -> Unit) {
        startOnce()
        Arena.ofConfined().use { arena ->
            val held = ArrayList<MemorySegment>()
            val notify = MfEngineNotify.create(session)
            var engine: MemorySegment? = null
            try {
                val factory = MfFfm.out(arena) {
                    coCreateInstance.invokeWithArguments(
                        MfFfm.guid(arena, CLSID_MF_MEDIA_ENGINE_CLASS_FACTORY), MemorySegment.NULL, CLSCTX_INPROC_SERVER,
                        MfFfm.guid(arena, IID_IMF_MEDIA_ENGINE_CLASS_FACTORY), it,
                    ) as Int
                }.also(held::add)
                val attributes = MfFfm.out(arena) { mfCreateAttributes.invokeWithArguments(it, 2) as Int }.also(held::add)
                MfFfm.hr(MfFfm.call(attributes, ATTRIBUTES_SET_UNKNOWN, MfFfm.PTR_PTR_ARGS, MfFfm.guid(arena, MF_MEDIA_ENGINE_CALLBACK), notify.pointer))
                // A video output format and no window is what selects frame-server mode.
                MfFfm.hr(
                    MfFfm.call(
                        attributes, MfFfm.ATTRIBUTES_SET_UINT32, MfFfm.PTR_INT_ARGS,
                        MfFfm.guid(arena, MF_MEDIA_ENGINE_VIDEO_OUTPUT_FORMAT), DXGI_FORMAT_B8G8R8A8_UNORM,
                    ),
                )
                engine = MfFfm.out(arena) { MfFfm.call(factory, FACTORY_CREATE_INSTANCE, CREATE_INSTANCE_ARGS, 0, attributes, it) }
                val wic = MfFfm.out(arena) {
                    coCreateInstance.invokeWithArguments(
                        MfFfm.guid(arena, WicBindings.CLSID_WIC_IMAGING_FACTORY_2), MemorySegment.NULL, CLSCTX_INPROC_SERVER,
                        MfFfm.guid(arena, WicBindings.IID_WIC_IMAGING_FACTORY), it,
                    ) as Int
                }.also(held::add)

                val url = sysAllocString.invokeWithArguments(MfFfm.wide(arena, Path.of(filePath).toUri().toString())) as MemorySegment
                if (url == MemorySegment.NULL) throw OutOfMemoryError("SysAllocString")
                try {
                    MfFfm.hr(MfFfm.call(engine, ENGINE_SET_SOURCE, MfFfm.PTR_ARG, url))
                } finally {
                    sysFreeString.invokeWithArguments(url)
                }
                Engine(arena, engine, wic).use(use)
            } finally {
                engine?.let {
                    runCatching { MfFfm.call(it, ENGINE_SHUTDOWN, MfFfm.NO_ARGS) }
                    runCatching { MfFfm.release(it) }
                }
                held.asReversed().forEach { runCatching { MfFfm.release(it) } }
                notify.release()
            }
        }
    }

    /** One live engine, touched only on its session's thread. */
    inner class Engine internal constructor(
        private val arena: Arena,
        private val engine: MemorySegment,
        private val wic: MemorySegment,
    ) : MfEngineOps {
        private val pts = arena.allocate(MfFfm.LONG)
        private val cx = arena.allocate(MfFfm.INT)
        private val cy = arena.allocate(MfFfm.INT)
        private val errorSlot = arena.allocate(MfFfm.PTR)
        private val rect = arena.allocate(16L, 4L)
        private val border = arena.allocate(4L, 4L).also { it.set(MfFfm.INT, 0L, 0xFF000000.toInt()) }

        private var bitmap: MemorySegment? = null
        private var bitmapWidth = 0
        private var bitmapHeight = 0
        private var pixels: MemorySegment? = null

        fun use(block: (MfEngineOps) -> Unit) {
            try {
                block(this)
            } finally {
                bitmap?.let { runCatching { MfFfm.release(it) } }
                bitmap = null
            }
        }

        override fun play() = MfFfm.hr(MfFfm.call(engine, ENGINE_PLAY, MfFfm.NO_ARGS))

        override fun pause() = MfFfm.hr(MfFfm.call(engine, ENGINE_PAUSE, MfFfm.NO_ARGS))

        override fun seek(seconds: Double) {
            MfFfm.hr(SET_DOUBLE.invokeWithArguments(MfFfm.slot(engine, ENGINE_SET_CURRENT_TIME), engine, seconds.coerceAtLeast(0.0)) as Int)
        }

        override fun position(): Double = GET_DOUBLE.invokeWithArguments(MfFfm.slot(engine, ENGINE_GET_CURRENT_TIME), engine) as Double

        override fun duration(): Double = GET_DOUBLE.invokeWithArguments(MfFfm.slot(engine, ENGINE_GET_DURATION), engine) as Double

        override fun isEnded(): Boolean = (GET_BOOL.invokeWithArguments(MfFfm.slot(engine, ENGINE_IS_ENDED), engine) as Int) != 0

        override fun isPaused(): Boolean = (GET_BOOL.invokeWithArguments(MfFfm.slot(engine, ENGINE_IS_PAUSED), engine) as Int) != 0

        /** The engine's error as a diagnostic — `MF_MEDIA_ENGINE_ERR` and the extended `HRESULT` — or `null`. */
        override fun error(): String? {
            errorSlot.set(MfFfm.PTR, 0L, MemorySegment.NULL)
            if (MfFfm.call(engine, ENGINE_GET_ERROR, MfFfm.PTR_ARG, errorSlot) < 0) return null
            val error = errorSlot.get(MfFfm.PTR, 0L)
            if (error == MemorySegment.NULL) return null
            return try {
                val code = (GET_SHORT.invokeWithArguments(MfFfm.slot(error, MEDIA_ERROR_GET_ERROR_CODE), error) as Short).toInt()
                val extended = GET_INT.invokeWithArguments(MfFfm.slot(error, MEDIA_ERROR_GET_EXTENDED_ERROR_CODE), error) as Int
                if (code == 0) null else describeError(code, extended)
            } finally {
                MfFfm.release(error)
            }
        }

        /** `S_OK` is a new frame; `S_FALSE` (none yet) and a failure are both "nothing to copy now". */
        override fun onVideoStreamTick(): Boolean =
            MfFfm.call(engine, ENGINE_ON_VIDEO_STREAM_TICK, MfFfm.PTR_ARG, pts) == S_OK

        /**
         * `TransferVideoFrame` into the WIC bitmap (which also scales), then `CopyPixels` into the arena's
         * scratch and from there into the caller's buffer. ⚠ Either failing throws [MfException]: the session
         * counts it as a skipped frame.
         */
        override fun transferFrame(maxLongEdge: Int, buffer: (size: Int) -> ByteArray): MfEngineOps.CopiedFrame? {
            if (MfFfm.call(engine, ENGINE_GET_NATIVE_VIDEO_SIZE, MfFfm.PTR_PTR_ARGS, cx, cy) < 0) return null
            val nativeWidth = cx.get(MfFfm.INT, 0L)
            val nativeHeight = cy.get(MfFfm.INT, 0L)
            if (nativeWidth <= 0 || nativeHeight <= 0) return null
            val (width, height) = fit(nativeWidth, nativeHeight, maxLongEdge)
            val target = bitmapOf(width, height)
            rect.set(MfFfm.INT, 0L, 0)
            rect.set(MfFfm.INT, 4L, 0)
            rect.set(MfFfm.INT, 8L, width)
            rect.set(MfFfm.INT, 12L, height)
            MfFfm.hr(MfFfm.call(engine, ENGINE_TRANSFER_VIDEO_FRAME, TRANSFER_ARGS, target, MemorySegment.NULL, rect, border))
            val stride = width * 4
            val size = stride.toLong() * height
            val scratch = pixels?.takeIf { it.byteSize() == size } ?: arena.allocate(size, 8L).also { pixels = it }
            MfFfm.hr(MfFfm.call(target, BITMAP_COPY_PIXELS, COPY_PIXELS_ARGS, MemorySegment.NULL, stride, size.toInt(), scratch))
            val bytes = buffer(size.toInt())
            MemorySegment.copy(scratch, ValueLayout.JAVA_BYTE, 0L, bytes, 0, size.toInt())
            return MfEngineOps.CopiedFrame(width, height, bytes)
        }

        private fun bitmapOf(width: Int, height: Int): MemorySegment {
            bitmap?.let { if (bitmapWidth == width && bitmapHeight == height) return it }
            bitmap?.let { MfFfm.release(it) }
            bitmap = null
            // ⚠ Arena memory is only freed with the session; a size change is rare (a stream switch),
            // so the old scratch is simply left to the arena rather than a second allocator.
            pixels = null
            val created = MfFfm.out(arena) {
                MfFfm.call(wic, WIC_FACTORY_CREATE_BITMAP, CREATE_BITMAP_ARGS, width, height, MfFfm.guid(arena, GUID_WIC_PIXEL_FORMAT_32BPP_BGRA), WIC_BITMAP_CACHE_ON_LOAD, it)
            }
            bitmap = created
            bitmapWidth = width
            bitmapHeight = height
            return created
        }
    }

    companion object {
        /** The bindings, or `null` off Windows / without the media engine. ⚠ Throws without FFM. */
        val instance: MfEngineBindings? by lazy { runCatching { load() }.getOrNull() }

        private fun load(): MfEngineBindings {
            check(MfFfm.PTR.byteSize() == 8L) { "64-bit only" }
            val int = MfFfm.INT
            val ptr = MfFfm.PTR
            // ⚠ The probe for a Windows N edition without the Media Feature Pack: neither DLL is there.
            SymbolLookup.libraryLookup("mfmediaengine.dll", Arena.global())
            return MfEngineBindings(
                coInitializeEx = MfFfm.function("ole32.dll", "CoInitializeEx", FunctionDescriptor.of(int, ptr, int)),
                coUninitialize = MfFfm.function("ole32.dll", "CoUninitialize", FunctionDescriptor.ofVoid()),
                coCreateInstance = MfFfm.function("ole32.dll", "CoCreateInstance", FunctionDescriptor.of(int, ptr, ptr, int, ptr, ptr)),
                mfStartup = MfFfm.function("mfplat.dll", "MFStartup", FunctionDescriptor.of(int, int, int)),
                mfCreateAttributes = MfFfm.function("mfplat.dll", "MFCreateAttributes", FunctionDescriptor.of(int, ptr, int)),
                sysAllocString = MfFfm.function("oleaut32.dll", "SysAllocString", FunctionDescriptor.of(ptr, ptr)),
                sysFreeString = MfFfm.function("oleaut32.dll", "SysFreeString", FunctionDescriptor.ofVoid(ptr)),
            )
        }

        /** [width] × [height] scaled down, keeping its shape, until the long edge is at most [maxLongEdge]; even sizes. */
        internal fun fit(width: Int, height: Int, maxLongEdge: Int): Pair<Int, Int> {
            val long = maxOf(width, height)
            if (long <= maxLongEdge) return width to height
            val scale = maxLongEdge.toDouble() / long
            return maxOf(2, (width * scale).toInt() and 1.inv()) to maxOf(2, (height * scale).toInt() and 1.inv())
        }

        /** `MF_MEDIA_ENGINE_ERR` by name, with the `HRESULT` the engine gave. */
        internal fun describeError(code: Int, hresult: Int): String {
            val name = when (code) {
                1 -> "ABORTED"
                2 -> "NETWORK"
                3 -> "DECODE"
                4 -> "SRC_NOT_SUPPORTED"
                5 -> "ENCRYPTED"
                else -> "ERR_$code"
            }
            return "MF_MEDIA_ENGINE_ERR_$name (HRESULT 0x%08X)".format(hresult)
        }

        private val linker = Linker.nativeLinker()
        private val GET_DOUBLE = linker.downcallHandle(FunctionDescriptor.of(ValueLayout.JAVA_DOUBLE, MfFfm.PTR))
        private val SET_DOUBLE = linker.downcallHandle(FunctionDescriptor.of(MfFfm.INT, MfFfm.PTR, ValueLayout.JAVA_DOUBLE))
        private val GET_BOOL = linker.downcallHandle(FunctionDescriptor.of(MfFfm.INT, MfFfm.PTR))
        private val GET_INT = GET_BOOL
        private val GET_SHORT = linker.downcallHandle(FunctionDescriptor.of(ValueLayout.JAVA_SHORT, MfFfm.PTR))
        private val CREATE_INSTANCE_ARGS = MfFfm.method(MfFfm.INT, MfFfm.PTR, MfFfm.PTR)
        private val TRANSFER_ARGS = MfFfm.method(MfFfm.PTR, MfFfm.PTR, MfFfm.PTR, MfFfm.PTR)
        private val CREATE_BITMAP_ARGS = MfFfm.method(MfFfm.INT, MfFfm.INT, MfFfm.PTR, MfFfm.INT, MfFfm.PTR)
        private val COPY_PIXELS_ARGS = MfFfm.method(MfFfm.PTR, MfFfm.INT, MfFfm.INT, MfFfm.PTR)

        private const val S_OK = 0
        private const val COINIT_MULTITHREADED = 0
        private const val CLSCTX_INPROC_SERVER = 1
        private const val MF_VERSION = 0x00020070
        private const val MFSTARTUP_FULL = 0
        private const val DXGI_FORMAT_B8G8R8A8_UNORM = 87
        private const val WIC_BITMAP_CACHE_ON_LOAD = 2

        internal const val CLSID_MF_MEDIA_ENGINE_CLASS_FACTORY = "B44392DA-499B-446B-A4CB-005FEAD0E6D5"
        internal const val IID_IMF_MEDIA_ENGINE_CLASS_FACTORY = "4D645ACE-26AA-4688-9BE1-DF3516990B93"
        internal const val MF_MEDIA_ENGINE_CALLBACK = "C60381B8-83A4-41F8-A3D0-DE05076849A9"
        internal const val MF_MEDIA_ENGINE_VIDEO_OUTPUT_FORMAT = "5066893C-8CF9-42BC-8B8A-472212E52726"
        internal const val GUID_WIC_PIXEL_FORMAT_32BPP_BGRA = "6FDDC324-4E03-4BFE-B185-3D77768DC90F"

        // IMFAttributes: … SetString 25, SetBlob 26, SetUnknown 27.
        private const val ATTRIBUTES_SET_UNKNOWN = 27

        // IMFMediaEngineClassFactory: IUnknown (0–2), CreateInstance 3.
        private const val FACTORY_CREATE_INSTANCE = 3

        // IMFMediaEngine: IUnknown (0–2), GetError 3, SetErrorCode 4, SetSourceElements 5, SetSource 6,
        // GetCurrentSource 7, GetNetworkState 8, GetPreload 9, SetPreload 10, GetBuffered 11, Load 12,
        // CanPlayType 13, GetReadyState 14, IsSeeking 15, GetCurrentTime 16, SetCurrentTime 17,
        // GetStartTime 18, GetDuration 19, IsPaused 20, GetDefaultPlaybackRate 21,
        // SetDefaultPlaybackRate 22, GetPlaybackRate 23, SetPlaybackRate 24, GetPlayed 25,
        // GetSeekable 26, IsEnded 27, GetAutoPlay 28, SetAutoPlay 29, GetLoop 30, SetLoop 31, Play 32,
        // Pause 33, GetMuted 34, SetMuted 35, GetVolume 36, SetVolume 37, HasVideo 38, HasAudio 39,
        // GetNativeVideoSize 40, GetVideoAspectRatio 41, Shutdown 42, TransferVideoFrame 43,
        // OnVideoStreamTick 44.
        private const val ENGINE_GET_ERROR = 3
        private const val ENGINE_SET_SOURCE = 6
        private const val ENGINE_GET_CURRENT_TIME = 16
        private const val ENGINE_SET_CURRENT_TIME = 17
        private const val ENGINE_GET_DURATION = 19
        private const val ENGINE_IS_PAUSED = 20
        private const val ENGINE_IS_ENDED = 27
        private const val ENGINE_PLAY = 32
        private const val ENGINE_PAUSE = 33
        private const val ENGINE_GET_NATIVE_VIDEO_SIZE = 40
        private const val ENGINE_SHUTDOWN = 42
        private const val ENGINE_TRANSFER_VIDEO_FRAME = 43
        private const val ENGINE_ON_VIDEO_STREAM_TICK = 44

        // IMFMediaError: IUnknown (0–2), GetErrorCode 3, GetExtendedErrorCode 4.
        private const val MEDIA_ERROR_GET_ERROR_CODE = 3
        private const val MEDIA_ERROR_GET_EXTENDED_ERROR_CODE = 4

        // IWICImagingFactory: … CreateBitmap 17. IWICBitmapSource: GetSize 3 … CopyPixels 7.
        private const val WIC_FACTORY_CREATE_BITMAP = 17
        private const val BITMAP_COPY_PIXELS = 7
    }
}

/**
 * The `IMFMediaEngineNotify` the engine requires, written in Kotlin: a 16-byte COM object (its vtable
 * pointer and nothing else) whose four methods are FFM upcalls shared by every instance, looked up by
 * the object's address.
 *
 * ⚠ It only records: an `ERROR` event's code goes to [MfVideoSession.pendingError], read on the session
 * thread. Calling back into the engine from here could deadlock it, so nothing does.
 *
 * ⚠⚠ An upcall must never throw — an exception through a native frame ends the process — so every
 * method catches everything and answers a plain `HRESULT`.
 */
internal class MfEngineNotify private constructor(
    private val arena: Arena,
    val pointer: MemorySegment,
    private val session: MfVideoSession,
) {
    private val references = AtomicInteger(1)

    /** Drops our own reference; the memory goes with the last one. */
    fun release() = releaseOne()

    private fun releaseOne(): Int {
        val left = references.decrementAndGet()
        if (left == 0) {
            LIVE.remove(pointer.address())
            session.notifyReleased = true
            // ⚠ After the last reference nothing may call in, so the object's memory can go.
            arena.close()
        }
        return left
    }

    companion object {
        private val LIVE = ConcurrentHashMap<Long, MfEngineNotify>()

        fun create(session: MfVideoSession): MfEngineNotify {
            val arena = Arena.ofShared()
            val pointer = arena.allocate(16L, 8L)
            pointer.set(MfFfm.PTR, 0L, VTABLE)
            return MfEngineNotify(arena, pointer, session).also { LIVE[pointer.address()] = it }
        }

        private fun of(self: MemorySegment): MfEngineNotify? = LIVE[self.address()]

        @JvmStatic
        fun queryInterface(self: MemorySegment, iid: MemorySegment, out: MemorySegment): Int = try {
            val slot = out.reinterpret(8L)
            val wanted = iid.reinterpret(16L)
            val known = of(self)
            if (known != null && (matches(wanted, IID_IUNKNOWN) || matches(wanted, IID_IMF_MEDIA_ENGINE_NOTIFY))) {
                known.references.incrementAndGet()
                slot.set(MfFfm.PTR, 0L, self)
                0
            } else {
                slot.set(MfFfm.PTR, 0L, MemorySegment.NULL)
                E_NOINTERFACE
            }
        } catch (_: Throwable) {
            E_NOINTERFACE
        }

        @JvmStatic
        fun addRef(self: MemorySegment): Int = try {
            of(self)?.references?.incrementAndGet() ?: 1
        } catch (_: Throwable) {
            1
        }

        @JvmStatic
        fun release(self: MemorySegment): Int = try {
            of(self)?.releaseOne() ?: 0
        } catch (_: Throwable) {
            0
        }

        @JvmStatic
        fun eventNotify(self: MemorySegment, event: Int, param1: Long, param2: Int): Int {
            try {
                if (event == EVENT_ERROR) {
                    of(self)?.session?.pendingError?.compareAndSet(null, MfEngineBindings.describeError(param1.toInt(), param2))
                }
            } catch (_: Throwable) {
            }
            return 0
        }

        private fun matches(iid: MemorySegment, text: String): Boolean = Arena.ofConfined().use { scratch ->
            iid.mismatch(MfFfm.guid(scratch, text)) == -1L
        }

        /** The shared vtable: QueryInterface, AddRef, Release, EventNotify. Lives for the process. */
        private val VTABLE: MemorySegment by lazy {
            val linker = Linker.nativeLinker()
            val lookup = MethodHandles.lookup()
            val ptr = MfFfm.PTR
            val int = MfFfm.INT
            val owner = Companion::class.java
            fun stub(name: String, type: MethodType, descriptor: FunctionDescriptor): MemorySegment =
                linker.upcallStub(lookup.findVirtual(owner, name, type).bindTo(Companion), descriptor, Arena.global())
            val seg = MemorySegment::class.java
            val table = Arena.global().allocate(ptr.byteSize() * 4, 8L)
            table.setAtIndex(ptr, 0L, stub("queryInterface", MethodType.methodType(Int::class.javaPrimitiveType, seg, seg, seg), FunctionDescriptor.of(int, ptr, ptr, ptr)))
            table.setAtIndex(ptr, 1L, stub("addRef", MethodType.methodType(Int::class.javaPrimitiveType, seg), FunctionDescriptor.of(int, ptr)))
            table.setAtIndex(ptr, 2L, stub("release", MethodType.methodType(Int::class.javaPrimitiveType, seg), FunctionDescriptor.of(int, ptr)))
            table.setAtIndex(
                ptr, 3L,
                stub(
                    "eventNotify",
                    MethodType.methodType(Int::class.javaPrimitiveType, seg, Int::class.javaPrimitiveType, Long::class.javaPrimitiveType, Int::class.javaPrimitiveType),
                    FunctionDescriptor.of(int, ptr, int, ValueLayout.JAVA_LONG, int),
                ),
            )
            table
        }

        private const val E_NOINTERFACE = 0x80004002.toInt()
        private const val EVENT_ERROR = 5
        private const val IID_IUNKNOWN = "00000000-0000-0000-C000-000000000046"
        private const val IID_IMF_MEDIA_ENGINE_NOTIFY = "FEE7C112-E776-42B5-9BBF-0048524E2BD5"
    }
}
