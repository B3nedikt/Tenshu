package org.tenshu.mail.common

import org.tenshu.mail.mime.ThunderbirdIndex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [ThunderbirdIndex]: a folder's `.msf`, read for each message's flags. */
class ThunderbirdIndexTest {

    /** The start of every `.msf`: its column names, then the values cells refer to. */
    private val head = """
        // <!-- <mdb:mork:z v="1.4"/> -->
        < <(a=c)> // (f=iso-8859-1)
          (80=ns:msg:db:row:scope:msgs:all)(81=subject)(83=message-id)
          (88=flags)(96=ns:msg:db:table:kind:msgs)(9C=storeToken)
          (A0=ns:msg:db:row:scope:dbfolderinfo:all)>

        <(A1=one@x)(A2=Hello)>
    """.trimIndent()

    private fun index(text: String): ThunderbirdIndex = assertNotNull(ThunderbirdIndex.read(text.encodeToByteArray()))

    /**
     * A message's flags are found by where it starts in the file (`storeToken`), and the last
     * transaction that set them wins; an aborted one changes nothing.
     */
    @Test
    fun flagsAreFoundByOffsetAsTheLastTransactionLeftThem() {
        val msf = head + """

            {1:^80 {(k^96:c)(s=9)}
              [0(^81^A2)(^83^A1)(^88=1)(^9C=0)]
              [1BC(^83=two@x)(^88=0)(^9C=444)]}
            [1:^A0(^88=3)]
            @$${'$'}{2{@
            [-1BC:^80(^83=two@x)(^88=5)(^9C=444)]
            @$${'$'}}2}@
            @$${'$'}{3{@
            [1BC:^80(^88=8)]
            @$${'$'}}~~}@
        """.trimIndent()
        val index = index(msf)
        assertEquals(2, index.size, "the folder's own row is not a message")
        assertEquals(ThunderbirdIndex.READ, index.flagsOf(0, "one@x"))
        assertEquals(ThunderbirdIndex.READ or ThunderbirdIndex.MARKED, index.flagsOf(444, "two@x"))
        assertNull(index.flagsOf(10, "one@x"), "no message starts there")
    }

    /**
     * ⚠⚠ An offset names a place in the file, not a message: a row recording another
     * `Message-ID` is not this message's, the index being older than the file.
     */
    @Test
    fun aRowForAnotherMessageIsNotUsed() {
        val index = index(head + "\n{1:^80 [5(^83=old@x)(^88=1)(^9C=100)][6(^88=4)(^9C=200)]}")
        assertNull(index.flagsOf(100, "new@x"))
        assertEquals(ThunderbirdIndex.READ, index.flagsOf(100, "old@x"))
        // A row or a message with no `Message-ID` is taken at its offset.
        assertEquals(ThunderbirdIndex.MARKED, index.flagsOf(200, "any@x"))
        assertEquals(ThunderbirdIndex.READ, index.flagsOf(100, ""))
    }

    /**
     * ⚠ Without a `storeToken` a row's key is the offset only in a local folder; an IMAP folder's
     * key is the message's UID. So a key is used only with a matching `Message-ID`.
     */
    @Test
    fun aKeyAloneNeedsTheMessageId() {
        val index = index(head + "\n{1:^80 [10(^83=a@x)(^88=1)][20(^88=1)]}")
        assertEquals(ThunderbirdIndex.READ, index.flagsOf(0x10, "a@x"))
        assertNull(index.flagsOf(0x10, "b@x"))
        assertNull(index.flagsOf(0x20, "c@x"), "a key with no Message-ID could be any message")
        assertNull(index.flagsOf(0x20, ""))
    }

    /** Values are read as Mork writes them: `\` escapes, `$` and two hex digits, continued lines. */
    @Test
    fun escapedValuesAreReadAsWritten() {
        val index = index(head + "\n{1:^80 [1(^83=a\\)b${'$'}40x\\\n.y)(^88=1)(^9C=7)]}")
        assertEquals(ThunderbirdIndex.READ, index.flagsOf(7, "a)b@x.y"))
    }

    /** What is not an index, or is cut short, is no index: the import goes on without one. */
    @Test
    fun whatIsNotAnIndexIsNone() {
        assertNull(ThunderbirdIndex.read("From - Thu\nSubject: x\n\n".encodeToByteArray()))
        assertNull(ThunderbirdIndex.read(ByteArray(0)))
        assertNull(ThunderbirdIndex.read((head + "\n{1:^80 [1(^83=a@x)(^88=1").encodeToByteArray()))
        assertNull(ThunderbirdIndex.read((head + "\n{1:^80 [12345678901234567(^88=1)]}").encodeToByteArray()))
        // A transaction never ended leaves what came before it.
        val open = index(head + "\n{1:^80 [1(^88=1)(^9C=0)]}\n@$${'$'}{2{@\n[1(^88=0)")
        assertEquals(ThunderbirdIndex.READ, open.flagsOf(0, ""))
    }

