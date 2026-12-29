package app.tenshu.photos.ui.setup

import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.tenshu.photos.shared.resources.Res
import app.tenshu.photos.shared.resources.photos_settings_recognition
import app.tenshu.photos.shared.resources.photos_settings_recognition_note
import app.tenshu.photos.shared.resources.photos_settings_search_title
import app.tenshu.photos.shared.resources.photos_settings_words_title
import app.tenshu.photos.shared.resources.photos_setup_apple_maps_line
import app.tenshu.photos.shared.resources.photos_setup_apple_maps_title
import app.tenshu.photos.shared.resources.photos_setup_off
import app.tenshu.photos.shared.resources.photos_setup_on
import app.tenshu.photos.shared.resources.photos_setup_online_line
import app.tenshu.photos.shared.resources.photos_setup_online_title
import app.tenshu.photos.shared.resources.photos_setup_places_title
import app.tenshu.photos.shared.resources.photos_setup_search_online_line
import app.tenshu.photos.shared.resources.photos_setup_search_online_title
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.koin.core.context.GlobalContext
import org.tenshu.core.common.app.SettingsTopic

fun featuresRowTag(feature: SetupSheet.Feature) = "settings_feature_${feature.name.lowercase()}"

/**
 * Photos Settings → On-device recognition (`photos-feature-onboarding.md` §4, §22): the sheet's rows as the everyday place
 * to look. Each one opens its page where Control routes topics (Android, macOS); elsewhere it only says
 * whether the feature is on here. Control's Models screen stays the advanced view.
 */
