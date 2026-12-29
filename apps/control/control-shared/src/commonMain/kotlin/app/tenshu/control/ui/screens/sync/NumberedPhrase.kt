package app.tenshu.control.ui.screens.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.tenshu.control.shared.resources.Res
import app.tenshu.control.shared.resources.recovery_phrase_word_description
import org.jetbrains.compose.resources.stringResource

/**
 * A recovery phrase shown as numbered words in a grid that wraps to the space it has.
 *
 * Every word is its own cell, numbered from 1, so nothing is lost to a line break or an ellipsis
 * and the user can check the count while writing it down. The number of columns follows the
 * width and the font scale ([phraseColumns]); at font scale 2.0 on a phone it is one word per row.
 * The grid is not a scroll container: put it in one.
 *
 * A screen reader reads each cell as "Word 3: …", and a test finds a cell by its word.
 */
@Composable
internal fun NumberedPhrase(
    phrase: String,
    modifier: Modifier = Modifier,
    wordStyle: TextStyle = MaterialTheme.typography.titleMedium,
) {
    val words = remember(phrase) { phraseWords(phrase) }
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val columns = phraseColumns(maxWidth, fontScale)
        val rows = (words.size + columns - 1) / columns
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (row in 0 until rows) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    for (col in 0 until columns) {
                        // Numbered across, like the entry grid: a screen reader walks a grid row by row.
                        val index = row * columns + col
                        val word = words.getOrNull(index)
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (word != null) PhraseCell(index + 1, word, wordStyle)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PhraseCell(number: Int, word: String, wordStyle: TextStyle) {
    val description = stringResource(Res.string.recovery_phrase_word_description, number, word)
    Row(
        modifier = Modifier.clearAndSetSemantics {
            contentDescription = description
            text = AnnotatedString(word)
        },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "$number.",
            style = wordStyle,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.widthIn(min = 32.dp),
        )
        Text(text = word, style = wordStyle.copy(fontFamily = FontFamily.Monospace))
    }
}

/** The words of [phrase], split on any run of whitespace. */
internal fun phraseWords(phrase: String): List<String> =
    phrase.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

/**
 * How many word columns fit in [width] at [fontScale]: one per 120 dp of width at normal text,
 * one per 240 dp at font scale 2.0, never fewer than one or more than four.
 */
internal fun phraseColumns(width: Dp, fontScale: Float): Int =
    (width.value / (PHRASE_CELL_WIDTH_DP * fontScale.coerceAtLeast(1f))).toInt().coerceIn(1, 4)

private const val PHRASE_CELL_WIDTH_DP = 120f