    /**
     * A profile from before `storeToken` keeps the offset as `msgOffset`, in hexadecimal, until
     * Thunderbird next touches the row; a row with no flags (a deleted message's, its cells cut)
     * says nothing.
     */
    @Test
    fun anOlderRowsOffsetAndARowWithoutFlags() {
        val index = index(head + "\n< <(a=c)> (8D=msgOffset)>\n{1:^80 [99(^83=a@x)(^88=1)(^8D=1F4)][9A(^83=b@x)(^9C=600)]}")
        assertEquals(ThunderbirdIndex.READ, index.flagsOf(500, "a@x"))
        assertNull(index.flagsOf(600, "b@x"))
    }

    /** A damaged file is no index, never an exception that stops the import. */
    @Test
    fun aDamagedFileIsNoIndexNotAFailure() {
        for (tail in listOf("@$${'$'}{1{@ @$${'$'}}@", "@$${'$'}{1{@ [1:^80(^88=1)] @$${'$'}}", "{1:^80 [1(^88=1)(^83=${'$'}", "[1:^80(^88^ZZ)]")) {
            ThunderbirdIndex.read((head + "\n" + tail).encodeToByteArray())
        }
        // Many groups opened before one end are each read once, not each to the end.
        val many = head + "\n" + "@$${'$'}{1{@ ".repeat(200_000) + "@$${'$'}}1}@"
        assertNotNull(ThunderbirdIndex.read(many.encodeToByteArray()))
    }

    /**
     * ⚠⚠ Thunderbird ends its lines with CRLF and breaks a long line between an id and its value:
     * a real profile's every index has entries like `(A1` then an indented `=…)` on the next line.
     * A reader that wanted `=` straight after the id read none of them.
     */
    @Test
    fun aValueOnTheLineAfterItsIdIsRead() {
        val msf = listOf(
            "// <!-- <mdb:mork:z v=\"1.4\"/> -->",
            "< <(a=c)> // (f=iso-8859-1)",
            "  (80=ns:msg:db:row:scope:msgs:all)(83=message-id)(88=flags)(9C",
            "    =storeToken)>",
            "",
            "<(A1=one@x)(A2",
            "    =a long sender name <someone@example.org>)>",
            "{1:^80 {(k^96:c)(s=9)}",
            "  [1(^83^A1)(^88=1)(^9C",
            "    =0)]",
            "  [2(^83",
            "    ^A1)(^88",
            "    =5)(^9C=40)]}",
        ).joinToString("\r\n")
        val index = index(msf)
        assertEquals(ThunderbirdIndex.READ, index.flagsOf(0, "one@x"))
        assertEquals(ThunderbirdIndex.READ or ThunderbirdIndex.MARKED, index.flagsOf(40, "one@x"))
        // The second row's `Message-ID` came through its break too: another message is not it.
        assertNull(index.flagsOf(40, "other@x"))
    }

    /**
     * ⚠⚠ A message is gone only when the index surely no longer describes it: a doubt keeps it.
     */
    @Test
    fun aMessageIsGoneOnlyWhenTheIndexSurelyNoLongerDescribesIt() {
        val index = index(
            head + "\n{1:^80 [1(^83=a@x)(^88=1)(^9C=0)][2(^83=b@x)(^88=0)][3(^83=Odd@X> (note))(^9C=900)]" +
                "[4(^83=noflags@x)][-5]}",
        )
        assertTrue(index.isGone(100, "gone@x"))
        assertTrue(!index.isGone(100, "a@x"), "listed elsewhere")
        assertTrue(!index.isGone(100, "b@x"), "a row with no offset still lists its message")
        assertTrue(!index.isGone(100, "noflags@x"), "a row with no flags still lists its message")
        assertTrue(!index.isGone(100, "odd@x"), "the index keeps the field almost as written")
        assertTrue(!index.isGone(100, " <A@X> "), "compared without brackets, space or case")
        assertTrue(!index.isGone(100, "<>"), "no id at all")
        assertTrue(!index.isGone(100, ""))
        assertTrue(!index.isGone(0, "other@x"), "a place the index names")
        assertTrue(!index.isGone(901, "gone@x"), "stored after the index was last saved")
        assertTrue(index.isGone(899, "gone@x"), "a row with no flags still names its place")
        assertTrue(!index(head + "\n{1:^80 [1(^83=a@x)(^88=1)]}").isGone(0, "gone@x"), "an index naming no place")
    }
}
