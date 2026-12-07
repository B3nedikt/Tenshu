@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package org.tenshu.file.proxy.ios

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.interpretObjCPointer
import kotlinx.cinterop.usePinned
import org.tenshu.file.proxy.OcrLayout
import org.tenshu.file.proxy.TextExtraction
import org.tenshu.file.proxy.TextExtractor
import org.tenshu.file.proxy.TextKind
import platform.CoreFoundation.CFDataRef
import platform.CoreFoundation.CFDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringRef
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGImageRelease
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.NSDictionary
import platform.Foundation.NSNumber
import platform.Foundation.NSString
import platform.Foundation.create
import platform.ImageIO.CGImageSourceCopyPropertiesAtIndex
import platform.ImageIO.CGImageSourceCreateThumbnailAtIndex
import platform.ImageIO.CGImageSourceCreateWithData
import platform.ImageIO.CGImageSourceGetCount
import platform.ImageIO.kCGImagePropertyPixelHeight
import platform.ImageIO.kCGImagePropertyPixelWidth
import platform.ImageIO.kCGImageSourceCreateThumbnailFromImageAlways
import platform.ImageIO.kCGImageSourceCreateThumbnailWithTransform
import platform.ImageIO.kCGImageSourceShouldCache
import platform.ImageIO.kCGImageSourceShouldCacheImmediately
import platform.ImageIO.kCGImageSourceThumbnailMaxPixelSize
import kotlin.math.roundToInt

/**
 * The text in an image on iOS: a photographed receipt, a screenshot (`drive-content-search.md` §23).
 * The iPhone's twin of the desktop's `ImageOcrTextExtractor`, with its rules:
 *
 * ⚠⚠ **Only in the OCR set.** No plain extractor claims an image, so a walk without
 * `TEXT_IN_IMAGES` does not list images at all (CS5-D14).
 *
 * ⚠⚠ **Its amounts count only on a receipt** (CS5-D13): [TextExtraction.Text.mentionsNeedATotal].
 *
 * ⚠ **Bounded before it is decoded** (CS5-D15): a file past [maxBytes] is refused, and so is an
 * image whose header declares more than [MAX_PIXELS]. ImageIO then hands back the image with its
 * long edge at most [MAX_EDGE], never enlarged and turned upright. ⚠ It subsamples a JPEG or HEIC
 * while decoding, but decodes a PNG whole first: up to about 240 MB for a moment at the pixel cap.
 * ⚠ The bytes stay in memory: nothing is written to a temporary file.
 */
