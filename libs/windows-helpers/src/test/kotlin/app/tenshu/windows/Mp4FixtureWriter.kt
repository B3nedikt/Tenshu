package app.tenshu.windows

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.invoke.MethodHandle

/**
 * How [Mp4Fixtures]' videos were made: Windows' own Media Foundation sink writer, so no tool outside
 * the OS was needed. Run by [Mp4FixtureRegeneration] only when asked.
 *
 * The picture is built to pin what a poster test needs, and nothing else: [WIDTH] × [HEIGHT] (40 is not
 * a multiple of 16, so the decoder pads and the display aperture must crop), [FRAMES] frames at [FPS]
 * with a key frame every [GOP] — so 0 s and 1 s are sync frames and nothing between them is. The
 * top half is red for the first second and green for the second; the bottom half is blue throughout,
 * so a flipped or turned frame cannot pass for an upright one. The input is NV12, top-down by
 * definition, so the writer's row order cannot hide a reader's.
 */
internal object Mp4FixtureWriter {

    const val WIDTH = 64
    const val HEIGHT = 40
    const val FPS = 10
    const val FRAMES = 20
    const val GOP = 10

    const val H264 = "34363248-0000-0010-8000-00AA00389B71"
    const val HEVC = "43564548-0000-0010-8000-00AA00389B71"

    private const val NV12 = "3231564E-0000-0010-8000-00AA00389B71"
    private const val MF_MT_AVG_BITRATE = "20332624-FB0D-4D9E-BD0D-CBF6786C102E"
    private const val MF_MT_INTERLACE_MODE = "E2724BB8-E676-4806-B4B2-A8D6EFB44CCD"
    private const val MF_MT_FRAME_RATE = "C459A2E8-3D2C-4E44-B132-FEE5156C7BB0"
    private const val MF_MT_PIXEL_ASPECT_RATIO = "C6376A1E-8D0A-4027-BE45-6D9A0AD39BB6"
    private const val MF_MT_MAX_KEYFRAME_SPACING = "C16EB52B-73A1-476F-8D62-839D6A020652"
    private const val CODECAPI_AV_ENC_MPV_GOP_SIZE = "95F31B26-95A4-41AA-9303-246A7FC6EEF1"
    private const val PROGRESSIVE = 2

    // IMFAttributes.SetUINT64 22; IMFSinkWriter: AddStream 3, SetInputMediaType 4, BeginWriting 5,
    // WriteSample 6, Finalize 11; IMFMediaBuffer: Lock 3, Unlock 4, SetCurrentLength 6;
    // IMFSample: SetSampleTime 36, SetSampleDuration 38, AddBuffer 42.
    private const val SET_UINT64 = 22
    private const val ADD_STREAM = 3
    private const val SET_INPUT_MEDIA_TYPE = 4
    private const val BEGIN_WRITING = 5
    private const val WRITE_SAMPLE = 6
    private const val FINALIZE = 11
    private const val SET_CURRENT_LENGTH = 6
    private const val SET_SAMPLE_TIME = 36
    private const val SET_SAMPLE_DURATION = 38
    private const val ADD_BUFFER = 42

    /** BT.601 limited-range Y, U, V of the three colours. */
    private val RED = intArrayOf(81, 90, 240)
    private val GREEN = intArrayOf(145, 54, 34)
    private val BLUE = intArrayOf(41, 240, 110)

