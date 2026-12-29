package app.tenshu.photos.ui.setup

import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import app.tenshu.photos.shared.resources.Res
import app.tenshu.photos.shared.resources.*
import app.tenshu.photos.ui.faceGroupingRunsHere
import app.tenshu.photos.ui.petGroupingRunsHere
import app.tenshu.photos.ui.setup.SetupSheet.Feature
import app.tenshu.photos.ui.setup.SetupSheet.Status
import app.tenshu.photos.ui.setupOffersMobileData
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

const val SETUP_SHEET_TAG = "setup_sheet"
const val SETUP_CONTINUE_TAG = "setup_continue"
const val SETUP_SKIP_TAG = "setup_skip"
const val SETUP_MOBILE_TAG = "setup_mobile_data"
const val SETUP_TOTAL_TAG = "setup_total"
const val SETUP_NEXT_TAG = "setup_next"
const val SETUP_BACK_TAG = "setup_back"
const val SETUP_MAPS_TAG = "setup_row_maps"
const val SETUP_ONLINE_TAG = "setup_row_map_online"
const val SETUP_SEARCH_ONLINE_TAG = "setup_row_search_online"
const val SETUP_APPLE_MAPS_TAG = "setup_row_apple_maps"

fun setupRowTag(feature: Feature) = "setup_row_${feature.name.lowercase()}"
const val SETUP_BACKUP_TAG = "setup_row_backup"
const val SETUP_VIDEOS_TAG = "setup_row_videos"

internal fun Feature.title(): StringResource = when (this) {
    Feature.SEARCH -> Res.string.photos_setup_search_title
    Feature.WORDS -> Res.string.photos_setup_words_title
    Feature.PEOPLE -> Res.string.photos_setup_people_title
    Feature.PETS -> Res.string.photos_setup_pets_title
}

internal fun Feature.line(): StringResource = when (this) {
    Feature.SEARCH -> Res.string.photos_setup_search_line
    Feature.WORDS -> Res.string.photos_setup_words_line
    Feature.PEOPLE -> Res.string.photos_setup_people_line
    Feature.PETS -> Res.string.photos_setup_pets_line
}

/** Rows this build's Control can run at all: faces and pets have their own build facts. */
internal fun SetupSheet.Row.runsHere(): Boolean = when (feature) {
    Feature.PEOPLE -> faceGroupingRunsHere
    Feature.PETS -> petGroupingRunsHere
    else -> true
}

/**
 * The first-run *Set up Photos* sheet (`photos-feature-onboarding.md` §4), full screen, and its second
 * page, *Places* (OB-D8), where Photos draws a places map.
 *
 * ⚠⚠ Every switch starts off but *Apple Maps* on macOS, which starts chosen ([SetupSheet.firstChoice],
 * AP-D1) and is stored only on *Done*. *Skip* weighs what *Continue* weighs. A *Ready* row is drawn on and
 * cannot be changed here (OB-D9). Leaving the sheet any other way than its buttons does not answer it:
 * a dismissed sheet would otherwise be a decision the user never made. *Back* only turns the page.
 *
 * ⚠ With a *Places* page, *Also use mobile data* and the total move to it, the last page (§13.2): the
 * total counts both pages, and it is still one answer, given on *Done*.
 */
