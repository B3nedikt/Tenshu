package app.tenshu.fit.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** One reading in a [StatGrid]. */
data class StatGridCell(
    val value: String,
    val unit: String?,
    val label: String,
    val icon: ImageVector? = null,
)

/**
 * A workout's readings as a grid of hairline-divided cells: three to a row, or two where the window
 * is narrow or the text large ([statGridColumns]). Every cell in a row is as tall as the tallest, so
 * a label that wraps does not leave its neighbours short, and in two columns the unit sits on a line
 * of its own under the number.
 */
@Composable
fun StatGrid(cells: List<StatGridCell>, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val columns = statGridColumns(maxWidth, LocalDensity.current.fontScale)
        val unitBelow = columns < STAT_GRID_WIDE_COLUMNS
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.outlineVariant,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                cells.chunked(columns).forEach { rowCells ->
                    Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(1.dp)) {
                        rowCells.forEach { cell ->
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.weight(1f).fillMaxHeight().testTag(STAT_GRID_CELL_TAG),
                            ) {
                                Box(Modifier.padding(horizontal = 8.dp, vertical = 12.dp)) {
                                    StatCell(
                                        value = cell.value,
                                        unit = cell.unit,
                                        label = cell.label,
                                        icon = cell.icon,
                                        unitBelow = unitBelow,
                                    )
                                }
                            }
                        }
                        // A short last row keeps the columns of the rows above it.
                        repeat(columns - rowCells.size) {
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                            ) {}
                        }
                    }
                }
            }
        }
    }
}

/** Three cells to a row, or two where the grid itself is under 300 dp wide or the text is large. */
internal fun statGridColumns(width: Dp, fontScale: Float): Int =
    if (width < 300.dp || fontScale >= 1.5f) STAT_GRID_NARROW_COLUMNS else STAT_GRID_WIDE_COLUMNS

/** Whether a row that shares its width between several items has too little of it for their names. */
internal fun largeTextOnAPhone(width: Dp, fontScale: Float): Boolean = width < 600.dp && fontScale >= 1.5f

private const val STAT_GRID_WIDE_COLUMNS = 3
private const val STAT_GRID_NARROW_COLUMNS = 2

/** Test handle for one reading in a [StatGrid]. */
const val STAT_GRID_CELL_TAG = "statGridCell"