    fun write(target: java.io.File, subtype: String) {
        check(MfVideoFrameExtractor.isAvailable()) { "Media Foundation is not available here" }
        val int = MfFfm.INT
        val ptr = MfFfm.PTR
        val sinkWriterFromUrl = MfFfm.function("mfreadwrite.dll", "MFCreateSinkWriterFromURL", FunctionDescriptor.of(int, ptr, ptr, ptr, ptr))
        val createMediaType = MfFfm.function("mfplat.dll", "MFCreateMediaType", FunctionDescriptor.of(int, ptr))
        val createAttributes = MfFfm.function("mfplat.dll", "MFCreateAttributes", FunctionDescriptor.of(int, ptr, int))
        val createMemoryBuffer = MfFfm.function("mfplat.dll", "MFCreateMemoryBuffer", FunctionDescriptor.of(int, int, ptr))
        val createSample = MfFfm.function("mfplat.dll", "MFCreateSample", FunctionDescriptor.of(int, ptr))
        val longArg = MfFfm.method(MfFfm.LONG)
        val intArg = MfFfm.method(int)
        val ptrLongArgs = MfFfm.method(ptr, MfFfm.LONG)

        target.delete()
        Arena.ofConfined().use { arena ->
            val held = ArrayList<MemorySegment>()
            fun create(handle: MethodHandle, vararg arguments: Any): MemorySegment =
                MfFfm.out(arena) { handle.invokeWithArguments(*arguments, it) as Int }.also(held::add)
            fun setGuid(on: MemorySegment, key: String, value: String) =
                MfFfm.hr(MfFfm.call(on, MfFfm.ATTRIBUTES_SET_GUID, MfFfm.PTR_PTR_ARGS, MfFfm.guid(arena, key), MfFfm.guid(arena, value)))
            fun setInt(on: MemorySegment, key: String, value: Int) =
                MfFfm.hr(MfFfm.call(on, MfFfm.ATTRIBUTES_SET_UINT32, MfFfm.PTR_INT_ARGS, MfFfm.guid(arena, key), value))
            fun setPair(on: MemorySegment, key: String, high: Int, low: Int) =
                MfFfm.hr(MfFfm.call(on, SET_UINT64, ptrLongArgs, MfFfm.guid(arena, key), (high.toLong() shl 32) or low.toLong()))
            fun describe(type: MemorySegment, format: String) {
                setGuid(type, MfBindings.MF_MT_MAJOR_TYPE, MfBindings.MF_MEDIA_TYPE_VIDEO)
                setGuid(type, MfBindings.MF_MT_SUBTYPE, format)
                setInt(type, MF_MT_INTERLACE_MODE, PROGRESSIVE)
                setPair(type, MfBindings.MF_MT_FRAME_SIZE, WIDTH, HEIGHT)
                setPair(type, MF_MT_FRAME_RATE, FPS, 1)
                setPair(type, MF_MT_PIXEL_ASPECT_RATIO, 1, 1)
            }
            try {
                val writer = create(sinkWriterFromUrl, MfFfm.wide(arena, target.absolutePath), MemorySegment.NULL, MemorySegment.NULL)
                val output = create(createMediaType)
                describe(output, subtype)
                setInt(output, MF_MT_AVG_BITRATE, 300_000)
                setInt(output, MF_MT_MAX_KEYFRAME_SPACING, GOP)
                val index = arena.allocate(int)
                MfFfm.hr(MfFfm.call(writer, ADD_STREAM, MfFfm.PTR_PTR_ARGS, output, index))
                val stream = index.get(int, 0L)

                val input = create(createMediaType)
                describe(input, NV12)
                setInt(input, MfBindings.MF_MT_DEFAULT_STRIDE, WIDTH)
                // MFCreateAttributes takes its out-pointer FIRST, unlike the rest.
                val encoding = MfFfm.out(arena) { createAttributes.invokeWithArguments(it, 1) as Int }.also(held::add)
                setInt(encoding, CODECAPI_AV_ENC_MPV_GOP_SIZE, GOP)
                MfFfm.hr(MfFfm.call(writer, SET_INPUT_MEDIA_TYPE, MfFfm.INT_PTR_PTR_ARGS, stream, input, encoding))
                MfFfm.hr(MfFfm.call(writer, BEGIN_WRITING, MfFfm.NO_ARGS))

                val frameBytes = WIDTH * HEIGHT * 3 / 2
                for (frame in 0 until FRAMES) {
                    val buffer = MfFfm.out(arena) { createMemoryBuffer.invokeWithArguments(frameBytes, it) as Int }
                    val sample = MfFfm.out(arena) { createSample.invokeWithArguments(it) as Int }
                    try {
                        val data = arena.allocate(ptr)
                        MfFfm.hr(MfFfm.call(buffer, MfBindings.BUFFER_LOCK, MfFfm.PTR_PTR_PTR_ARGS, data, MemorySegment.NULL, MemorySegment.NULL))
                        try {
                            nv12(frame, data.get(ptr, 0L).reinterpret(frameBytes.toLong()))
                        } finally {
                            MfFfm.call(buffer, MfBindings.BUFFER_UNLOCK, MfFfm.NO_ARGS)
                        }
                        MfFfm.hr(MfFfm.call(buffer, SET_CURRENT_LENGTH, intArg, frameBytes))
                        MfFfm.hr(MfFfm.call(sample, ADD_BUFFER, MfFfm.PTR_ARG, buffer))
                        val duration = 10_000_000L / FPS
                        MfFfm.hr(MfFfm.call(sample, SET_SAMPLE_TIME, longArg, frame * duration))
                        MfFfm.hr(MfFfm.call(sample, SET_SAMPLE_DURATION, longArg, duration))
                        MfFfm.hr(MfFfm.call(writer, WRITE_SAMPLE, MfFfm.INT_PTR_ARGS, stream, sample))
                    } finally {
                        MfFfm.release(sample)
                        MfFfm.release(buffer)
                    }
                }
                MfFfm.hr(MfFfm.call(writer, FINALIZE, MfFfm.NO_ARGS))
            } finally {
                held.asReversed().forEach { runCatching { MfFfm.release(it) } }
            }
        }
    }

    private fun nv12(frame: Int, into: MemorySegment) {
        val top = if (frame < FPS) RED else GREEN
        for (y in 0 until HEIGHT) {
            val colour = if (y < HEIGHT / 2) top else BLUE
            for (x in 0 until WIDTH) into.set(java.lang.foreign.ValueLayout.JAVA_BYTE, (y * WIDTH + x).toLong(), colour[0].toByte())
        }
        val chroma = (WIDTH * HEIGHT).toLong()
        for (row in 0 until HEIGHT / 2) {
            val colour = if (row * 2 < HEIGHT / 2) top else BLUE
            for (pair in 0 until WIDTH / 2) {
                val at = chroma + row * WIDTH + pair * 2
                into.set(java.lang.foreign.ValueLayout.JAVA_BYTE, at, colour[1].toByte())
                into.set(java.lang.foreign.ValueLayout.JAVA_BYTE, at + 1, colour[2].toByte())
            }
        }
    }
}
