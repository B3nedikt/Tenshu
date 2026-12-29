package app.tenshu.mail.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/**
 * [MailImages] on Android: a message's own `cid:` parts are decoded; remote images are not fetched.
 *
 * ⚠⚠ **Remote images do not load here, by decision, not by omission.** Every Tenshu Android app
 * strips `INTERNET` from its manifest so that all egress is Control's (House Rule #1 at the OS
 * boundary), and Mail does too. A fetch from this process is impossible, and the desktop app's
 * direct fetch would tell the sender this device's IP address. The fetch owed is one through
 * Control and a proxy (`mail-private-email-service.md` §3.9 *Not yet*); until then [loadsRemote] is
 * `false`, and the conversation pane says images are not loaded here instead of offering a button
 * that could only fail.
 *
 * The decode keeps the desktop bounds ([MailImageBounds]): the size is read from the header before
 * any pixel is, and the image is kept at no more than [MailImageBounds.MAX_EDGE] on its longer side.
 */
class AndroidMailImages : MailImages {

    override val loadsRemote: Boolean get() = false

    override suspend fun load(source: String): ImageBitmap? = null

    override suspend fun decode(bytes: ByteArray): ImageBitmap? = try {
        runInterruptible(Dispatchers.Default) { decodeBounded(bytes) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    } catch (e: OutOfMemoryError) {
        null
    }

    internal companion object {
        fun decodeBounded(bytes: ByteArray): ImageBitmap? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val width = bounds.outWidth
            val height = bounds.outHeight
            if (width <= 0 || height <= 0 || width.toLong() * height > MailImageBounds.MAX_PIXELS) return null
            // Subsample while decoding, so a large image is never held at full size.
            var sample = 1
            while (maxOf(width, height) / (sample * 2) >= MailImageBounds.MAX_EDGE) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
            val edge = maxOf(decoded.width, decoded.height)
            if (edge <= MailImageBounds.MAX_EDGE) return decoded.asImageBitmap()
            val scale = MailImageBounds.MAX_EDGE.toFloat() / edge
            val scaled = Bitmap.createScaledBitmap(
                decoded,
                (decoded.width * scale).roundToInt().coerceAtLeast(1),
                (decoded.height * scale).roundToInt().coerceAtLeast(1),
                true,
            )
            if (scaled !== decoded) decoded.recycle()
            return scaled.asImageBitmap()
        }
    }
}
