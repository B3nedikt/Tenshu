package app.tenshu.photos.ui.setup

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.tenshu.photos.shared.resources.Res
import app.tenshu.photos.shared.resources.*
import app.tenshu.photos.ui.setup.SetupSheet.Feature
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.koin.core.context.GlobalContext
import org.tenshu.core.common.app.SettingsTopic
import org.tenshu.inference.FeatureSetupState.Phases
import org.tenshu.inference.IndexPassRefused
import org.tenshu.inference.InferenceCapability

const val SETUP_STRIP_TAG = "setup_strip"
const val SETUP_STRIP_MAPS_TAG = "setup_strip_maps"
const val SETUP_STRIP_MAPS_RETRY_TAG = "setup_strip_maps_retry"

fun stripLineTag(capability: InferenceCapability) = "setup_strip_${capability.id}"

/** The row a setup line belongs to, by its feature. */
internal fun featureOf(capability: InferenceCapability): Feature? =
    Feature.entries.firstOrNull { capability in it.capabilities }

/**
 * Above the feed, one quiet line per setup under way (`photos-feature-onboarding.md` §4): *Getting
 * search ready · 120 of 380 MB*, then *Finding people · Indexing 1,240 of 8,500 · Pause*. A line goes when
 * its work is done; a failed or paused one stays until dismissed or resumed.
 *
 * ⚠ The text-in-images line is folded into the documents line: they are one row of the sheet.
 */
@Composable
fun SetupStrip(
    modifier: Modifier = Modifier,
    state: SetupSheetState? = remember { GlobalContext.getOrNull()?.getOrNull<SetupSheetState>() },
    opener: ModelSetupOpener? = remember { GlobalContext.getOrNull()?.getOrNull<ModelSetupOpener>() },
) {
    if (state == null) return
    val lines by state.strip.collectAsState()
    val fallback by state.fallback.collectAsState()
    val paused by state.paused.collectAsState()
    val maps by state.maps.collectAsState()
    val scope = rememberCoroutineScope()
    val shown = lines.filterNot { it.capability == InferenceCapability.TEXT_IN_IMAGES && lines.any { l -> l.capability == InferenceCapability.TEXT_IN_DOCUMENTS } }
    if (shown.isEmpty() && fallback.isEmpty() && maps == null) return
    Surface(tonalElevation = 2.dp, modifier = modifier.fillMaxWidth().testTag(SETUP_STRIP_TAG)) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
            shown.forEach { line ->
                val feature = featureOf(line.capability) ?: return@forEach
                StripLine(text = "${stringResource(stripName(feature))} · ${detail(line)}", tag = stripLineTag(line.capability)) {
                    when {
                        line.phase == Phases.PAUSED || (paused && line.phase == Phases.INDEXING) ->
                            TextButton(onClick = { state.setPaused(false) }) { Text(stringResource(Res.string.photos_strip_resume)) }
                        line.phase == Phases.INDEXING ->
                            TextButton(onClick = { state.setPaused(true) }) { Text(stringResource(Res.string.photos_strip_pause)) }
                        line.phase == Phases.FAILED ->
                            TextButton(onClick = { state.dismiss(line.capability) }) { Text(stringResource(Res.string.photos_strip_dismiss)) }
                    }
                }
            }
            maps?.let { line ->
                if (line.failed) {
                    StripLine(text = stringResource(Res.string.photos_strip_maps_failed), tag = SETUP_STRIP_MAPS_TAG) {
                        TextButton(onClick = { state.retryMaps() }, modifier = Modifier.testTag(SETUP_STRIP_MAPS_RETRY_TAG)) {
                            Text(stringResource(Res.string.photos_strip_retry))
                        }
                        if (opener != null) {
                            TextButton(onClick = {
                                scope.launch {
                                    runCatching { opener.open(SettingsTopic.OfflineMaps) }
                                    state.dismissMaps()
                                }
                            }) { Text(stringResource(Res.string.photos_strip_open)) }
                        } else {
                            TextButton(onClick = { state.dismissMaps() }) { Text(stringResource(Res.string.photos_strip_dismiss)) }
                        }
                    }
                } else {
                    val total = SetupSheet.megabytes(line.totalBytes).toInt()
                    val done = (line.downloadedBytes / 1_000_000L).toInt().coerceAtMost(total)
                    StripLine(
                        text = "${stringResource(Res.string.photos_strip_maps)} · ${stringResource(Res.string.photos_strip_mb, done, total)}",
                        tag = SETUP_STRIP_MAPS_TAG,
                    ) {}
                }
            }
            fallback.forEach { feature ->
                StripLine(text = "${stringResource(feature.settingsTitle())} · ${stringResource(Res.string.photos_strip_fallback)}", tag = "setup_fallback_${feature.name.lowercase()}") {
                    if (opener != null) {
                        TextButton(onClick = {
                            scope.launch {
                                runCatching { opener.open(SettingsTopic.ModelCapability(feature.primary.id)) }
                                state.dismiss(feature.primary)
                            }
                        }) { Text(stringResource(Res.string.photos_strip_open)) }
                    } else {
                        TextButton(onClick = { state.dismiss(feature.primary) }) { Text(stringResource(Res.string.photos_strip_dismiss)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun StripLine(text: String, tag: String, action: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().testTag(tag), verticalAlignment = Alignment.CenterVertically) {
        Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f).padding(vertical = 8.dp))
        action()
    }
}

private fun stripName(feature: Feature) = when (feature) {
    Feature.SEARCH -> Res.string.photos_strip_search
    Feature.WORDS -> Res.string.photos_strip_words
    Feature.PEOPLE -> Res.string.photos_strip_people
    Feature.PETS -> Res.string.photos_strip_pets
}

@Composable
internal fun detail(line: SetupProgress): String = when (line.phase) {
    Phases.QUEUED -> stringResource(Res.string.photos_strip_waiting)
    Phases.DOWNLOADING -> if (line.totalBytes > 0) {
        stringResource(
            Res.string.photos_strip_mb,
            (line.downloadedBytes / 1_000_000L).toInt().coerceAtMost(SetupSheet.megabytes(line.totalBytes).toInt()),
            SetupSheet.megabytes(line.totalBytes).toInt(),
        )
    } else {
        stringResource(Res.string.photos_strip_waiting)
    }
    Phases.INDEXING -> if (line.totalFiles > 0) {
        stringResource(Res.string.photos_strip_photos, line.indexedFiles.toInt(), line.totalFiles.toInt())
    } else {
        when (line.reason) {
            IndexPassRefused.Reasons.NO_BACKEND -> stringResource(Res.string.photos_strip_preparing)
            IndexPassRefused.Reasons.NOT_READY -> stringResource(Res.string.photos_strip_not_ready)
            else -> stringResource(Res.string.photos_strip_indexing)
        }
    }
    Phases.PAUSED -> stringResource(Res.string.photos_strip_paused)
    else -> stringResource(Res.string.photos_strip_failed)
}
