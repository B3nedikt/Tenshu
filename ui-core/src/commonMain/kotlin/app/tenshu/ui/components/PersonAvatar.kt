package app.tenshu.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tenshu.ui.image.decodeToImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.absoluteValue

/**
 * A person's picture: their [photo] when there is one that decodes, otherwise the monogram —
 * [initials] on a tint derived from [colorKey], so the same person keeps the same colour across
 * devices and sessions. Contacts draws its people with this, and so does Drive's Share screen.
 *
 * The monogram is not a missing-image placeholder. Most people will never have a photo — a
 * contact handshake carries none, and a hand-typed contact has nothing to carry one — so it is
 * built to look deliberate.
 *
 * ⚠ Bytes that will not decode fall back to the monogram rather than to a broken-image glyph: a
 * card can embed a format this platform has no codec for, and a person whose picture the app
 * cannot read is still a person.
 *
 * @param initials what the monogram shows; `org.tenshu.contact.common.personInitials` is the rule.
 * @param colorKey a stable id for the person (a `personId`, else a key fingerprint) — never the
 *   name, which the user can change.
 */
@Composable
fun PersonAvatar(
    initials: String,
    colorKey: String,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    photo: ByteArray? = null,
) {
    // A photo decoded before (a row scrolled back in, a header opened again) is drawn in the first frame from
    // [AvatarBitmaps]; only a new one decodes, and the monogram shows until it lands.
    // ⚠ Off the UI thread: on desktop a photo Skia turns down goes to the macOS ImageIO helper, which is a process
    // spawn. A photo that does not decode is remembered too, so that spawn happens once, not per recomposition.
    val known = remember(photo) { photo?.let(AvatarBitmaps::lookup) }
    val bitmapState = remember(photo) { mutableStateOf(known?.bitmap) }
    if (photo != null && known == null) {
        LaunchedEffect(photo) {
            val decoded = withContext(Dispatchers.Default) { decodeToImageBitmap(photo, maxEdge = AVATAR_DECODE_EDGE) }
            AvatarBitmaps.store(photo, decoded)
            bitmapState.value = decoded
        }
    }
    val decoded = bitmapState.value
    if (decoded != null) {
        Image(
            bitmap = decoded,
            // A screen reader already reads the row's name, so naming the picture would stutter.
            contentDescription = null,
            modifier = modifier.size(size).clip(CircleShape),
            contentScale = ContentScale.Crop,
        )
        return
    }

    val palette = avatarPalette()
    val tint = palette[colorKey.hashCode().absoluteValue % palette.size]
    Box(
        modifier = modifier.size(size).background(tint, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initials,
            // Scaled from the circle so one composable serves a 40dp row and a 96dp header.
            style = MaterialTheme.typography.titleMedium.copy(
                fontSize = (size.value * 0.38f).sp,
                lineHeight = (size.value * 0.44f).sp,
            ),
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
    }
}

/** The longest edge an avatar is decoded to: a 96dp header at 4x density, rounded up. */
private const val AVATAR_DECODE_EDGE = 384

/**
 * Decoded avatars by content, most recently drawn last, so [PersonAvatar] can draw a photo it has decoded before
 * synchronously instead of flashing the monogram first.
 *
 * ⚠ Main thread only, so it needs no lock: [lookup] runs in composition and [store] in a `LaunchedEffect`, which
 * resumes on the composition's dispatcher after its off-thread decode.
 *
 * Bounded to [CAPACITY] entries: at most ≈ 14 MB of `ARGB_8888` bitmaps at [AVATAR_DECODE_EDGE], less for the
 * typical non-square, smaller photo. Keyed by content rather than by array, because a re-read hands over equal bytes in
 * a new array; the bytes are kept to rule out a hash collision.
 */
internal object AvatarBitmaps {

    private const val CAPACITY = 24

    /** One decode's outcome: [bitmap] is `null` for bytes that did not decode, which are not tried again. */
    class Entry(val bytes: ByteArray, val bitmap: ImageBitmap?)

    private val entries = LinkedHashMap<Int, Entry>()

    /** The earlier decode of [photo], or `null` if it was never decoded (or has been evicted). */
    fun lookup(photo: ByteArray): Entry? {
        val key = photo.contentHashCode()
        val entry = entries[key] ?: return null
        if (entry.bytes !== photo && !entry.bytes.contentEquals(photo)) return null
        // Re-inserted, so the map's insertion order is its recency order.
        entries.remove(key)
        entries[key] = entry
        return entry
    }

    fun store(photo: ByteArray, bitmap: ImageBitmap?) {
        val key = photo.contentHashCode()
        entries.remove(key)
        entries[key] = Entry(photo, bitmap)
        while (entries.size > CAPACITY) entries.remove(entries.keys.first())
    }

    /** For tests: forget every decode. */
    internal fun clear() = entries.clear()

    internal val size: Int get() = entries.size
}

/**
 * Muted surface tints rather than saturated colour: the monogram is identifying furniture, not an
 * accent, and it sits behind text that must stay legible in both themes.
 */
@Composable
private fun avatarPalette(): List<Color> = with(MaterialTheme.colorScheme) {
    listOf(
        primaryContainer,
        secondaryContainer,
        tertiaryContainer,
        surfaceContainerHighest,
    )
}
