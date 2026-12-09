package app.tenshu.macos

import app.tenshu.macos.ffi.ObjC
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout

/**
 * Text in a picture, read by **Vision**'s `VNRecognizeTextRequest` in-process over FFM
 * (`docs/proposals/drive-content-search.md` CS-5a, §18) — the macOS OCR engine.
 *
 * The page arrives as plain pixels and leaves as plain strings and numbers, as [MacFaceVision]'s
 * faces do: no ObjC pointer escapes, and the module keeps depending on nothing but the stdlib.
 *
 * ⚠ The request is pinned: [REVISION], the accurate level, and [LANGUAGES], so the same page reads
 * the same on every Mac until the pin moves. A Mac without that revision fails the request, and the
 * failure is thrown, never an empty result.
 */
object MacTextVision {

    /** `VNRecognizeTextRequestRevision3` (macOS 13): the first to read German and French. */
    const val REVISION: Int = 3

    /** The languages the document packs read (`DocumentLanguages`), in Vision's order of preference. */
    val LANGUAGES: List<String> = listOf("de-DE", "en-US", "fr-FR")

    /** `VNRequestTextRecognitionLevelAccurate`. */
    private const val LEVEL_ACCURATE: Long = 0

    val isAvailable: Boolean get() = MacFaceVision.isAvailable

    /**
     * One `VNRecognizedTextObservation`'s best candidate. [x], [y], [width], [height] are Vision's
     * normalised `boundingBox`, origin **bottom-left**.
     */
    class Piece(val text: String, val confidence: Float, val x: Double, val y: Double, val width: Double, val height: Double)

    /**
     * Every piece of text Vision finds in the `width × height` [argb] image.
     *
     * @throws IllegalStateException on a Vision error, off macOS, or when Vision does not answer in
     *   time ([BoundedVisionCall]). ⚠⚠ Never an empty result for a failure: a page with no text is
     *   remembered against the document.
     */
    fun recognize(width: Int, height: Int, argb: IntArray): List<Piece> {
        check(isAvailable) { "Vision is not reachable from this process" }
        require(width > 0 && height > 0 && argb.size == width * height) { "${argb.size} pixels is not a ${width}x$height image" }
        return bounded {
            ObjC.autoreleasePool {
                Arena.ofConfined().use { arena ->
                    val image = MacFaceVision.cgImageOf(width, height, argb) ?: throw IllegalStateException("the pixels could not be wrapped for Vision")
                    val request = ObjC.allocInit("VNRecognizeTextRequest")
                    var handler = MemorySegment.NULL
                    try {
                        check(!ObjC.isNull(request)) { "VNRecognizeTextRequest is unavailable" }
                        val setLong = MacFaceVision.msgSend(FunctionDescriptor.ofVoid(ptr, ptr, i64))
                        setLong.invokeWithArguments(request, ObjC.sel("setRevision:"), REVISION.toLong())
                        setLong.invokeWithArguments(request, ObjC.sel("setRecognitionLevel:"), LEVEL_ACCURATE)
                        ObjC.sendVoidWithBool(request, "setUsesLanguageCorrection:", true)
                        val languages = ObjC.send(ObjC.cls("NSMutableArray"), "array")
                        for (language in LANGUAGES) ObjC.sendVoid(languages, "addObject:", ObjC.nsString(language))
                        ObjC.sendVoid(request, "setRecognitionLanguages:", languages)

                        handler = ObjC.send(ObjC.send(ObjC.cls("VNImageRequestHandler"), "alloc"), "initWithCGImage:options:", image, ObjC.send(ObjC.cls("NSDictionary"), "dictionary"))
                        check(!ObjC.isNull(handler)) { "VNImageRequestHandler did not initialise" }
                        val errorOut = arena.allocate(ptr)
                        errorOut.set(ptr, 0, MemorySegment.NULL)
                        val requests = ObjC.send(ObjC.cls("NSArray"), "arrayWithObject:", request)
                        if (!ObjC.sendBool(handler, "performRequests:error:", requests, errorOut)) {
                            val error = errorOut.get(ptr, 0)
                            val why = if (ObjC.isNull(error)) "no NSError reported" else ObjC.kotlinString(ObjC.send(error, "localizedDescription"))
                            throw IllegalStateException("Vision failed: $why")
                        }
                        val revisionRun = ObjC.sendLong(request, "revision").toInt()
                        check(revisionRun == REVISION) { "Vision ran revision $revisionRun, not $REVISION" }
                        pieces(arena, ObjC.send(request, "results"))
                    } finally {
                        ObjC.release(handler)
                        ObjC.release(request)
                        MacFaceVision.cfRelease(image)
                    }
                }
            }
        }
    }

    /** The request runs on its own thread, bounded: [BoundedVisionCall]. */
    private val bounded = BoundedVisionCall("text")

    private fun pieces(arena: Arena, results: MemorySegment): List<Piece> {
        if (ObjC.isNull(results)) return emptyList()
        val observationClass = ObjC.cls("VNRecognizedTextObservation")
        val boundingBox = MacFaceVision.msgSendStruct(FunctionDescriptor.of(MacFaceVision.CG_RECT, ptr, ptr))
        val confidenceOf = MacFaceVision.msgSend(FunctionDescriptor.of(f32, ptr, ptr))
        val out = ArrayList<Piece>()
        for (index in 0 until ObjC.sendLong(results, "count")) {
            val observation = ObjC.sendWithLong(results, "objectAtIndex:", index)
            check(!ObjC.isNull(observation) && ObjC.sendBool(observation, "isKindOfClass:", observationClass)) {
                "Vision returned something that is not a text observation"
            }
            val candidates = ObjC.sendWithLong(observation, "topCandidates:", 1)
            if (ObjC.isNull(candidates) || ObjC.sendLong(candidates, "count") == 0L) continue
            val best = ObjC.sendWithLong(candidates, "objectAtIndex:", 0)
            val text = ObjC.kotlinString(ObjC.send(best, "string"))
            val box = boundingBox.invokeWithArguments(arena, observation, ObjC.sel("boundingBox")) as MemorySegment
            out += Piece(
                text = text,
                confidence = confidenceOf.invokeWithArguments(best, ObjC.sel("confidence")) as Float,
                x = box.get(f64, 0),
                y = box.get(f64, 8),
                width = box.get(f64, 16),
                height = box.get(f64, 24),
            )
        }
        return out
    }

    private val ptr = ValueLayout.ADDRESS
    private val i64 = ValueLayout.JAVA_LONG
    private val f32 = ValueLayout.JAVA_FLOAT
    private val f64 = ValueLayout.JAVA_DOUBLE
}