@Composable
fun SetupFeaturesSection(
    state: SetupSheetState? = remember { GlobalContext.getOrNull()?.getOrNull<SetupSheetState>() },
    opener: ModelSetupOpener? = remember { GlobalContext.getOrNull()?.getOrNull<ModelSetupOpener>() },
) {
    if (state == null) return
    LaunchedEffect(state) { state.refresh() }
    val rows by state.rows.collectAsState()
    val shown = rows?.filter { it.runsHere() }.orEmpty()
    if (shown.isEmpty()) return
    val scope = rememberCoroutineScope()
    Column {
        SectionHeader(Res.string.photos_settings_recognition)
        shown.forEach { row ->
            val on = row.onHere
            val open = opener?.let { o ->
                Modifier.clickable { scope.launch { runCatching { o.open(SettingsTopic.ModelCapability(row.feature.primary.id)) } } }
            } ?: Modifier
            ListItem(
                headlineContent = { Text(stringResource(row.feature.settingsTitle())) },
                supportingContent = {
                    Column {
                        Text(stringResource(row.feature.line()))
                        Text(if (on) stringResource(Res.string.photos_setup_on) else statusNote(row).let { "${stringResource(Res.string.photos_setup_off)} · $it" })
                    }
                },
                modifier = Modifier.fillMaxWidth().then(open).testTag(featuresRowTag(row.feature)),
            )
        }
        Text(
            stringResource(Res.string.photos_settings_recognition_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
        )
        HorizontalDivider()
    }
}

/**
 * A feature's name in Settings. ⚠ Not the sheet's title: *By what's in them* reads only under the sheet's
 * *Find your photos*, which Settings does not have.
 */
internal fun SetupSheet.Feature.settingsTitle(): StringResource = when (this) {
    SetupSheet.Feature.SEARCH -> Res.string.photos_settings_search_title
    SetupSheet.Feature.WORDS -> Res.string.photos_settings_words_title
    SetupSheet.Feature.PEOPLE, SetupSheet.Feature.PETS -> title()
}

@Composable
private fun SectionHeader(title: StringResource) {
    Text(
        stringResource(title),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
    )
}

/** Settings → Places: the map's switches and the name lookup's, or nothing where Photos has none of them. */
@Composable
fun PlacesSettingsSection() {
    val any = remember {
        GlobalContext.getOrNull()?.let { koin ->
            koin.getOrNull<app.tenshu.photos.settings.PlacesAppleMapsSettings>() != null ||
                koin.getOrNull<app.tenshu.photos.settings.PlacesMapOnlineSettings>() != null ||
                koin.getOrNull<app.tenshu.photos.settings.PlaceSearchOnlineSettings>() != null
        } == true
    }
    if (!any || !app.tenshu.photos.ui.placesMapHere) return
    Column {
        SectionHeader(Res.string.photos_setup_places_title)
        PlacesAppleMapsSetting()
        PlacesMapOnlineSetting()
        PlaceSearchOnlineSetting()
    }
}

const val SETTINGS_MAP_ONLINE_TAG = "settings_map_online"
const val SETTINGS_SEARCH_ONLINE_TAG = "settings_search_online"
const val SETTINGS_APPLE_MAPS_TAG = "settings_apple_maps"

/**
 * *Load the map online where none is downloaded* (OB-D8), where Photos draws a places map: the one place
 * after the setup sheet and the blank map where the switch is seen, so the only place to turn it off.
 */
@Composable
fun PlacesMapOnlineSetting(
    settings: app.tenshu.photos.settings.PlacesMapOnlineSettings? =
        remember { GlobalContext.getOrNull()?.getOrNull<app.tenshu.photos.settings.PlacesMapOnlineSettings>() },
) {
    if (settings == null || !app.tenshu.photos.ui.placesMapHere) return
    DeviceSwitchSetting(
        settings = settings,
        title = stringResource(Res.string.photos_setup_online_title),
        line = stringResource(Res.string.photos_setup_online_line),
        tag = SETTINGS_MAP_ONLINE_TAG,
    )
}

/**
 * *Find places by name online* (`photos-feature-onboarding.md` §19), where Photos can look a name up
 * (Android, desktop): beside the map's switch, and the one place to turn it off again.
 */
@Composable
fun PlaceSearchOnlineSetting(
    settings: app.tenshu.photos.settings.PlaceSearchOnlineSettings? =
        remember { GlobalContext.getOrNull()?.getOrNull<app.tenshu.photos.settings.PlaceSearchOnlineSettings>() },
) {
    if (settings == null || !app.tenshu.photos.ui.placesMapHere) return
    DeviceSwitchSetting(
        settings = settings,
        title = stringResource(Res.string.photos_setup_search_online_title),
        line = stringResource(Res.string.photos_setup_search_online_line),
        tag = SETTINGS_SEARCH_ONLINE_TAG,
    )
}

/**
 * *Apple Maps* for the places map (`photos-feature-onboarding.md` §21), where Photos offers it (macOS):
 * beside the map's other switches, and the one place to turn it off again. ⚠ Device-local (AP-D3).
 */
@Composable
fun PlacesAppleMapsSetting(
    settings: app.tenshu.photos.settings.PlacesAppleMapsSettings? =
        remember { GlobalContext.getOrNull()?.getOrNull<app.tenshu.photos.settings.PlacesAppleMapsSettings>() },
) {
    if (settings == null || !app.tenshu.photos.ui.placesMapHere) return
    DeviceSwitchSetting(
        settings = settings,
        title = stringResource(Res.string.photos_setup_apple_maps_title),
        line = stringResource(Res.string.photos_setup_apple_maps_line),
        tag = SETTINGS_APPLE_MAPS_TAG,
    )
}

@Composable
private fun DeviceSwitchSetting(
    settings: app.tenshu.photos.settings.DeviceSwitch,
    title: String,
    line: String,
    tag: String,
) {
    val on by remember(settings) { settings.observe() }.collectAsState(false)
    val scope = rememberCoroutineScope()
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(line) },
        trailingContent = { androidx.compose.material3.Switch(checked = on, onCheckedChange = null) },
        modifier = Modifier.fillMaxWidth()
            .toggleable(value = on, role = Role.Switch) { next -> scope.launch { settings.set(next) } }
            .testTag(tag),
    )
    HorizontalDivider()
}
