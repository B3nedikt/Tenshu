package app.tenshu.windows

import app.tenshu.windows.MfVideoFrameExtractor.Decode
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

/**
 * Encodes packed I420 frames into an H.264 MP4 **in memory** — the Windows half of the `MOTION`
 * class's encode (`photos-video-support.md` §17), the twin of Android's `MediaCodec` + `MediaMuxer`.
 * Media Foundation's sink writer drives the H.264 encoder Windows ships (the software MFT: hardware
 * transforms are left off, so every PC produces the same stream) into the MPEG-4 sink, which writes
 * to a memory IStream — never a file: the frames are decrypted user content, and so is the clip.
 * The stream is overwritten with zeros before it is released.
 *
 * ⚠⚠ **SHCreateMemStream, not CreateStreamOnHGlobal.** Media Foundation's IStream wrapper takes
 * its capabilities from the stream's Stat mode, and an HGLOBAL stream reports itself read-only:
 * the wrapper then says *readable, seekable* (5) and the MPEG-4 sink's BeginWriting fails with
 * `E_INVALIDARG`. A shell memory stream reports *writable* (7). Found by probing, recorded in §17.2.
 *
 * The stream is fixed to what every player the class meets decodes (§17.3): **Main profile**, the
 * level the encoder picks for the size (≤ 3.0 at a tile's 256 px — pinned by `MfH264Mp4WriterTest`),
 * progressive 8-bit 4:2:0, **no B-frames**, one key frame for the whole clip (the loop's only seek
 * point, as Android's `KEY_I_FRAME_INTERVAL` of 10 s gives), unconstrained VBR around the requested
 * mean bitrate, no audio track.
 *
 * Same threading and failure rules as [MfVideoFrameExtractor]: the work runs on its MTA worker,
 * bounded by a timeout; the answer is a [Decode] — `OutOfTime` past it, `TryLater` for out of memory,
 * `Failed` for anything the encoder or sink refused (a bad argument included).
 */
object MfH264Mp4Writer {

    /** One packed I420 frame — Y, then U, then V, each plane's rows tight — at [presentationUs] from the clip's start. */
    class I420Frame(val data: ByteArray, val presentationUs: Long)

    /**
     * The MP4 of [frames] at [width] × [height] (both even), declared at [frameRate] fps, encoded
     * around [bitrateBps]. Each frame lasts until the next one's time; the last lasts
     * `1 / frameRate`.
     */
    fun encode(
        frames: List<I420Frame>,
        width: Int,
        height: Int,
        frameRate: Int,
        bitrateBps: Int,
        timeoutMs: Long = MfVideoFrameExtractor.DEFAULT_TIMEOUT_MS,
    ): Decode<ByteArray> {
        // ⚠ A bad argument is Failed, never a throw: a caller may read a throw as "not now" and retry it.
        if (width <= 0 || height <= 0 || width % 2 != 0 || height % 2 != 0 || frameRate <= 0 || bitrateBps <= 0) return Decode.Failed
        val frameBytes = width * height * 3 / 2
        if (frames.isEmpty() || frames.any { it.data.size != frameBytes }) return Decode.Failed
        val b = MfVideoFrameExtractor.bindings()
            ?: return if (MfVideoFrameExtractor.availability() == MfVideoFrameExtractor.Availability.NOT_NOW) {
                Decode.TryLater
            } else {
                Decode.Failed
            }
        return b.onWorker<Decode<ByteArray>>(timeoutMs, timedOut = Decode.OutOfTime) { stop ->
            try {
                Decode.Done(b.writeMp4(frames, width, height, frameRate, bitrateBps, stop))
            } catch (e: Throwable) {
                MfVideoFrameExtractor.failure(e)
            }
        }
    }