class IosImageOcrTextExtractor(
    private val ocr: IosPageOcr,
    override val maxBytes: Int = DEFAULT_MAX_BYTES,
) : TextExtractor {

    /** ⚠ The engine's id is in it: a new engine revision reads every image again. */
    override val id: String = "iosImageOcr-${ocr.id}+layout${OcrLayout.VERSION}"

    override val version: Int = 1

    override val kind: TextKind = TextKind.OCR

    override fun handles(fileName: String): Boolean = fileName.substringAfterLast('.', "").lowercase() in EXTENSIONS

    override fun extract(bytes: ByteArray, cutShort: Boolean): TextExtraction {
        if (cutShort) return TextExtraction.Failed("larger than the ${maxBytes / (1 shl 20)} MiB this reader takes")
        if (bytes.isEmpty()) return TextExtraction.Failed("not a readable image: empty")
        return autoreleasepool {
            val data = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
            @Suppress("UNCHECKED_CAST")
            val cfData = CFBridgingRetain(data) as CFDataRef
            try {
                read(cfData)
            } finally {
                CFRelease(cfData)
            }
        }
    }

    private fun read(data: CFDataRef): TextExtraction {
        val source = withDictionary(mapOf(kCGImageSourceShouldCache to false)) { options -> CGImageSourceCreateWithData(data, options) }
            ?: return TextExtraction.Failed("not a readable image")
        try {
            if (CGImageSourceGetCount(source) == 0uL) return TextExtraction.Failed("not a readable image")
            val properties = CFBridgingRelease(CGImageSourceCopyPropertiesAtIndex(source, 0u, null)) as? NSDictionary
                ?: return TextExtraction.Failed("not a readable image")
            val width = (properties.objectForKey(key(kCGImagePropertyPixelWidth)) as? NSNumber)?.longValue ?: 0L
            val height = (properties.objectForKey(key(kCGImagePropertyPixelHeight)) as? NSNumber)?.longValue ?: 0L
            if (width <= 0 || height <= 0) return TextExtraction.Failed("not a readable image")
            if (width * height > MAX_PIXELS) return TextExtraction.Failed("more than ${MAX_PIXELS / 1_000_000} megapixels")
            // ⚠ Never enlarged: a small screenshot is read at its own size.
            val longEdge = minOf(MAX_EDGE, maxOf(width, height).toInt())
            val decoded = withDictionary(
                mapOf(
                    kCGImageSourceCreateThumbnailFromImageAlways to true,
                    // Upright, as the camera held it: a receipt photographed sideways reads as lines.
                    kCGImageSourceCreateThumbnailWithTransform to true,
                    kCGImageSourceThumbnailMaxPixelSize to longEdge,
                    kCGImageSourceShouldCacheImmediately to true,
                ),
            ) { options -> CGImageSourceCreateThumbnailAtIndex(source, 0u, options) }
                ?: return TextExtraction.Failed("not a readable image")
            val page = try {
                greyOnWhite(decoded, CGImageGetWidth(decoded).toInt(), CGImageGetHeight(decoded).toInt())
            } finally {
                CGImageRelease(decoded)
            } ?: return TextExtraction.NotNow("the image could not be drawn")
            val pieces = try {
                ocr.read(page)
            } catch (failure: Exception) {
                // ⚠⚠ The ENGINE failed: nothing learned about the image, so never stamped (CS5-D9).
                return TextExtraction.NotNow("text recognition failed: ${failure::class.simpleName}")
            } finally {
                CGImageRelease(page)
            }
            val text = OcrLayout.text(pieces)
            // ⚠ No text is a success with no text, stamped like a blank scan: never OCR text (CS5-D11).
            if (text.isBlank()) return TextExtraction.Text("")
            return TextExtraction.Text(text, kind = TextKind.OCR, mentionsNeedATotal = true)
        } finally {
            CFRelease(source)
        }
    }

    companion object {
        /** The camera and screenshot formats, as on the desktop. ⚠ No GIF: an animation's frames are not a page. */
        val EXTENSIONS: Set<String> = setOf("jpg", "jpeg", "png", "heic", "heif")

        /** As the PDF reader's page: a receipt's small print stays legible to Vision at this size. */
        const val MAX_EDGE: Int = 3000

        /** A 50-megapixel camera's photo fits; an image declaring more is refused before it is decoded. */
        const val MAX_PIXELS: Long = 60_000_000

        const val DEFAULT_MAX_BYTES: Int = 32 shl 20

        /** An ImageIO key as the `NSString` a Foundation dictionary holds. ⚠ Not retained: the keys are constants. */
        private fun key(cfKey: CFStringRef?): NSString = interpretObjCPointer(cfKey!!.rawValue)

        /** [entries] as a CF dictionary for the length of [use]. */
        private fun <T> withDictionary(entries: Map<CFStringRef?, Any>, use: (CFDictionaryRef?) -> T): T {
            val keys = entries.keys.map { key(it) }
            val values = entries.values.map { value ->
                when (value) {
                    is Boolean -> NSNumber(bool = value)
                    is Int -> NSNumber(int = value)
                    else -> value
                }
            }
            // ⚠ A Kotlin map crosses into Objective-C as an `NSDictionary`.
            val dictionary: Map<Any?, Any?> = keys.zip(values).toMap()
            @Suppress("UNCHECKED_CAST")
            val retained = CFBridgingRetain(dictionary) as CFDictionaryRef?
            try {
                return use(retained)
            } finally {
                CFRelease(retained)
            }
        }
    }
}
