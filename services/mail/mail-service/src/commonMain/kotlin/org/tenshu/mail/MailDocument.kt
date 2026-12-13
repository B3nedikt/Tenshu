package org.tenshu.mail

/**
 * An HTML body as text and structure: what [MailHtml.toDocument] returns
 * (`docs/proposals/mail-private-email-service.md` §3.9 *Showing an HTML body*).
 *
 * ⚠⚠ **Nothing in it runs, and nothing in it loads unless the user asks.** It holds text, a few
 * styles, link targets that are `http` or `https`, and image sources that are `https`. A renderer
 * shows an image as a placeholder with its `alt` text until the user chooses to load the images of
 * that message: a fetch tells the sender the message was opened, and from which address. Tables,
 * frames, forms and every attribute but a link's target and an image's `alt` and source are gone.
 */
data class MailDocument(val blocks: List<MailBlock>)

/** One block of a [MailDocument]: a paragraph, heading, preformatted text or rule. */
data class MailBlock(
    val kind: Kind,
    val runs: List<MailRun>,
    /** How many quotes this block is inside, at most [MailHtml.MAX_DEPTH]. */
    val quoteDepth: Int = 0,
    /** How many lists this block is inside, at most [MailHtml.MAX_DEPTH]. */
    val listDepth: Int = 0,
    /** A list item's bullet (`•`) or number (`3.`), on the item's first block only. */
    val marker: String? = null,
    /** 1 to 6 for a [Kind.HEADING], else 0. */
    val headingLevel: Int = 0,
) {
    enum class Kind { PARAGRAPH, HEADING, PREFORMATTED, RULE }
}

/** A stretch of a block's text in one style. */
data class MailRun(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strike: Boolean = false,
    val code: Boolean = false,
    /** An `http` or `https` target; any other scheme is dropped and its text stays plain. */
    val link: String? = null,
    /** An image the body names: [text] is its `alt`, possibly empty. */
    val image: Boolean = false,
    /**
     * An image's source when it is `https`, without a user part or invisible characters; `null`
     * for any other source, which is never loaded. ⚠⚠ Loaded only when the user asks.
     */
    val imageSource: String? = null,
    /**
     * The `Content-ID` a `cid:` source names: a part of this same message, so drawing it loads
     * nothing from anywhere. ⚠⚠ Never an [imageSource]: those are fetched from the sender's address.
     */
    val imageCid: String? = null,
)
