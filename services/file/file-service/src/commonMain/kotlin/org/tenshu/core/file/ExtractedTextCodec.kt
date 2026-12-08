package org.tenshu.core.file

import org.tenshu.zip.Deflate
import org.tenshu.zip.inflateRaw

/**
 * What one device read out of a document, as it travels in an extracted-text slot
 * ([File.TextLayer], `drive-content-search.md` §24, CS3-D1).
 *
 * @property extractor the stamp of the reader that produced it, the one the local index keys
 *   freshness on (CS-D8). Never a model's output by itself: the identity lives here only.
 * @property truncated the document was longer than the reader's cap and [text] is its start.
 * @property withdrawn emptied by a realm-wide off (CS3-D6). ⚠⚠ Not the same as a document with no
 *   text: an empty [text] that is not withdrawn is a reader's verdict ("nothing here"), and readers
 *   must not wait for more; a withdrawn one says nothing about the document at all.
 */
data class ExtractedText(
    val extractor: String,
    val text: String,
    val truncated: Boolean = false,
    val withdrawn: Boolean = false,
) {
    companion object {
        /** What a realm-wide off writes over a published blob. */
        val WITHDRAWN: ExtractedText = ExtractedText(extractor = "", text = "", withdrawn = true)
    }
}

/**
 * The byte shape of an [ExtractedText] blob: versioned and dependency-free, like
 * `WorkoutStreamsCodec`, because the blob is bytes on the content plane and never a schema row.
 *
 * ```
 * [ format:u8 ]                      1 = text as UTF-8, 2 = text as raw DEFLATE of its UTF-8
 * [ flags:u8 ]                       bit 0 truncated, bit 1 withdrawn
 * [ extractorLength:u16 ][ extractor: UTF-8 ]
 * [ textLength:u32 ]                 the text's UTF-8 length, in either format
 * [ text ]                           format 1: the UTF-8; format 2: its raw DEFLATE
 * ```
 *
 * **Format 2 is CS3-D7, compressed before sealing.** [encode] writes it when handed a [Deflate] and
 * the result is smaller, else format 1; [decode] reads both. ⚠⚠ No service version moves for it:
 * the blob is not a schema row, and a reader that knows format 1 alone reads format 2 as "no blob"
 * (`decode` is total), extracts the document itself where its bytes are, and publishes format 1
 * over it once (`drive-content-search.md` §24.11).
 *
 * ⚠⚠ The format byte is the only place a later layout can go: the slot's address is fixed for ever
 * (`TEXT_CONTENT_NAMESPACE`).
 *
 * [decode] is total: a `null`, truncated, over-long or unknown-format blob is `null`, never a throw,
 * so a damaged blob reads as "no text here" and a device with the bytes reads the document again.
 */
object ExtractedTextCodec {

    /** Text as UTF-8. Every blob without text (a withdrawal, an empty reading) stays in it. */
    const val FORMAT: Int = 1

    /** Text as raw DEFLATE of its UTF-8 (CS3-D7). */
    const val FORMAT_DEFLATED: Int = 2

    /**
     * The longest text a format-2 blob may claim: ⚠⚠ a few hundred bytes of DEFLATE can claim
     * gigabytes, and the claim is the inflate's limit. Four times the readers' own cap of a mebi
     * characters, at the worst case of UTF-8's four bytes each.
     */
    const val MAX_TEXT_BYTES: Int = 4 shl 20

    private const val FLAG_TRUNCATED = 1
    private const val FLAG_WITHDRAWN = 2
    private const val MAX_EXTRACTOR_BYTES = 0xFFFF

    /**
     * @param deflate this platform's compressor (`platformDeflate`); `null` writes format 1. Used only
     *   where it makes the blob smaller.
     */
    fun encode(value: ExtractedText, deflate: Deflate? = null): ByteArray {
        val extractor = value.extractor.encodeToByteArray()
        require(extractor.size <= MAX_EXTRACTOR_BYTES) { "extractor stamp too long: ${extractor.size} bytes" }
        val text = value.text.encodeToByteArray()
        val deflated = if (deflate != null && text.isNotEmpty() && text.size <= MAX_TEXT_BYTES) deflate(text) else null
        val compressed = deflated != null && deflated.size < text.size
        val body = if (compressed) deflated!! else text
        val out = ByteArray(1 + 1 + 2 + extractor.size + 4 + body.size)
        var at = 0
        out[at++] = (if (compressed) FORMAT_DEFLATED else FORMAT).toByte()
        out[at++] = ((if (value.truncated) FLAG_TRUNCATED else 0) or (if (value.withdrawn) FLAG_WITHDRAWN else 0)).toByte()
        out[at++] = (extractor.size ushr 8).toByte()
        out[at++] = extractor.size.toByte()
        extractor.copyInto(out, at)
        at += extractor.size
        out[at++] = (text.size ushr 24).toByte()
        out[at++] = (text.size ushr 16).toByte()
        out[at++] = (text.size ushr 8).toByte()
        out[at++] = text.size.toByte()
        body.copyInto(out, at)
        return out
    }

    fun decode(bytes: ByteArray?): ExtractedText? {
        if (bytes == null || bytes.size < 4) return null
        val format = bytes[0].toInt() and 0xFF
        if (format != FORMAT && format != FORMAT_DEFLATED) return null
        val flags = bytes[1].toInt() and 0xFF
        // ⚠ An unknown flag is a layout this reader does not understand, not a bit to ignore.
        if (flags and (FLAG_TRUNCATED or FLAG_WITHDRAWN).inv() != 0) return null
        val extractorLength = ((bytes[2].toInt() and 0xFF) shl 8) or (bytes[3].toInt() and 0xFF)
        var at = 4
        if (bytes.size - at < extractorLength + 4) return null
        val extractor = bytes.decodeToString(at, at + extractorLength)
        at += extractorLength
        val textLength = ((bytes[at].toLong() and 0xFF) shl 24) or ((bytes[at + 1].toLong() and 0xFF) shl 16) or
            ((bytes[at + 2].toLong() and 0xFF) shl 8) or (bytes[at + 3].toLong() and 0xFF)
        at += 4
        val text = if (format == FORMAT) {
            // ⚠ Exactly the declared length: trailing bytes are a layout this reader does not know.
            if (textLength != (bytes.size - at).toLong()) return null
            bytes.decodeToString(at, bytes.size)
        } else {
            inflated(bytes.copyOfRange(at, bytes.size), textLength) ?: return null
        }
        return ExtractedText(
            extractor = extractor,
            text = text,
            truncated = flags and FLAG_TRUNCATED != 0,
            withdrawn = flags and FLAG_WITHDRAWN != 0,
        )
    }

    /**
     * [deflated] as exactly [textLength] bytes of UTF-8, or `null`. ⚠⚠ The claim is capped before it
     * becomes the inflate's limit, and a stream that ends short of it, or goes on past it, is no
     * text: either way the claim and the stream disagree about what was written. ⚠ Bytes after the
     * final block are refused as format 1 refuses trailing bytes: a layout this reader does not know.
     */
    private fun inflated(deflated: ByteArray, textLength: Long): String? {
        if (textLength > MAX_TEXT_BYTES) return null
        val inflated = try {
            inflateRaw(deflated, textLength.toInt())
        } catch (_: org.tenshu.zip.DeflateFormatException) {
            return null
        }
        if (!inflated.complete || inflated.consumed != deflated.size || inflated.bytes.size.toLong() != textLength) return null
        return inflated.bytes.decodeToString()
    }
}
