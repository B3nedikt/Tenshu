@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package org.tenshu.sdk.ios

import org.tenshu.sdk.ios.IosPhotoCursor.Row
import platform.Foundation.NSDate
import platform.Foundation.NSNumber
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.Foundation.dateWithTimeIntervalSinceReferenceDate
import platform.Foundation.numberWithInt
import platform.Foundation.timeIntervalSince1970
import platform.Foundation.timeIntervalSinceReferenceDate
import platform.Photos.PHAssetMediaTypeImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The photo-library watermark ([IosPhotoCursor]) and the predicate it feeds
 * (`ios-drive-parity.md` §31).
 *
 * ⚠⚠ The defect this pins: the cursor was `creationDate` truncated to whole milliseconds, under a
 * `creationDate > cursor` predicate, so the newest backed-up asset matched its OWN cursor and every
 * drain offered it again. The predicate is evaluated against an object carrying the keys PhotoKit
 * filters on; the (date, id) selection that follows it is pure. Together they are `listNewItems`
 * minus the photo library itself.
 */
class IosPhotoCursorTest {

    private val provider = IosMediaSourceProvider(userLibrarySelected = { true })

    /** A creation date with sub-millisecond digits, as real assets have. */
    private val seconds = 785_000_000.123_456_7
    private val created: NSDate = NSDate.dateWithTimeIntervalSinceReferenceDate(seconds)

    private fun asset(date: NSDate): Map<Any?, Any?> = mapOf(
        "creationDate" to date,
        "mediaType" to NSNumber.numberWithInt(PHAssetMediaTypeImage.toInt()),
    )

    private fun fetched(cursor: String?, date: NSDate): Boolean =
        provider.buildPredicate(cursor, includeVideo = false).evaluateWithObject(asset(date))

    /** The fetch and the selection after it, for one asset. */
    private fun offered(cursor: String?, row: Row): Boolean =
        fetched(cursor, NSDate.dateWithTimeIntervalSinceReferenceDate(row.seconds)) &&
            IosPhotoCursor.newerThan(listOf(row), cursor) == listOf(row)

    @Test
    fun anAssetIsNotOfferedPastItsOwnCursor() {
        val row = Row(seconds, "A")

        assertFalse(offered(IosPhotoCursor.encode(row), row), "the asset the cursor came from was offered again")
    }

    @Test
    fun aLaterAssetIsStillOffered_evenAFractionOfAMillisecondLater() {
        val cursor = IosPhotoCursor.encode(Row(seconds, "A"))

        assertTrue(offered(cursor, Row(seconds + 0.000_01, "B")))
    }

    @Test
    fun aDuplicateWithTheIdenticalDate_isStillOffered_andNotTwice() {
        // ⚠⚠ Photos' Duplicate keeps creationDate to the bit. A date-only `>` cursor would skip the
        // second of the pair for good once the first had advanced it.
        val a = Row(seconds, "A")
        val b = Row(seconds, "B")
        val afterA = IosPhotoCursor.encode(a)

        assertEquals(listOf(a, b), IosPhotoCursor.newerThan(listOf(b, a), cursor = null), "ties order by id")
        assertTrue(offered(afterA, b))
        assertFalse(offered(IosPhotoCursor.encode(b), a), "past B means past A: same date, lower id")
        assertFalse(offered(IosPhotoCursor.encode(b), b))
    }

    @Test
    fun theCursorDecodesToTheExactDateAndId() {
        // A real localIdentifier carries slashes; only the first `|` separates.
        val mark = assertNotNull(IosPhotoCursor.decode(IosPhotoCursor.encode(Row(seconds, "ABCD-1234/L0/001"))))

        assertEquals(seconds, mark.seconds)
        assertEquals("ABCD-1234/L0/001", mark.afterId)
    }

    @Test
    fun anUndatedAssetSortsBeforeEveryDate_notAt2001() {
        // ⚠ 0.0 seconds is 2001-01-01: an undated asset there would carry the watermark past every
        // scan dated 1970–2001.
        val undated = Row(IosPhotoCursor.secondsOf(null), "U")
        val scan1985 = Row(NSDate.dateWithTimeIntervalSince1970(489_000_000.0).timeIntervalSinceReferenceDate, "S")

        assertEquals(listOf(undated, scan1985), IosPhotoCursor.newerThan(listOf(scan1985, undated), cursor = null))
        assertTrue(offered(IosPhotoCursor.encode(undated), scan1985))
    }

    @Test
    fun theOldMillisecondCursorReofferedItsOwnAsset_andStillDecodes() {
        // Why the format moved: the truncated millisecond sits BEFORE the real date.
        val legacy = (created.timeIntervalSince1970 * 1000.0).toLong().toString()
        val row = Row(seconds, "A")

        assertTrue(offered(legacy, row), "the legacy cursor no longer shows the defect it is kept for")
        // It keeps meaning the instant it always meant, and the cursor written after it then holds.
        assertNull(assertNotNull(IosPhotoCursor.decode(legacy)).afterId)
        assertFalse(offered(IosPhotoCursor.encode(row), row))
    }

    @Test
    fun noCursorOffersEverything_andAnUnknownOneReadsAsNone() {
        assertTrue(offered(null, Row(seconds, "A")))
        assertNull(IosPhotoCursor.decode("not-a-cursor"))
        assertTrue(offered("not-a-cursor", Row(seconds, "A")))
    }
}
