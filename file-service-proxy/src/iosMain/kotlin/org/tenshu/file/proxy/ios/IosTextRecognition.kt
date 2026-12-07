@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package org.tenshu.file.proxy.ios

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import org.tenshu.file.proxy.OcrPiece
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGBitmapContextCreateImage
import platform.CoreGraphics.CGColorSpaceCreateDeviceGray
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextDrawImage
import platform.CoreGraphics.CGContextFillRect
import platform.CoreGraphics.CGContextRef
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGContextSetGrayFillColor
import platform.CoreGraphics.CGContextSetInterpolationQuality
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGImageRef
import platform.CoreGraphics.kCGInterpolationHigh
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSError
import platform.Vision.VNImageRequestHandler
import platform.Vision.VNRecognizeTextRequest
import platform.Vision.VNRecognizedText
import platform.Vision.VNRecognizedTextObservation
import platform.Vision.VNRequestTextRecognitionLevelAccurate

/**
 * Reads the text out of one page image on iOS (`drive-content-search.md` §23): the engine half of
 * OCR, as `PageOcr` is on the JVM. iOS hands it a grey `CGImage` rather than packed pixels, so the
 * page never exists twice in memory.
 *
 * ⚠⚠ **A failure throws.** An engine error says nothing about the page, so the reader turns it into
 * "not now", never into a page with no text (CS5-D9).
 */
interface IosPageOcr {

    /** The engine and its revision. ⚠ Part of the reader's stamp: a new revision reads every scan again. */
    val id: String

    /** Every piece of text in [image], boxes in its pixels, origin top-left. */
    fun read(image: CGImageRef): List<OcrPiece>
}

/**
 * Vision's `VNRecognizeTextRequest`, pinned as on macOS (`MacTextVision`): [REVISION], the accurate
 * level, language correction and [LANGUAGES], so a page reads the same on every Apple device until
 * the pin moves. ⚠ The id is the Mac's (`vision3`): the same engine at the same revision.
 */
object VisionTextRecognition : IosPageOcr {

    /** `VNRecognizeTextRequestRevision3` (iOS 16, the app's floor): the first to read German and French. */
    const val REVISION: Int = 3

    /** The languages the document packs read (`DocumentLanguages`), in Vision's order of preference. */
    val LANGUAGES: List<String> = listOf("de-DE", "en-US", "fr-FR")

    override val id: String = "vision$REVISION"

    /** Whether this device's Vision runs [REVISION]. ⚠ False binds no OCR reader, so no switch is offered. */
    val isAvailable: Boolean by lazy {
        VNRecognizeTextRequest.supportedRevisions.containsIndex(REVISION.toULong())
    }

    override fun read(image: CGImageRef): List<OcrPiece> = autoreleasepool {
        val width = CGImageGetWidth(image).toDouble()
        val height = CGImageGetHeight(image).toDouble()
        val request = VNRecognizeTextRequest().apply {
            setRevision(REVISION.toULong())
            setRecognitionLevel(VNRequestTextRecognitionLevelAccurate)
            setUsesLanguageCorrection(true)
            setRecognitionLanguages(LANGUAGES)
        }
        val handler = VNImageRequestHandler(cGImage = image, options = emptyMap<Any?, Any?>())
        memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            if (!handler.performRequests(listOf(request), error.ptr)) {
                throw IllegalStateException("Vision failed: ${error.value?.localizedDescription ?: "no NSError reported"}")
            }
        }
        check(request.revision.toInt() == REVISION) { "Vision ran revision ${request.revision}, not $REVISION" }
        request.results.orEmpty().mapNotNull { result ->
            val observation = result as? VNRecognizedTextObservation
                ?: throw IllegalStateException("Vision returned something that is not a text observation")
            val best = observation.topCandidates(1u).firstOrNull() as? VNRecognizedText ?: return@mapNotNull null
            // Vision's box is normalised with its origin bottom-left; a piece's is pixels, top-left.
            observation.boundingBox.useContents {
                OcrPiece(
                    text = best.string,
                    confidence = best.confidence,
                    left = origin.x * width,
                    top = (1.0 - origin.y - size.height) * height,
                    width = size.width * width,
                    height = size.height * height,
                )
            }
        }
    }
}

/**
 * A grey `width × height` image of what [draw] paints over white, or `null` when CoreGraphics
 * refuses the size. ⚠ On white, as a page is: dark text on a transparent PNG would otherwise read
 * as black on black. The caller releases the result (`CGImageRelease`).
 */
internal fun greyOnWhite(width: Int, height: Int, draw: (CGContextRef) -> Unit): CGImageRef? {
    if (width <= 0 || height <= 0) return null
    val grey = CGColorSpaceCreateDeviceGray()
    try {
        val context = CGBitmapContextCreate(null, width.toULong(), height.toULong(), 8u, 0u, grey, CGImageAlphaInfo.kCGImageAlphaNone.value)
            ?: return null
        try {
            CGContextSetGrayFillColor(context, 1.0, 1.0)
            CGContextFillRect(context, CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble()))
            CGContextSetInterpolationQuality(context, kCGInterpolationHigh)
            draw(context)
            return CGBitmapContextCreateImage(context)
        } finally {
            CGContextRelease(context)
        }
    } finally {
        CGColorSpaceRelease(grey)
    }
}

/** [image] drawn grey on white at `width × height`. */
internal fun greyOnWhite(image: CGImageRef, width: Int, height: Int): CGImageRef? =
    greyOnWhite(width, height) { context -> CGContextDrawImage(context, CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble()), image) }