    private fun MfBindings.writeMp4(
        frames: List<I420Frame>,
        width: Int,
        height: Int,
        frameRate: Int,
        bitrateBps: Int,
        stop: () -> Boolean,
    ): ByteArray = Arena.ofConfined().use { arena ->
        val f = functions
        val held = ArrayList<MemorySegment>()
        val stream = f.shCreateMemStream.invokeWithArguments(MemorySegment.NULL, 0) as MemorySegment
        if (stream == MemorySegment.NULL) throw MfException(MfBindings.E_OUTOFMEMORY)
        try {
            val byteStream = MfFfm.out(arena) { f.mfCreateByteStreamOnStream.invokeWithArguments(stream, it) as Int }.also(held::add)
            val attributes = MfFfm.out(arena) { f.mfCreateAttributes.invokeWithArguments(it, 3) as Int }.also(held::add)
            // No URL to take the container from, so it is named.
            setGuid(arena, attributes, MF_TRANSCODE_CONTAINERTYPE, MF_TRANSCODE_CONTAINERTYPE_MPEG4)
            setInt(arena, attributes, MF_SINK_WRITER_DISABLE_THROTTLING, 1)
            setInt(arena, attributes, MF_READWRITE_ENABLE_HARDWARE_TRANSFORMS, 0)
            val writer = MfFfm.out(arena) {
                f.mfCreateSinkWriterFromUrl.invokeWithArguments(MemorySegment.NULL, byteStream, attributes, it) as Int
            }.also(held::add)

            val output = MfFfm.out(arena) { f.mfCreateMediaType.invokeWithArguments(it) as Int }.also(held::add)
            describe(arena, output, MF_VIDEO_FORMAT_H264, width, height, frameRate)
            setInt(arena, output, MF_MT_AVG_BITRATE, bitrateBps)
            setInt(arena, output, MF_MT_MPEG2_PROFILE, H264_PROFILE_MAIN)
            val index = arena.allocate(MfFfm.INT)
            MfFfm.hr(MfFfm.call(writer, WRITER_ADD_STREAM, MfFfm.PTR_PTR_ARGS, output, index))
            val streamIndex = index.get(MfFfm.INT, 0L)

            val input = MfFfm.out(arena) { f.mfCreateMediaType.invokeWithArguments(it) as Int }.also(held::add)
            describe(arena, input, MF_VIDEO_FORMAT_I420, width, height, frameRate)
            setInt(arena, input, MfBindings.MF_MT_DEFAULT_STRIDE, width)
            val encoding = MfFfm.out(arena) { f.mfCreateAttributes.invokeWithArguments(it, 4) as Int }.also(held::add)
            setInt(arena, encoding, CODECAPI_AV_ENC_COMMON_RATE_CONTROL_MODE, RATE_CONTROL_UNCONSTRAINED_VBR)
            setInt(arena, encoding, CODECAPI_AV_ENC_COMMON_MEAN_BIT_RATE, bitrateBps)
            setInt(arena, encoding, CODECAPI_AV_ENC_MPV_GOP_SIZE, frames.size + GOP_SLACK)
            setInt(arena, encoding, CODECAPI_AV_ENC_MPV_DEFAULT_B_PICTURE_COUNT, 0)
            MfFfm.hr(MfFfm.call(writer, WRITER_SET_INPUT_MEDIA_TYPE, MfFfm.INT_PTR_PTR_ARGS, streamIndex, input, encoding))
            MfFfm.hr(MfFfm.call(writer, WRITER_BEGIN_WRITING, MfFfm.NO_ARGS))

            val frameBytes = width * height * 3 / 2
            val lastDurationUs = 1_000_000L / frameRate
            for ((i, frame) in frames.withIndex()) {
                if (stop()) throw MfException(MfBindings.E_ABORT)
                val durationUs = if (i + 1 < frames.size) {
                    (frames[i + 1].presentationUs - frame.presentationUs).coerceAtLeast(1L)
                } else {
                    lastDurationUs
                }
                writeSample(arena, writer, streamIndex, frame, frameBytes, durationUs)
            }
            MfFfm.hr(MfFfm.call(writer, WRITER_FINALIZE, MfFfm.NO_ARGS))
            // The sink is done with the stream once finalized; let go of it before reading it back.
            held.asReversed().forEach { runCatching { MfFfm.release(it) } }
            held.clear()
            readBack(arena, stream)
        } finally {
            held.asReversed().forEach { runCatching { MfFfm.release(it) } }
            runCatching { zero(arena, stream) }
            runCatching { MfFfm.release(stream) }
        }
    }

    private fun MfBindings.writeSample(
        arena: Arena,
        writer: MemorySegment,
        streamIndex: Int,
        frame: I420Frame,
        frameBytes: Int,
        durationUs: Long,
    ) {
        val buffer = MfFfm.out(arena) { functions.mfCreateMemoryBuffer.invokeWithArguments(frameBytes, it) as Int }
        try {
            val sample = MfFfm.out(arena) { functions.mfCreateSample.invokeWithArguments(it) as Int }
            try {
                val data = arena.allocate(MfFfm.PTR)
                MfFfm.hr(MfFfm.call(buffer, MfBindings.BUFFER_LOCK, MfFfm.PTR_PTR_PTR_ARGS, data, MemorySegment.NULL, MemorySegment.NULL))
                try {
                    MemorySegment.copy(MemorySegment.ofArray(frame.data), 0L, data.get(MfFfm.PTR, 0L).reinterpret(frameBytes.toLong()), 0L, frameBytes.toLong())
                } finally {
                    MfFfm.call(buffer, MfBindings.BUFFER_UNLOCK, MfFfm.NO_ARGS)
                }
                MfFfm.hr(MfFfm.call(buffer, BUFFER_SET_CURRENT_LENGTH, INT_ARG, frameBytes))
                MfFfm.hr(MfFfm.call(sample, SAMPLE_ADD_BUFFER, MfFfm.PTR_ARG, buffer))
                MfFfm.hr(MfFfm.call(sample, SAMPLE_SET_SAMPLE_TIME, LONG_ARG, frame.presentationUs * 10))
                MfFfm.hr(MfFfm.call(sample, SAMPLE_SET_SAMPLE_DURATION, LONG_ARG, durationUs * 10))
                MfFfm.hr(MfFfm.call(writer, WRITER_WRITE_SAMPLE, MfFfm.INT_PTR_ARGS, streamIndex, sample))
            } finally {
                MfFfm.release(sample)
            }
        } finally {
            MfFfm.release(buffer)
        }
    }

