package org.tenshu.file.test

import org.tenshu.file.proxy.TextExtraction
import org.tenshu.file.proxy.TextExtractor
import org.tenshu.file.proxy.TextKind

/**
 * A [TextExtractor] a test scripts: it decodes bytes as UTF-8 unless told to fail or throw, and
 * records what it was handed.
 *
 * ⚠⚠ **Test-only by where it lives.** `:file-service-test-utils` is on no production classpath, so
 * this cannot be bound by mistake — the rule Control-on-iOS paid for: a fake is opt-in, never a
 * default.
 */
class FakeTextExtractor(
    override val id: String = "fake",
    override val version: Int = 1,
    override val kind: TextKind = TextKind.TEXT_LAYER,
    override val maxBytes: Int = 1 shl 20,
    private val extensions: Set<String> = setOf("fake"),
) : TextExtractor {

    /** Every call's byte count and whether it was cut short, in order. */
    val calls = mutableListOf<Pair<Int, Boolean>>()

    /** Bytes that decode to one of these fail, as a format the extractor cannot read would. */
    val failOn = mutableSetOf<String>()

    /** Bytes that decode to one of these throw, as a parser on a hostile file would. */
    val throwOn = mutableSetOf<String>()

    override fun handles(fileName: String): Boolean = fileName.substringAfterLast('.', "").lowercase() in extensions

    override fun extract(bytes: ByteArray, cutShort: Boolean): TextExtraction {
        calls += bytes.size to cutShort
        val text = bytes.decodeToString()
        if (text in throwOn) throw IllegalStateException("a parser's stack trace")
        if (text in failOn) return TextExtraction.Failed("scripted failure")
        return TextExtraction.Text(text)
    }
}
