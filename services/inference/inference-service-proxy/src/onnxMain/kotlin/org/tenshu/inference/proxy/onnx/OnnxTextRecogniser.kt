package org.tenshu.inference.proxy.onnx

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import org.tenshu.inference.proxy.RecognisedText
import org.tenshu.inference.proxy.TextRecogniser
import java.io.File
import java.nio.FloatBuffer
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** The engine's three files, as [OnnxModelFiles.textRecognitionLocator] finds them. */
data class TextRecognitionFiles(val detector: String, val recogniser: String, val dictionary: String)

/**
 * The text-recognition engine off Apple platforms (`drive-content-search.md` §26, CS5-D23): PP-OCR's
 * detector and recogniser on ONNX Runtime, the pipeline [TextDetection] and [TextLineReading] hold.
 *
 * ⚠ One reading at a time: the document pass is its only caller, and two pages at once would hold
 * two detector peaks (§26.5).
 *
 * @param locate the files, asked per call: a download can land or be removed while Control runs.
 */
class OnnxTextRecogniser(
    private val locate: () -> TextRecognitionFiles?,
    private val model: TextRecognitionModel = TextRecognitionModel.PpOcrV5MobileLatin,
    private val environment: () -> OrtEnvironment = { OrtEnvironment.getEnvironment() },
    private val sessions: OnnxSessionFactory = OnnxSessionFactory(cpuArena = false, environment = environment),
    /** The detector's input cap, which sets its memory (`TextDetection.MAX_SIDE`, `MAX_SIDE_PHONE`). */
    private val maxDetectorSide: Int = TextDetection.MAX_SIDE,
) : TextRecogniser {

    private class Held(val key: String, val detector: OrtSession, val recogniser: OrtSession, val alphabet: List<String>)

    private val lock = ReentrantLock()
    private var held: Held? = null

    /**
     * ⚠⚠ Latched per set of files: a graph or a dictionary that does not fit, or a session that will
     * not open, is the artifact's or the runtime's fault, not a page's. A latched engine reports no
     * revision, so the walk reads no pixels and the screen does not say it does.
     */
    @Volatile
    private var rejectedKey: String? = null

    override fun revision(): String? {
        val files = locate()
        if (files == null) {
            // The model went: its sessions go too, unless a reading holds them (the next call closes them).
            if (lock.tryLock()) try { close() } finally { lock.unlock() }
            return null
        }
        return "${model.revision}+reading${TextLineReading.VERSION}".takeIf { key(files) != rejectedKey }
    }

    override fun read(width: Int, height: Int, argb: IntArray): List<RecognisedText> = lock.withLock {
        val engine = session() ?: throw IllegalStateException("no text recognition model")
        val regions = detect(engine.detector, argb, width, height)
        // Each region as one or more crops (a vertical line is also read turned); [owner] maps a crop
        // back to its region, and the most confident reading of a region is the one kept.
        val owner = ArrayList<Int>()
        val turned = ArrayList<Boolean>()
        val crops = ArrayList<TextLineReading.Crop>()
        regions.forEachIndexed { index, region ->
            TextLineReading.readings(TextLineReading.crop(argb, width, height, region)).forEachIndexed { n, crop ->
                owner += index
                turned += n > 0
                crops += crop
            }
        }
        val readings = ArrayList<TextLineReading.Reading>(crops.size)
        val order = crops.indices.sortedBy { crops[it].aspect }
        for (batch in order.chunked(TextLineReading.BATCH)) {
            val items = batch.map { crops[it] }
            val batchWidth = TextLineReading.batchWidth(items.maxOf { it.aspect })
            val input = TextLineReading.input(items, batchWidth)
            OnnxTensor.createTensor(
                environment(),
                FloatBuffer.wrap(input),
                longArrayOf(items.size.toLong(), 3, TextLineReading.HEIGHT.toLong(), batchWidth.toLong()),
            ).use { tensor ->
                engine.recogniser.run(mapOf(engine.recogniser.inputNames.first() to tensor)).use { result ->
                    val output = result.get(0) as OnnxTensor
                    val shape = (output.info as TensorInfo).shape
                    val steps = shape[1].toInt()
                    val classes = shape[2].toInt()
                    check(classes == engine.alphabet.size) { "the recogniser gave $classes classes" }
                    val values = output.floatBuffer.let { FloatArray(it.remaining()).also { array -> it.get(array) } }
                    batch.forEachIndexed { k, index ->
                        val (text, confidence) = TextLineReading.decode(values, k, steps, classes, engine.alphabet)
                        readings += TextLineReading.Reading(owner[index], turned[index], text, confidence)
                    }
                }
            }
        }
        TextLineReading.kept(readings, regions.size).mapIndexedNotNull { region, reading ->
            reading ?: return@mapIndexedNotNull null
            TextDetection.piece(TextLineReading.box(regions[region], reading), reading.text, reading.confidence)
        }
    }

    private fun detect(detector: OrtSession, argb: IntArray, width: Int, height: Int): List<TextBox> {
        val (inputWidth, inputHeight) = TextDetection.inputSize(width, height, maxDetectorSide).let { it[0] to it[1] }
        val input = TextDetection.input(argb, width, height, inputWidth, inputHeight)
        return OnnxTensor.createTensor(
            environment(),
            FloatBuffer.wrap(input),
            longArrayOf(1, 3, inputHeight.toLong(), inputWidth.toLong()),
        ).use { tensor ->
            detector.run(mapOf(detector.inputNames.first() to tensor)).use { result ->
                val map = (result.get(0) as OnnxTensor).floatBuffer.let { FloatArray(it.remaining()).also { array -> it.get(array) } }
                check(map.size == inputWidth * inputHeight) { "the detector gave ${map.size} values" }
                TextDetection.boxes(map, inputWidth, inputHeight, width, height)
            }
        }
    }

    private fun session(): Held? {
        val files = locate() ?: return null
        val key = key(files)
        if (key == rejectedKey) return null
        held?.let { if (it.key == key) return it }
        close()
        val detector = runCatching { sessions.open(files.detector) }
            .onFailure { println("OnnxTextRecogniser -> detector open failed, refused until the files change: $it") }.getOrNull()
        if (detector == null) {
            rejectedKey = key
            return null
        }
        val recogniser = runCatching { sessions.open(files.recogniser) }
            .onFailure { println("OnnxTextRecogniser -> recogniser open failed, refused until the files change: $it") }.getOrNull()
        if (recogniser == null) {
            runCatching { detector.close() }
            rejectedKey = key
            return null
        }
        val alphabet = classesOf(recogniser)?.let { TextLineReading.alphabet(File(files.dictionary).readText(), it) }
        if (alphabet == null || !acceptsDetector(detector)) {
            println("OnnxTextRecogniser -> ${files.recogniser} and its dictionary are not the PP-OCR interface; refused")
            runCatching { detector.close() }
            runCatching { recogniser.close() }
            rejectedKey = key
            return null
        }
        return Held(key, detector, recogniser, alphabet).also { held = it }
    }

    private fun close() {
        held?.let {
            runCatching { it.detector.close() }
            runCatching { it.recogniser.close() }
        }
        held = null
    }

    /** `x` [n, 3, h, w] → [n, 1, h, w]. */
    private fun acceptsDetector(session: OrtSession): Boolean = runCatching {
        val input = (session.inputInfo.values.single().info as TensorInfo).shape
        val output = (session.outputInfo.values.first().info as TensorInfo).shape
        input.size == 4 && input[1] == 3L && output.size == 4 && output[1] == 1L
    }.getOrDefault(false)

    /** `x` [n, 3, 48, w] → [n, steps, classes]: the class count, or `null` when it is not that interface. */
    private fun classesOf(session: OrtSession): Int? = runCatching {
        val input = (session.inputInfo.values.single().info as TensorInfo).shape
        val output = (session.outputInfo.values.first().info as TensorInfo).shape
        if (input.size == 4 && input[1] == 3L && output.size == 3 && output[2] > 0) output[2].toInt() else null
    }.getOrNull()

    private fun key(files: TextRecognitionFiles): String =
        listOf(files.detector, files.recogniser, files.dictionary).joinToString("|") { path ->
            File(path).let { "$path:${it.length()}:${it.lastModified()}" }
        }
}
