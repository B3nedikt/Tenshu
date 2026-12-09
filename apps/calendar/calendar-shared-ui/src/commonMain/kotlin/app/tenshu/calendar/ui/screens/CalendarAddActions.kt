package app.tenshu.calendar.ui.screens

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import app.tenshu.calendar.shared.resources.Res
import app.tenshu.calendar.shared.resources.calendar_add_calendar
import app.tenshu.calendar.shared.resources.calendar_add_copy_supporting
import app.tenshu.calendar.shared.resources.calendar_add_new_supporting
import app.tenshu.calendar.shared.resources.calendar_add_subscribe_supporting
import app.tenshu.calendar.shared.resources.calendar_copy_from_device
import app.tenshu.calendar.shared.resources.calendar_new_calendar
import app.tenshu.calendar.shared.resources.calendar_subscribe_title
import app.tenshu.calendar.ui.external.DeviceKind
import app.tenshu.calendar.ui.external.word
import app.tenshu.ui.chrome.AppBottomSheet
import app.tenshu.ui.chrome.AppFab
import app.tenshu.ui.chrome.AppListItem
import app.tenshu.ui.theme.spacing
import org.jetbrains.compose.resources.stringResource

/**
 * The ways a calendar can be added.
 *
 * @param onCopyFromDevice `null` where this device has no calendar store to read, which leaves the
 *   option out. ⚠⚠ It reads the user's real system calendars, so it runs only from an explicit
 *   choice of this option, and the permission prompt belongs inside it.
 */
internal class CalendarAddActions(
    val onNew: () -> Unit,
    val onSubscribe: () -> Unit,
    val onCopyFromDevice: (() -> Unit)?,
    val deviceKind: DeviceKind,
)

private class CalendarAddOption(
    val icon: ImageVector,
    val title: String,
    val supporting: String,
    val onClick: () -> Unit,
)

/** ⚠ One list behind both surfaces, so the phone sheet and the desktop menu cannot drift apart. */
@Composable
private fun CalendarAddActions.options(): List<CalendarAddOption> = buildList {
    add(
        CalendarAddOption(
            icon = Icons.Default.Add,
            title = stringResource(Res.string.calendar_new_calendar),
            supporting = stringResource(Res.string.calendar_add_new_supporting),
            onClick = onNew,
        ),
    )
    add(
        CalendarAddOption(
            icon = Icons.Default.Link,
            title = stringResource(Res.string.calendar_subscribe_title),
            supporting = stringResource(Res.string.calendar_add_subscribe_supporting),
            onClick = onSubscribe,
        ),
    )
    onCopyFromDevice?.let { copy ->
        add(
            CalendarAddOption(
                icon = if (deviceKind == DeviceKind.PHONE) Icons.Default.PhoneAndroid else Icons.Default.Computer,
                title = stringResource(Res.string.calendar_copy_from_device, deviceKind.word()),
                supporting = stringResource(Res.string.calendar_add_copy_supporting),
                onClick = copy,
            ),
        )
    }
}

/**
 * The phone's add control: one FAB that opens a sheet naming each option (`ui-agent.md` §8.1, the
 * Drive and Contacts shape).
 */
@Composable
internal fun CalendarAddFab(actions: CalendarAddActions, modifier: Modifier = Modifier) {
    var sheetOpen by remember { mutableStateOf(false) }

    AppBottomSheet(visible = sheetOpen, onDismissRequest = { sheetOpen = false }) {
        Column(Modifier.fillMaxWidth().padding(vertical = MaterialTheme.spacing.s)) {
            actions.options().forEach { option ->
                AppListItem(
                    headline = option.title,
                    supportingText = option.supporting,
                    onClick = {
                        sheetOpen = false
                        option.onClick()
                    },
                    leadingContent = { Icon(option.icon, contentDescription = null) },
                )
            }
        }
    }

    AppFab(
        modifier = modifier,
        onClick = { sheetOpen = true },
        icon = Icons.Default.Add,
        contentDescription = stringResource(Res.string.calendar_add_calendar),
    )
}

/**
 * The wide-window add control: a toolbar `+` with a labelled menu.
 *
 * ⚠ A menu rather than the phone's sheet: it opens at the pointer, and a sheet rising from the
 * bottom of a desktop window is the same phone tell `CalendarPane` removes by dropping its FAB.
 */
@Composable
internal fun CalendarAddMenuButton(actions: CalendarAddActions, modifier: Modifier = Modifier) {
    var menuOpen by remember { mutableStateOf(false) }

    Box(modifier) {
        IconButton(onClick = { menuOpen = true }) {
            Icon(Icons.Default.Add, contentDescription = stringResource(Res.string.calendar_add_calendar))
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            actions.options().forEach { option ->
                DropdownMenuItem(
                    text = { Text(option.title) },
                    leadingIcon = { Icon(option.icon, contentDescription = null) },
                    onClick = {
                        menuOpen = false
                        option.onClick()
                    },
                )
            }
        }
    }
}
