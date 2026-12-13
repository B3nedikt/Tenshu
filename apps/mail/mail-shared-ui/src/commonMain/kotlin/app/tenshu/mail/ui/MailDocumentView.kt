package app.tenshu.mail.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import app.tenshu.mail.shared.resources.*
import org.jetbrains.compose.resources.stringResource
import org.tenshu.mail.MailBlock
import org.tenshu.mail.MailDocument
import org.tenshu.mail.MailHtml
import org.tenshu.mail.MailRun

/**
 * An HTML body, rendered from its sanitised [MailDocument] (`docs/proposals/mail-private-email-service.md`
 * §3.9 *Showing an HTML body*).
 *
 * ⚠⚠ Loads nothing: an image is drawn only from [images], which the caller fills when the user
 * asks (`MailImages`), and is otherwise a placeholder with its `alt` text. A link opens only
 * through [onLink], which asks first ([LinkConfirmation]). Nesting is already bounded by the
 * document.
 */
@Composable
/**
 * [document] as Compose text. [imageOf] is the loaded image a run names, if any: ⚠ the caller's
 * lookup, so a run can be answered only from what belongs to its own message.
 */
internal fun MailDocumentView(document: MailDocument, imageOf: (MailRun) -> ImageBitmap?, onLink: (String) -> Unit) {
    val linkStyle = TextLinkStyles(SpanStyle(color = MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.Underline))
    val imageColor = MaterialTheme.colorScheme.onSurfaceVariant
    val quoteBar = MaterialTheme.colorScheme.outlineVariant
    val unnamedImage = stringResource(Res.string.mail_image_placeholder)
    val namedImage = stringResource(Res.string.mail_image_placeholder_named, ALT)
    val density = LocalDensity.current
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (block in document.blocks) {
                // ⚠ Intrinsic sizes only for a quoted block, whose bars need its height: they lay the
                // text out once more, and a block can be most of a 2 MiB body.
                val rowModifier = if (block.quoteDepth > 0) Modifier.height(IntrinsicSize.Min) else Modifier
                Row(rowModifier.padding(start = (block.listDepth * 16).dp)) {
                    repeat(block.quoteDepth) {
                        Box(Modifier.width(3.dp).fillMaxHeight().background(quoteBar))
                        Spacer(Modifier.width(10.dp))
                    }
                    block.marker?.let {
                        Text(it, Modifier.width(24.dp))
                    }
                    when (block.kind) {
                        MailBlock.Kind.RULE -> HorizontalDivider(Modifier.weight(1f).padding(vertical = 4.dp))
                        else -> Text(
                            block.annotated({ alt -> if (alt.isEmpty()) unnamedImage else namedImage.replace(ALT, alt) }, imageOf, linkStyle, imageColor, onLink),
                            modifier = Modifier.weight(1f),
                            inlineContent = block.inlineImages(imageOf, density),
                            style = when {
                                block.kind == MailBlock.Kind.HEADING && block.headingLevel <= 1 -> MaterialTheme.typography.titleLarge
                                block.kind == MailBlock.Kind.HEADING && block.headingLevel == 2 -> MaterialTheme.typography.titleMedium
                                block.kind == MailBlock.Kind.HEADING -> MaterialTheme.typography.titleSmall
                                block.kind == MailBlock.Kind.PREFORMATTED -> MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
                                else -> MaterialTheme.typography.bodyLarge
                            },
                        )
                    }
                }
            }
        }
    }
}

/** Stands in for an image's `alt` in its placeholder string, which is resolved once per body. */
private const val ALT = "\uE000"

/** The inline content id of the image in run [index] of a block. */
private fun imageId(index: Int) = "mail-image-$index"

/**
 * The loaded images of this block, each at its own size in dp, scaled down to fit
 * [MAX_IMAGE_WIDTH] by [MAX_IMAGE_HEIGHT].
 */
private fun MailBlock.inlineImages(imageOf: (MailRun) -> ImageBitmap?, density: Density): Map<String, InlineTextContent> =
    runs.withIndex().mapNotNull { (index, run) ->
        val bitmap = (if (run.image) imageOf(run) else null) ?: return@mapNotNull null
        val scale = minOf(1f, MAX_IMAGE_WIDTH / bitmap.width, MAX_IMAGE_HEIGHT / bitmap.height)
        val width = (bitmap.width * scale).coerceAtLeast(1f)
        val height = (bitmap.height * scale).coerceAtLeast(1f)
        imageId(index) to with(density) {
            InlineTextContent(Placeholder(width.dp.toSp(), height.dp.toSp(), PlaceholderVerticalAlign.TextBottom)) {
                Image(bitmap, contentDescription = run.text.ifEmpty { null }, modifier = Modifier.fillMaxSize().testTag("mail-inline-image"), contentScale = ContentScale.Fit)
            }
        }
    }.toMap()

private const val MAX_IMAGE_WIDTH = 560f
private const val MAX_IMAGE_HEIGHT = 800f

private fun MailBlock.annotated(
    placeholder: (String) -> String,
    imageOf: (MailRun) -> ImageBitmap?,
    linkStyle: TextLinkStyles,
    imageColor: Color,
    onLink: (String) -> Unit,
): AnnotatedString = buildAnnotatedString {
    for ((index, run) in runs.withIndex()) {
        val text = if (run.image) placeholder(run.text) else run.text
        if (run.image && imageOf(run) != null) {
            val target = run.link
            if (target != null) {
                withLink(LinkAnnotation.Clickable(target, linkStyle) { onLink(target) }) { appendInlineContent(imageId(index), text) }
            } else {
                appendInlineContent(imageId(index), text)
            }
            continue
        }
        val style = run.style(imageColor)
        val target = run.link
        if (target != null) {
            withLink(LinkAnnotation.Clickable(target, linkStyle) { onLink(target) }) { withStyle(style) { append(text) } }
        } else {
            withStyle(style) { append(text) }
        }
    }
}

private fun MailRun.style(imageColor: Color): SpanStyle {
    val decorations = listOfNotNull(TextDecoration.Underline.takeIf { underline }, TextDecoration.LineThrough.takeIf { strike })
    return SpanStyle(
        fontWeight = if (bold) FontWeight.Bold else null,
        fontStyle = if (italic || image) FontStyle.Italic else null,
        fontFamily = if (code) FontFamily.Monospace else null,
        textDecoration = if (decorations.isEmpty()) null else TextDecoration.combine(decorations),
        color = if (image) imageColor else Color.Unspecified,
    )
}

/**
 * Asks before opening [target], and shows it whole: a link's text is the sender's and may name
 * another place than the one it opens.
 */
@Composable
internal fun LinkConfirmation(target: String, onDismiss: () -> Unit) {
    val uriHandler = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("mail-link-confirm"),
        title = { Text(stringResource(Res.string.mail_link_open_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(Res.string.mail_link_open_body))
                // The host on its own: the part of a long target that says where it goes.
                MailHtml.linkHost(target)?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
                SelectionContainer { Text(target, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                // A browser that cannot be started is not this screen's failure to report.
                runCatching { uriHandler.openUri(target) }
            }) { Text(stringResource(Res.string.mail_link_open)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(Res.string.mail_cancel)) } },
    )
}
