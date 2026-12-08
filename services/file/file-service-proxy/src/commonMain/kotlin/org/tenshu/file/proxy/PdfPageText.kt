package org.tenshu.file.proxy

/**
 * One PDF page's text as a platform's engine gives it, in the line breaks and characters the index
 * and the amount rules expect (`drive-content-search.md` §20). ⚠ It cannot make two engines agree:
 * their spacing still differs, which is why a mention's key counts letters and digits, never
 * characters (`AmountMentionWriter.keyPositions`).
 */
object PdfPageText {

    /**
     * `\n` line breaks (the engine on Android gives `\r\n`), and no control characters: a soft
     * hyphen or a marker an engine writes as a control code becomes nothing, a tab a space.
     */
    fun normalise(page: String): String = buildString(page.length) {
        var index = 0
        while (index < page.length) {
            val char = page[index]
            when {
                char == '\r' -> {
                    append('\n')
                    if (index + 1 < page.length && page[index + 1] == '\n') index++
                }
                char == '\n' -> append('\n')
                char == '\t' -> append(' ')
                char < ' ' || char == '\u007F' -> Unit
                else -> append(char)
            }
            index++
        }
    }
}
