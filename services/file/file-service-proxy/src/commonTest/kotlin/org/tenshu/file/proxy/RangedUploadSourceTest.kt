package org.tenshu.file.proxy

import org.tenshu.file.impl.RangedUploadSource
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

/** A descriptor's positional read may answer with fewer bytes than asked: the source asks again. */
class RangedUploadSourceTest {

    private val file = ByteArray(1_000) { (it * 7 + 3).toByte() }

    /** At most [most] bytes a call, as a read from a slow provider answers. */
    private fun source(size: Long = file.size.toLong(), most: Int = 64) =
        RangedUploadSource(size) { offset, into, at, length ->
            val take = minOf(length, most, (file.size - offset).toInt())
            if (take <= 0) 0 else take.also { file.copyInto(into, at, offset.toInt(), offset.toInt() + take) }
        }

    @Test
    fun shortReads_areAskedAgain_untilTheRangeIsWhole() {
        assertContentEquals(file.copyOfRange(100, 900), source().readRange(100, 800))
        assertContentEquals(file, source(most = 1).readRange(0, file.size))
    }

    @Test
    fun aSourceThatEndsBeforeItsStatedSize_fails_ratherThanAnswerShort() {
        val shrunk = source(size = 2_000)
        assertFailsWith<IllegalStateException> { shrunk.readRange(900, 200) }
    }

    @Test
    fun aRangeOutsideTheSource_isRefused() {
        assertFailsWith<IllegalArgumentException> { source().readRange(990, 11) }
        assertFailsWith<IllegalArgumentException> { source().readRange(-1, 1) }
    }
}