    /** The stream's whole content, read from its start. */
    private fun readBack(arena: Arena, stream: MemorySegment): ByteArray {
        val size = sizeOf(arena, stream)
        if (size <= 0L || size > MAX_CLIP_BYTES) throw MfException(MfFfm.E_FAIL)
        MfFfm.hr(MfFfm.call(stream, STREAM_SEEK, SEEK_ARGS, 0L, STREAM_SEEK_SET, MemorySegment.NULL))
        val native = arena.allocate(size)
        val read = arena.allocate(MfFfm.INT)
        MfFfm.hr(MfFfm.call(stream, STREAM_READ, READ_WRITE_ARGS, native, size.toInt(), read))
        if (read.get(MfFfm.INT, 0L).toLong() != size) throw MfException(MfFfm.E_FAIL)
        val bytes = ByteArray(size.toInt())
        MemorySegment.copy(native, ValueLayout.JAVA_BYTE, 0L, bytes, 0, bytes.size)
        native.fill(0.toByte())
        return bytes
    }

    /** Overwrites the stream's content with zeros — the clip is derived from decrypted content. */
    private fun zero(arena: Arena, stream: MemorySegment) {
        val size = sizeOf(arena, stream)
        if (size <= 0L) return
        MfFfm.hr(MfFfm.call(stream, STREAM_SEEK, SEEK_ARGS, 0L, STREAM_SEEK_SET, MemorySegment.NULL))
        val zeros = arena.allocate(ZERO_CHUNK.toLong())
        var left = size
        val written = arena.allocate(MfFfm.INT)
        while (left > 0) {
            val count = minOf(left, ZERO_CHUNK.toLong()).toInt()
            MfFfm.hr(MfFfm.call(stream, STREAM_WRITE, READ_WRITE_ARGS, zeros, count, written))
            left -= count
        }
    }

    private fun sizeOf(arena: Arena, stream: MemorySegment): Long {
        val position = arena.allocate(MfFfm.LONG)
        MfFfm.hr(MfFfm.call(stream, STREAM_SEEK, SEEK_ARGS, 0L, STREAM_SEEK_END, position))
        return position.get(MfFfm.LONG, 0L)
    }

    private fun describe(arena: Arena, type: MemorySegment, subtype: String, width: Int, height: Int, frameRate: Int) {
        setGuid(arena, type, MfBindings.MF_MT_MAJOR_TYPE, MfBindings.MF_MEDIA_TYPE_VIDEO)
        setGuid(arena, type, MfBindings.MF_MT_SUBTYPE, subtype)
        setInt(arena, type, MF_MT_INTERLACE_MODE, MF_VIDEO_INTERLACE_PROGRESSIVE)
        setPair(arena, type, MfBindings.MF_MT_FRAME_SIZE, width, height)
        setPair(arena, type, MF_MT_FRAME_RATE, frameRate, 1)
        setPair(arena, type, MF_MT_PIXEL_ASPECT_RATIO, 1, 1)
    }

    private fun setGuid(arena: Arena, on: MemorySegment, key: String, value: String) =
        MfFfm.hr(MfFfm.call(on, MfFfm.ATTRIBUTES_SET_GUID, MfFfm.PTR_PTR_ARGS, MfFfm.guid(arena, key), MfFfm.guid(arena, value)))

    private fun setInt(arena: Arena, on: MemorySegment, key: String, value: Int) =
        MfFfm.hr(MfFfm.call(on, MfFfm.ATTRIBUTES_SET_UINT32, MfFfm.PTR_INT_ARGS, MfFfm.guid(arena, key), value))

    private fun setPair(arena: Arena, on: MemorySegment, key: String, high: Int, low: Int) =
        MfFfm.hr(MfFfm.call(on, ATTRIBUTES_SET_UINT64, PTR_LONG_ARGS, MfFfm.guid(arena, key), (high.toLong() shl 32) or (low.toLong() and 0xFFFFFFFFL)))