@Composable
fun SetupSheetScreen(
    sheet: SetupSheet.Sheet,
    onSkip: () -> Unit,
    onContinue: (SetupSheet.Choice) -> Unit,
    offersMobileData: Boolean = setupOffersMobileData,
) {
    // ⚠⚠ Not keyed on [sheet]: the host re-reads it while it is open (focus, a synced region, a landed
    // model), and a reset would tick *Apple Maps* again behind a user who unticked it.
    // ⚠ Saveable, like the page: Android recreates the activity when the phone is turned.
    var edits by rememberSaveable(stateSaver = ChoiceSaver) { mutableStateOf(SetupSheet.firstChoice(sheet)) }
    var appleMapsAnswered by rememberSaveable { mutableStateOf(false) }
    val choice = SetupSheet.carriedOver(edits, appleMapsAnswered, sheet)
    val setChoice = { next: SetupSheet.Choice ->
        if (next.appleMaps != choice.appleMaps) appleMapsAnswered = true
        edits = next
    }
    val rows = sheet.rows.filter { it.runsHere() }
    val places = sheet.places
    // ⚠ A first page with nothing to answer (desktop, no backup, every row Ready or not run here) is
    // not a page: the sheet opens on Places, with Skip where Back would be.
    val firstEmpty = places != null && sheet.backup == null && rows.none { it.status != Status.READY }
    var turnedToPlaces by rememberSaveable { mutableStateOf(firstEmpty) }
    val onPlaces = turnedToPlaces || firstEmpty
    val finish = { if (choice.isEmpty) onSkip() else onContinue(choice) }
    Dialog(
        onDismissRequest = {},
        properties = fullScreenDialog,
    ) {
        DialogBarIcons(lightBackground = MaterialTheme.colorScheme.surface.luminance() > 0.5f)
        Surface(Modifier.fillMaxSize().testTag(SETUP_SHEET_TAG)) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 24.dp, vertical = 16.dp)) {
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).widthIn(max = 640.dp).align(Alignment.CenterHorizontally)) {
                    if (onPlaces && places != null) {
                        PlacesPage(places, choice, setChoice)
                    } else {
                        FirstPage(sheet, rows, choice, setChoice)
                    }
                    // The last page carries mobile data and the total: page 1 alone, or Places.
                    if (places == null || onPlaces) {
                        val bytes = SetupSheet.totalBytes(sheet, rows, choice)
                        if (offersMobileData) {
                            SetupSwitchRow(
                                title = stringResource(Res.string.photos_setup_mobile_title),
                                line = null,
                                checked = choice.allowsCellular,
                                enabled = true,
                                tag = SETUP_MOBILE_TAG,
                                onChecked = { setChoice(choice.copy(allowsCellular = it)) },
                            )
                        }
                        Text(
                            text = when {
                                bytes <= 0 -> stringResource(Res.string.photos_setup_total_none)
                                offersMobileData && !choice.allowsCellular ->
                                    stringResource(Res.string.photos_setup_total_wifi, SetupSheet.megabytes(bytes).toInt())
                                else -> stringResource(Res.string.photos_setup_total, SetupSheet.megabytes(bytes).toInt())
                            },
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 8.dp).testTag(SETUP_TOTAL_TAG),
                        )
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.End) {
                    when {
                        places == null -> {
                            TextButton(onClick = onSkip, modifier = Modifier.testTag(SETUP_SKIP_TAG)) {
                                Text(stringResource(Res.string.photos_setup_skip))
                            }
                            Spacer(Modifier.width(8.dp))
                            Button(onClick = finish, modifier = Modifier.testTag(SETUP_CONTINUE_TAG)) {
                                Text(stringResource(Res.string.photos_setup_continue))
                            }
                        }
                        !onPlaces -> {
                            TextButton(onClick = onSkip, modifier = Modifier.testTag(SETUP_SKIP_TAG)) {
                                Text(stringResource(Res.string.photos_setup_skip))
                            }
                            Spacer(Modifier.width(8.dp))
                            Button(onClick = { turnedToPlaces = true }, modifier = Modifier.testTag(SETUP_NEXT_TAG)) {
                                Text(stringResource(Res.string.photos_setup_next))
                            }
                        }
                        else -> {
                            if (firstEmpty) {
                                TextButton(onClick = onSkip, modifier = Modifier.testTag(SETUP_SKIP_TAG)) {
                                    Text(stringResource(Res.string.photos_setup_skip))
                                }
                            } else {
                                TextButton(onClick = { turnedToPlaces = false }, modifier = Modifier.testTag(SETUP_BACK_TAG)) {
                                    Text(stringResource(Res.string.photos_setup_back))
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            // ⚠ *Done* with nothing on page 2 applies page 1 alone (§13.2).
                            Button(onClick = finish, modifier = Modifier.testTag(SETUP_CONTINUE_TAG)) {
                                Text(stringResource(Res.string.photos_setup_done))
                            }
                        }
                    }
                }
            }
        }
    }
}

