package app.tenshu.mail.ui

import androidx.compose.ui.graphics.ImageBitmap

/**
 * Loads the remote images of an HTML body (`docs/proposals/mail-private-email-service.md` §3.9
 * *Showing an HTML body*). ⚠ A seam, not an `expect`: the shell binds it, so a test can count what
 * was fetched.
 *
 * ⚠⚠ **[load] is called only when the user asks to load a message's images.** A fetch goes to an address the
 * sender chose, so it tells the sender the message was opened, when, and from which IP address.
 */
interface MailImages {

    /**
     * Whether this platform can fetch a remote image at all. ⚠ `false` on Android, whose apps have
     * no network of their own (`AndroidMailImages`): the conversation then says images are not
     * loaded here, and offers neither *Load images* nor *Always load*.
     */
    val loadsRemote: Boolean get() = true

    /** The image at the `https` [source], decoded, or `null` if it could not be fetched or read. */
    suspend fun load(source: String): ImageBitmap?

    /**
     * [bytes] of a part of the message itself (`cid:`), decoded within the same bounds as [load]'s,
     * or `null`. Fetches nothing, so it needs no asking.
     */
    suspend fun decode(bytes: ByteArray): ImageBitmap?
}

/** The bounds every platform's [MailImages.decode] keeps to. */
object MailImageBounds {
    /** The most pixels an image may have and still be decoded. */
    const val MAX_PIXELS = 16_000_000L

    /** The longer side an image is kept at: twice the 800 dp it is drawn at, at most. */
    const val MAX_EDGE = 1_600
}
