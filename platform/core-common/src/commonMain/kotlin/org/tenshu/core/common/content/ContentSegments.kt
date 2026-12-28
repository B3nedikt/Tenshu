package org.tenshu.core.common.content

import org.tenshu.core.common.util.LargestUploadBytes
import org.tenshu.core.core.TComponent
import org.tenshu.core.core.TContext

/**
 * Primary content larger than one content object, as **segments** (`file-large-file-segments.md`).
 *
 * The relay takes one content object's references in one description of bounded size, so content
 * over [ContentSegmentBytes] is stored as several content objects. Each is an ordinary one: its own
 * chunks, manifest and description. The row names every one as an edge of its own.
 *
 * ⚠⚠ Everything here is part of the content address. The namespace, the form of the qualifier and
 * [ContentSegmentBytes] can never change once segmented content is stored: a different cut is
 * different content ids, and the stored ones are stranded.
 */

/** The longest content stored as one object, and the length of every segment but the last. */
const val ContentSegmentBytes: Long = LargestUploadBytes

/**
 * The most segments one content has. ⚠ The relay's, not a choice: a row names each segment as an
 * edge, and one push carries 256 edges (`MAX_PUSHED_EDGES`), a type's own among them.
 * `ContentSegmentEdgesTest` holds the sum under that.
 */
const val MaxContentSegments: Int = 248

/** The longest content that can be stored at all: [MaxContentSegments] full segments. */
const val LargestSegmentedContentBytes: Long = MaxContentSegments * ContentSegmentBytes

/** [deriveContentId]'s namespace for a segment; the qualifier is the segment's number. */
const val SEGMENT_CONTENT_NAMESPACE = "segment"

/** One segment of segmented content: bytes `[offset, offset + size)` of the whole. */
data class ContentSegment(
    val index: Int,
    val contentId: String,
    val offset: Long,
    val size: Long,
)

/**
 * How many segments content of [size] bytes is stored as; 0 when it is one content object.
 *
 * ⚠⚠ Total, for any [size]: it is read off rows, and a row is applied as a peer wrote it. A size no
 * upload could have made (over [MaxContentSegments] segments, or negative) answers 0 and never
 * throws: this runs on the saving thread and inside a delete, where a throw would leave the row
 * impossible to change or remove.
 */
fun contentSegmentCount(size: Long, segmentBytes: Long = ContentSegmentBytes): Int {
    require(segmentBytes > 0) { "a segment holds at least one byte" }
    if (size <= segmentBytes) return 0
    val count = size / segmentBytes + if (size % segmentBytes != 0L) 1 else 0
    return if (count > MaxContentSegments) 0 else count.toInt()
}

/**
 * The segments of the content [contentId] of [size] bytes, in order, or **empty when it is one
 * content object**. Every segment is [segmentBytes] long but the last.
 *
 * ⚠ [segmentBytes] is a parameter for tests alone. Production cuts at [ContentSegmentBytes].
 */
fun contentSegmentsOf(
    contentId: String,
    size: Long,
    segmentBytes: Long = ContentSegmentBytes,
): List<ContentSegment> = List(contentSegmentCount(size, segmentBytes)) { index ->
    val offset = index * segmentBytes
    ContentSegment(
        index = index,
        contentId = segmentContentId(contentId, index),
        offset = offset,
        size = minOf(segmentBytes, size - offset),
    )
}

/** The content id of segment [index] of the content [contentId]. */
fun segmentContentId(contentId: String, index: Int): String =
    deriveContentId(SEGMENT_CONTENT_NAMESPACE, contentId, index.toString())

/**
 * The property id segment [index] of [propertyId]'s content is named under on an edge. The relay
 * sees a property id only as an opaque tag, and takes each once per push.
 */
fun segmentPropertyId(propertyId: String, index: Int): String = "$propertyId$SEGMENT_PROPERTY_INFIX$index"

/** The property and segment number [propertyId] names, or null when it is no segment's id. */
fun segmentOfPropertyId(propertyId: String): Pair<String, Int>? {
    val at = propertyId.lastIndexOf(SEGMENT_PROPERTY_INFIX)
    if (at <= 0) return null
    val digits = propertyId.substring(at + SEGMENT_PROPERTY_INFIX.length)
    if (digits.isEmpty() || digits.length > 9 || digits.any { it !in '0'..'9' }) return null
    if (digits.length > 1 && digits[0] == '0') return null
    return propertyId.substring(0, at) to digits.toInt()
}

private const val SEGMENT_PROPERTY_INFIX = "/segment/"

/**
 * A cut other than [ContentSegmentBytes] for everything built on one context: a test's, so segmented
 * content can be had at a size a test can hold.
 * ⚠ One value per context: a part cutting elsewhere names other segments than the rest.
 */
class ContentSegmentCut(val bytes: Long) : TComponent {
    companion object {
        const val ID = "tenshu/content/segmentCut"
    }
}

/**
 * The largest file this context takes in and publishes, where it is not [LargestUploadBytes]: more only where a
 * platform's upload can send content as segments (`file-large-file-segments.md` §11.15).
 * ⚠ Never above [LargestSegmentedContentBytes]: a row can name no more segments.
 */
class LargestUpload(val bytes: Long) : TComponent {
    init {
        require(bytes in 0..LargestSegmentedContentBytes) { "a file is at most $LargestSegmentedContentBytes bytes" }
    }

    companion object {
        const val ID = "tenshu/content/largestUpload"
    }
}

/** The largest file this context takes in and publishes: [LargestUploadBytes] unless a [LargestUpload] is set. */
fun TContext.largestUploadBytes(): Long = (components[LargestUpload.ID] as? LargestUpload)?.bytes ?: LargestUploadBytes

/** Where content on this context is cut into segments: [ContentSegmentBytes] unless a [ContentSegmentCut] is set. */
fun TContext.contentSegmentBytes(): Long = (components[ContentSegmentCut.ID] as? ContentSegmentCut)?.bytes ?: ContentSegmentBytes