private const val CHOICE_SAVED = "choice"

/**
 * A [SetupSheet.Choice] as the names of what is on. ⚠ Never an empty list: `listSaver` saves that as
 * nothing, and the sheet would come back on [SetupSheet.firstChoice], *Apple Maps* ticked again.
 */
internal val ChoiceSaver: Saver<SetupSheet.Choice, Any> = listSaver(
    save = { choice ->
        listOf(CHOICE_SAVED) + choice.features.map { it.name } + listOfNotNull(
            "backUp".takeIf { choice.backUp },
            "videos".takeIf { choice.videos },
            "allowsCellular".takeIf { choice.allowsCellular },
            "downloadMaps".takeIf { choice.downloadMaps },
            "mapOnline".takeIf { choice.mapOnline },
            "searchOnline".takeIf { choice.searchOnline },
            "appleMaps".takeIf { choice.appleMaps },
        )
    },
    restore = { on ->
        SetupSheet.Choice(
            features = Feature.entries.filter { it.name in on }.toSet(),
            backUp = "backUp" in on,
            videos = "videos" in on,
            allowsCellular = "allowsCellular" in on,
            downloadMaps = "downloadMaps" in on,
            mapOnline = "mapOnline" in on,
            searchOnline = "searchOnline" in on,
            appleMaps = "appleMaps" in on,
        )
    },
)

@Composable
private fun FirstPage(
    sheet: SetupSheet.Sheet,
    rows: List<SetupSheet.Row>,
    choice: SetupSheet.Choice,
    onChoice: (SetupSheet.Choice) -> Unit,
) {
    Text(stringResource(Res.string.photos_setup_title), style = MaterialTheme.typography.headlineSmall)
    Spacer(Modifier.padding(4.dp))
    Text(stringResource(Res.string.photos_setup_intro), style = MaterialTheme.typography.bodyMedium)
    sheet.backup?.let { backup ->
        GroupTitle(Res.string.photos_setup_group_backup)
        SetupSwitchRow(
            title = stringResource(Res.string.photos_setup_backup_title),
            line = stringResource(Res.string.photos_setup_backup_line),
            checked = backup.enabled || choice.backUp,
            enabled = !backup.enabled,
            tag = SETUP_BACKUP_TAG,
            onChecked = { onChoice(SetupSheet.withBackUp(choice, it)) },
        )
        SetupSwitchRow(
            title = stringResource(Res.string.photos_setup_videos_title),
            line = null,
            checked = (backup.enabled && backup.videos) || choice.videos,
            enabled = !(backup.enabled && backup.videos),
            tag = SETUP_VIDEOS_TAG,
            onChecked = { onChoice(SetupSheet.withVideos(choice, it)) },
        )
    }
    if (rows.isNotEmpty()) GroupTitle(Res.string.photos_setup_group_find)
    rows.forEach { row ->
        val ready = row.status == Status.READY
        SetupSwitchRow(
            title = stringResource(row.feature.title()),
            line = stringResource(row.feature.line()),
            note = statusNote(row),
            checked = ready || row.feature in choice.features,
            enabled = !ready,
            tag = setupRowTag(row.feature),
            onChecked = { on ->
                onChoice(choice.copy(features = if (on) choice.features + row.feature else choice.features - row.feature))
            },
        )
    }
}

/**
 * Page 2, *Places* (OB-D8): every row off, and the page says plainly that places work offline. A row
 * already on is drawn on and cannot be changed here, as on page 1.
 */
