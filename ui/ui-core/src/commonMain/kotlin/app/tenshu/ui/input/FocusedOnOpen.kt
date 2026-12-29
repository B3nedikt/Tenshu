package app.tenshu.ui.input

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.flow.first

/**
 * Gives the field focus once, when it first appears — for a dialog or sheet whose only purpose is
 * the one text input, so the keyboard is up without a second tap.
 *
 * Call it inside the dialog's content, not beside the dialog: the window whose focus is awaited
 * is the one this is composed in. On Android a dialog is its own window, and focus requested
 * before that window has input focus moves the cursor but leaves the keyboard down.
 */
@Composable
fun Modifier.focusedOnOpen(): Modifier {
    val focusRequester = remember { FocusRequester() }
    val windowInfo = LocalWindowInfo.current
    LaunchedEffect(focusRequester) {
        snapshotFlow { windowInfo.isWindowFocused }.first { it }
        runCatching { focusRequester.requestFocus() }
    }
    return focusRequester(focusRequester)
}

/**
 * [AppTextField] for a field that opens already holding text the user is about to replace: it
 * takes focus as [focusedOnOpen] does, with [selection] of the opening text selected, so typing
 * replaces that part and a tap or arrow key keeps it. The whole text by default.
 *
 * The caller still owns the text alone; the selection is kept here.
 */
@Composable
fun AppTextFieldSelectedOnOpen(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    selection: (String) -> TextRange = { TextRange(0, it.length) },
    label: String? = null,
    placeholder: String? = null,
    supportingText: String? = null,
    errorText: String? = null,
) {
    val field = rememberOpenSelection(value, onValueChange, selection)
    AppTextField(
        value = field.value,
        onValueChange = field.onValueChange,
        modifier = modifier.focusedOnOpen(),
        label = label,
        placeholder = placeholder,
        supportingText = supportingText,
        errorText = errorText,
    )
}

/**
 * What a text field takes when it should open with [selection] applied to the text it opens
 * with. For a field that is not an [AppTextField]; pair it with [focusedOnOpen], since a
 * selection shows only once the field has focus.
 *
 * The caller owns [text] alone, and may refuse or rewrite an edit in [onTextChange] as usual.
 * Only for a field that takes focus: a selection is drawn in an unfocused field too.
 */
@Composable
fun rememberOpenSelection(
    text: String,
    onTextChange: (String) -> Unit,
    selection: (String) -> TextRange = { TextRange(0, it.length) },
): OpenSelection {
    var field by remember { mutableStateOf(TextFieldValue(text, selection(text))) }
    // The text last handed to the field or reported by it, so that two edits between
    // compositions are each compared with the one before and not with a stale [text].
    var lastText by remember(text) { mutableStateOf(text) }
    val shown = if (field.text == text) field else field.copy(text = text)
    return OpenSelection(shown) { next ->
        field = next
        val changed = next.text != lastText
        lastText = next.text
        if (changed) onTextChange(next.text)
    }
}

/** A text field's `value` and `onValueChange`, from [rememberOpenSelection]. */
class OpenSelection(val value: TextFieldValue, val onValueChange: (TextFieldValue) -> Unit)

/** The cursor after the last character: for text the user adds to more often than replaces. */
fun endOfText(text: String): TextRange = TextRange(text.length)

/** The part of a file name before its extension; all of a name that has none. */
fun fileNameStem(name: String): TextRange {
    val dot = name.lastIndexOf('.')
    return TextRange(0, if (dot > 0) dot else name.length)
}