    private val LONG_ARG = MfFfm.method(MfFfm.LONG)
    private val INT_ARG = MfFfm.method(MfFfm.INT)
    private val PTR_LONG_ARGS = MfFfm.method(MfFfm.PTR, MfFfm.LONG)
    private val SEEK_ARGS = MfFfm.method(MfFfm.LONG, MfFfm.INT, MfFfm.PTR)
    private val READ_WRITE_ARGS = MfFfm.method(MfFfm.PTR, MfFfm.INT, MfFfm.PTR)

    /** Frames past the clip's own count in the GOP — so the clip's first frame is its only key frame. */
    private const val GOP_SLACK = 12

    /** A written clip larger than this is not a clip: 64 MiB, far past any `MOTION` cap. */
    private const val MAX_CLIP_BYTES = 64L shl 20

    private const val ZERO_CHUNK = 64 * 1024

    // eAVEncH264VProfile_Main; eAVEncCommonRateControlMode_UnconstrainedVBR; MFVideoInterlace_Progressive.
    internal const val H264_PROFILE_MAIN = 77
    private const val RATE_CONTROL_UNCONSTRAINED_VBR = 2
    private const val MF_VIDEO_INTERLACE_PROGRESSIVE = 2
    private const val STREAM_SEEK_SET = 0
    private const val STREAM_SEEK_END = 2

    // Keys and values (mfapi.h, mfreadwrite.h, mfidl.h, codecapi.h).
    private const val MF_TRANSCODE_CONTAINERTYPE = "150FF23F-4ABC-478B-AC4F-E1916FBA1CCA"
    private const val MF_TRANSCODE_CONTAINERTYPE_MPEG4 = "DC6CD05D-B9D0-40EF-BD35-FA622C1AB28A"
    private const val MF_SINK_WRITER_DISABLE_THROTTLING = "08B845D8-2B74-4AFE-9D53-BE16D2D5AE4F"
    private const val MF_READWRITE_ENABLE_HARDWARE_TRANSFORMS = "A634A91C-822B-41B9-A494-4DE4643612B0"
    private const val MF_MT_AVG_BITRATE = "20332624-FB0D-4D9E-BD0D-CBF6786C102E"
    private const val MF_MT_INTERLACE_MODE = "E2724BB8-E676-4806-B4B2-A8D6EFB44CCD"
    private const val MF_MT_FRAME_RATE = "C459A2E8-3D2C-4E44-B132-FEE5156C7BB0"
    private const val MF_MT_PIXEL_ASPECT_RATIO = "C6376A1E-8D0A-4027-BE45-6D9A0AD39BB6"
    private const val MF_MT_MPEG2_PROFILE = "AD76A80B-2D5C-4E0B-B375-64E520137036"
    private const val MF_VIDEO_FORMAT_H264 = "34363248-0000-0010-8000-00AA00389B71"
    private const val MF_VIDEO_FORMAT_I420 = "30323449-0000-0010-8000-00AA00389B71"
    private const val CODECAPI_AV_ENC_COMMON_RATE_CONTROL_MODE = "1C0608E9-370C-4710-8A58-CB6181C42423"
    private const val CODECAPI_AV_ENC_COMMON_MEAN_BIT_RATE = "F7222374-2144-4815-B550-A37F8E12EE52"
    private const val CODECAPI_AV_ENC_MPV_GOP_SIZE = "95F31B26-95A4-41AA-9303-246A7FC6EEF1"
    private const val CODECAPI_AV_ENC_MPV_DEFAULT_B_PICTURE_COUNT = "8D390AAC-DC5C-4200-B57F-814D04BABAB2"

    // IMFAttributes.SetUINT64 22; IMFSinkWriter: AddStream 3, SetInputMediaType 4, BeginWriting 5,
    // WriteSample 6, Finalize 11; IMFMediaBuffer.SetCurrentLength 6; IMFSample: SetSampleTime 36,
    // SetSampleDuration 38, AddBuffer 42; IStream: Read 3, Write 4, Seek 5.
    private const val ATTRIBUTES_SET_UINT64 = 22
    private const val WRITER_ADD_STREAM = 3
    private const val WRITER_SET_INPUT_MEDIA_TYPE = 4
    private const val WRITER_BEGIN_WRITING = 5
    private const val WRITER_WRITE_SAMPLE = 6
    private const val WRITER_FINALIZE = 11
    private const val BUFFER_SET_CURRENT_LENGTH = 6
    private const val SAMPLE_SET_SAMPLE_TIME = 36
    private const val SAMPLE_SET_SAMPLE_DURATION = 38
    private const val SAMPLE_ADD_BUFFER = 42
    private const val STREAM_READ = 3
    private const val STREAM_WRITE = 4
    private const val STREAM_SEEK = 5
}