@Composable
private fun PlacesPage(places: SetupSheet.Places, choice: SetupSheet.Choice, onChoice: (SetupSheet.Choice) -> Unit) {
    Text(stringResource(Res.string.photos_setup_places_title), style = MaterialTheme.typography.headlineSmall)
    Spacer(Modifier.padding(4.dp))
    Text(stringResource(Res.string.photos_setup_places_intro), style = MaterialTheme.typography.bodyMedium)
    Spacer(Modifier.padding(8.dp))
    // §21 (macOS): who draws the map, first, chosen at the start (AP-D1). The rows under it are Tenshu's
    // own maps, which still draw it whenever Apple Maps is off.
    if (places.appleMapsHere) {
        val appleOn = places.appleMaps == true
        SetupSwitchRow(
            title = stringResource(Res.string.photos_setup_apple_maps_title),
            line = stringResource(Res.string.photos_setup_apple_maps_line),
            note = if (appleOn) stringResource(Res.string.photos_setup_ready) else null,
            checked = appleOn || choice.appleMaps,
            enabled = !appleOn,
            tag = SETUP_APPLE_MAPS_TAG,
            onChecked = { onChoice(choice.copy(appleMaps = it)) },
        )
    }
    if (places.offersMaps) {
        SetupSwitchRow(
            title = stringResource(Res.string.photos_setup_maps_title),
            line = if (places.mapsReady) {
                null
            } else {
                stringResource(
                    Res.string.photos_setup_maps_line,
                    places.toDownload.joinToString(", ") { it.name },
                    SetupSheet.megabytes(places.mapsBytes).toInt(),
                )
            },
            note = if (places.mapsReady) stringResource(Res.string.photos_setup_ready) else null,
            checked = places.mapsReady || choice.downloadMaps,
            enabled = !places.mapsReady,
            tag = SETUP_MAPS_TAG,
            onChecked = { onChoice(choice.copy(downloadMaps = it)) },
        )
    }
    val online = places.mapOnline == true
    if (places.mapOnlineHere) SetupSwitchRow(
        title = stringResource(Res.string.photos_setup_online_title),
        line = stringResource(Res.string.photos_setup_online_line),
        note = if (online) stringResource(Res.string.photos_setup_ready) else null,
        checked = online || choice.mapOnline,
        enabled = !online,
        tag = SETUP_ONLINE_TAG,
        onChecked = { onChoice(choice.copy(mapOnline = it)) },
    )
    // §19: the place words of a search, never where a photo was taken.
    val searchOnline = places.searchOnline == true
    SetupSwitchRow(
        title = stringResource(Res.string.photos_setup_search_online_title),
        line = stringResource(Res.string.photos_setup_search_online_line),
        note = if (searchOnline) stringResource(Res.string.photos_setup_ready) else null,
        checked = searchOnline || choice.searchOnline,
        enabled = !searchOnline,
        tag = SETUP_SEARCH_ONLINE_TAG,
        onChecked = { onChoice(choice.copy(searchOnline = it)) },
    )
}

@Composable
internal fun statusNote(row: SetupSheet.Row): String = when (row.status) {
    Status.READY -> stringResource(Res.string.photos_setup_ready)
    Status.ALREADY_DOWNLOADED -> stringResource(Res.string.photos_setup_already)
    Status.ON_ELSEWHERE -> stringResource(Res.string.photos_setup_elsewhere) + " · " +
        if (row.downloaded) stringResource(Res.string.photos_setup_already) else sizeText(row.bytes)
    Status.OFF -> sizeText(row.bytes)
}

@Composable
private fun sizeText(bytes: Long): String =
    if (bytes <= 0) stringResource(Res.string.photos_setup_no_download) else stringResource(Res.string.photos_setup_size, SetupSheet.megabytes(bytes).toInt())

@Composable
private fun GroupTitle(text: StringResource) {
    Text(
        stringResource(text),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 20.dp, bottom = 4.dp),
    )
}

@Composable
internal fun SetupSwitchRow(
    title: String,
    line: String?,
    checked: Boolean,
    enabled: Boolean,
    tag: String,
    onChecked: (Boolean) -> Unit,
    note: String? = null,
) {
    Column {
        Row(
            Modifier.fillMaxWidth()
                .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChecked)
                .padding(vertical = 10.dp)
                .testTag(tag),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                line?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                note?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = checked, onCheckedChange = null, enabled = enabled)
        }
        HorizontalDivider()
    }
}
