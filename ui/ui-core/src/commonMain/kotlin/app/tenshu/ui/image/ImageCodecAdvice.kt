package app.tenshu.ui.image

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.tenshu.ui.resources.Res
import app.tenshu.ui.resources.image_codec_heif_missing
import app.tenshu.ui.resources.image_codec_hevc_missing
import app.tenshu.ui.resources.image_codec_open_store
import app.tenshu.ui.resources.image_codec_raw_missing
import app.tenshu.ui.preview.PreviewBox
import androidx.compose.ui.tooling.preview.Preview
import org.jetbrains.compose.resources.stringResource

/**
 * What this device can tell the user about a picture whose bytes it holds but cannot decode — a typed
 * answer, worded by [AppImageCodecAdviceNote] from `:ui-core`'s catalogue (it is the same in every app).
 */
enum class ImageCodecAdvice(
    /** The Microsoft Store page of the extension to install; `null` when there is nothing to install. */
    val storeUri: String?,
) {
    /** Nothing to suggest: the format is not one this device opens. */
    NONE(null),

    /** A HEIC/HEIF on Windows without the Store's *HEIF Image Extension*, WIC's HEIF codec. */
    INSTALL_HEIF_EXTENSIONS(HEIF_EXTENSIONS_STORE_URI),

    /**
     * A HEIC/HEIF on Windows that has the HEIF codec but not the *HEVC Video Extensions* its HEVC
     * payload needs — the common case on a PC where HEIF came preinstalled.
     */
    INSTALL_HEVC_EXTENSIONS(HEVC_EXTENSIONS_STORE_URI),

    /**
     * A camera raw on Windows whose raw decoder cannot decode: the Store's *Raw Image Extension* is
     * missing (Windows registers the decoder either way, and it hands every file to that extension).
     */
    INSTALL_RAW_EXTENSION(RAW_EXTENSION_STORE_URI),
}

/**
 * The advice for [fileName] on this device. ⚠ On Windows the first answer for a HEIC or a camera raw
 * probes WIC (COM, the codec DLLs and one decode), so the desktop actual moves that off the caller's
 * thread; the answer is cached after.
 */
expect suspend fun imageCodecAdvice(fileName: String): ImageCodecAdvice

/**
 * The Microsoft Store page of the free *HEIF Image Extension* (product 9PMMSR1CGPWG).
 */
const val HEIF_EXTENSIONS_STORE_URI: String = "ms-windows-store://pdp/?ProductId=9PMMSR1CGPWG"

/**
 * The Microsoft Store page of the *HEVC Video Extensions* (product 9NMZLZ57R3T7). ⚠ That listing is the
 * paid one anyone can buy; the free *HEVC Video Extensions from Device Manufacturer* (9N4WGH0Z6VHQ) is
 * offered only on some PCs, so the copy names the extension and not its price.
 */
const val HEVC_EXTENSIONS_STORE_URI: String = "ms-windows-store://pdp/?ProductId=9NMZLZ57R3T7"

/**
 * The Microsoft Store page of the free *Raw Image Extension* (product 9NCTDW2W1BH8, Microsoft's LibRaw-based
 * camera-raw codec; checked against the Store's catalogue with `winget show --source msstore`).
 */
const val RAW_EXTENSION_STORE_URI: String = "ms-windows-store://pdp/?ProductId=9NCTDW2W1BH8"

/** Whether [fileName] names a HEIC/HEIF by its extension. */
fun isHeifName(fileName: String): Boolean =
    fileName.substringAfterLast('.', "").lowercase().let { it == "heic" || it == "heif" }

/**
 * The camera-raw extensions, lower case. ⚠ A copy of `:file-service`'s `CAMERA_RAW_EXTENSIONS`, which this
 * module cannot reach; `CameraRawListsAgreeTest` (`:drive-shared-ui`) fails when the two drift.
 */
val CAMERA_RAW_EXTENSIONS: Set<String> = setOf(
    "dng", "cr2", "cr3", "crw", "nef", "nrw", "arw", "srf", "sr2", "orf", "rw2", "rwl", "raf",
    "pef", "srw", "x3f", "3fr", "fff", "iiq", "mos", "erf", "kdc", "dcr", "mrw", "mef",
)

/** Whether [fileName] names a camera raw (DNG, CR2, CR3, NEF, ARW, …) by its extension. */
fun isCameraRawName(fileName: String): Boolean =
    fileName.substringAfterLast('.', "").lowercase() in CAMERA_RAW_EXTENSIONS

/**
 * Tells the user which image extension this PC is missing and offers a button that opens its Store page.
 *
 * ### When to use
 *
 * Where a viewer holds a picture's bytes but cannot decode them, and [imageCodecAdvice] answered
 * something other than [ImageCodecAdvice.NONE]. It draws nothing for [ImageCodecAdvice.NONE] — each app
 * keeps its own wording for a format there is nothing to install for, so the caller still owns that
 * branch. Not for a picture that is missing or still downloading.
 *
 * ### Variants
 *
 * - [ImageCodecAdvice.INSTALL_HEIF_EXTENSIONS] — names the *HEIF Image Extension*.
 * - [ImageCodecAdvice.INSTALL_HEVC_EXTENSIONS] — names the *HEVC Video Extensions*.
 * - [ImageCodecAdvice.INSTALL_RAW_EXTENSION] — names the *Raw Image Extension* (camera raw).
 *
 * All carry the same Store button; only the message differs.
 *
 * ### Accessibility
 *
 * The message is plain text read in order, followed by one labelled button ("open the Store"), which
 * is the only focus stop. Opening the Store on a PC with no handler for its scheme does nothing
 * rather than failing.
 *
 * @param advice what to say; [ImageCodecAdvice.NONE] draws nothing.
 * @param color the message's colour, so it reads on the caller's background (a dark viewer passes
 *   `onSurface`).
 */
@Composable
fun AppImageCodecAdviceNote(
    advice: ImageCodecAdvice,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    val message = when (advice) {
        ImageCodecAdvice.NONE -> return
        ImageCodecAdvice.INSTALL_HEIF_EXTENSIONS -> Res.string.image_codec_heif_missing
        ImageCodecAdvice.INSTALL_HEVC_EXTENSIONS -> Res.string.image_codec_hevc_missing
        ImageCodecAdvice.INSTALL_RAW_EXTENSION -> Res.string.image_codec_raw_missing
    }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text = stringResource(message), color = color, textAlign = TextAlign.Center)
        val uri = advice.storeUri
        if (uri != null) {
            val uriHandler = LocalUriHandler.current
            OutlinedButton(
                // ⚠ A PC with no Store (LTSC, a locked-down image) has no handler for the scheme.
                onClick = { runCatching { uriHandler.openUri(uri) } },
                modifier = Modifier.padding(top = 16.dp),
            ) {
                Text(stringResource(Res.string.image_codec_open_store))
            }
        }
    }
}

@Preview
@Composable
private fun AppImageCodecAdviceNoteHeifPreview() = PreviewBox {
    AppImageCodecAdviceNote(ImageCodecAdvice.INSTALL_HEIF_EXTENSIONS)
}

@Preview
@Composable
private fun AppImageCodecAdviceNoteHevcDarkPreview() = PreviewBox(useDarkTheme = true) {
    AppImageCodecAdviceNote(ImageCodecAdvice.INSTALL_HEVC_EXTENSIONS)
}

@Preview
@Composable
private fun AppImageCodecAdviceNoteRawPreview() = PreviewBox {
    AppImageCodecAdviceNote(ImageCodecAdvice.INSTALL_RAW_EXTENSION)
}
