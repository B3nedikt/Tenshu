package app.tenshu.ui.layout

import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.tenshu.ui.preview.PreviewBox

/**
 * A single-column page that centres its content while it fits and scrolls once it does not.
 *
 * ### When to use
 *
 * For form-like and message-like full screens (welcome, sign-in, confirmations, a locked screen):
 * a short stack of text, fields and buttons whose last element is usually the action. A fixed
 * `Column` with `Arrangement.Center` pushes that action off the bottom in landscape or at large
 * text; this page keeps every element reachable by scrolling and keeps it above the keyboard.
 * Lists of unbounded length want a `LazyColumn` instead.
 *
 * ### Variants
 *
 *  - Default: centred vertically while the content is shorter than the viewport.
 *  - `verticalArrangement = Arrangement.spacedBy(…)` (or `Top`): a top-aligned form.
 *  - Inside a `Scaffold`: pass its padding as [innerPadding]. The page consumes those insets before
 *    applying its own, so no bar is counted twice.
 *  - Without a `Scaffold`: the page keeps its content clear of the system bars, the camera cutout
 *    and the keyboard by itself.
 *
 * ### Accessibility
 *
 * The scroll container exposes scroll semantics, so a screen reader and keyboard focus can reach
 * every child; a focused text field is brought into view above the keyboard.
 *
 * @param innerPadding the padding a surrounding `Scaffold` hands its content.
 * @param maxWidth the widest the column grows; it is centred in wider windows.
 * @param contentPadding padding inside the scrolled area.
 */
@Composable
fun AppScrollingPage(
    modifier: Modifier = Modifier,
    innerPadding: PaddingValues = PaddingValues(0.dp),
    maxWidth: Dp = 560.dp,
    contentPadding: PaddingValues = PaddingValues(24.dp),
    verticalArrangement: Arrangement.Vertical = Arrangement.Center,
    horizontalAlignment: Alignment.Horizontal = Alignment.CenterHorizontally,
    scrollState: ScrollState = rememberScrollState(),
    content: @Composable ColumnScope.() -> Unit,
) {
    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .padding(innerPadding)
            .consumeWindowInsets(innerPadding)
            .windowInsetsPadding(WindowInsets.safeDrawing),
        contentAlignment = Alignment.TopCenter,
    ) {
        val viewportHeight = maxHeight
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(scrollState),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = maxWidth)
                    .fillMaxWidth()
                    .heightIn(min = viewportHeight)
                    .padding(contentPadding),
                verticalArrangement = verticalArrangement,
                horizontalAlignment = horizontalAlignment,
                content = content,
            )
        }
    }
}

@Preview
@Composable
private fun AppScrollingPagePreview() = PreviewBox {
    AppScrollingPage {
        Text("Welcome", style = MaterialTheme.typography.headlineMedium)
        Text("A short body that fits on any screen.")
        Button(onClick = {}) { Text("Continue") }
    }
}

@Preview
@Composable
private fun AppScrollingPageDarkPreview() = PreviewBox(useDarkTheme = true) {
    AppScrollingPage(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        repeat(12) { Text("Paragraph ${it + 1}") }
        Button(onClick = {}) { Text("Continue") }
    }
}
