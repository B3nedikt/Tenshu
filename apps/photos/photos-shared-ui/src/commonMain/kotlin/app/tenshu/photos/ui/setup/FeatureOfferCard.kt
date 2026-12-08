package app.tenshu.photos.ui.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import org.koin.core.context.GlobalContext
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.tenshu.inference.InferenceCapability
import app.tenshu.photos.shared.resources.Res
import app.tenshu.photos.shared.resources.photos_offer_body_about
import app.tenshu.photos.shared.resources.photos_offer_body_up_to
import app.tenshu.photos.shared.resources.photos_offer_not_now
import app.tenshu.photos.shared.resources.photos_offer_set_up
import app.tenshu.photos.shared.resources.photos_offer_title_pets
import app.tenshu.photos.shared.resources.photos_offer_title_search

const val FEATURE_OFFER_TAG = "feature_offer_card"
const val FEATURE_OFFER_SET_UP_TAG = "feature_offer_set_up"
const val FEATURE_OFFER_NOT_NOW_TAG = "feature_offer_not_now"

/**
 * The first-run feature offer above the feed (`control-settings-topics.md` ST-3). Draws nothing
 * unless [FeatureOffer.card] has something to offer and a [ModelSetupOpener] is bound here.
 *
 * ⚠⚠ Drawn as an overlay above the navigation, never in the grid's layout: arriving late, or going
 * away, must not move the photographs under the user's finger.
 *
 * ⚠⚠ Two buttons of equal weight, and either one ends the offer on this device. *Set up* only opens
 * the feature page, where the user chooses (ST-D4). A failed open says why and keeps the card.
 */
@Composable
fun FeatureOfferCard(
    show: Boolean,
    modifier: Modifier = Modifier,
    /** The room the card takes while drawn, `0.dp` while it is not, so the feed can make space for it. */
    onHeight: (Dp) -> Unit = {},
    opener: ModelSetupOpener? = remember { GlobalContext.getOrNull()?.getOrNull<ModelSetupOpener>() },
    state: FeatureOfferState? = remember { GlobalContext.getOrNull()?.getOrNull<FeatureOfferState>() },
) {
    if (opener == null || state == null) return
    // ⚠ Every time the feed shows AND every time Photos comes back to the front: the user may have just
    // installed the model in Control. The holder reads only while the question is open (`refresh`),
    // and while a card is up that is the local install list alone.
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val resumed = lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    // ⚠ [show] is a key too: photos arriving while Photos stays in front make the feed eligible, and an
    // earlier unknown read must be retried then (Codex on the follow-up). No read while not eligible.
    // ⚠ And window focus: on desktop the lifecycle sits at RESUMED for the window's whole life, so
    // switching back from Control shows up only as the window regaining focus (Codex). A cheap
    // re-check either way: the local install list while a card is up.
    val focused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(state, resumed, show, focused) { if (resumed && show && focused) state.refresh() }
    val card by state.card.collectAsState()
    val failure by state.failure.collectAsState()
    val offer = card ?: return
    if (!show) return
    val density = LocalDensity.current
    DisposableEffect(Unit) { onDispose { onHeight(0.dp) } }
    androidx.compose.material3.ElevatedCard(modifier = modifier.widthIn(max = 560.dp).fillMaxWidth()
        .onSizeChanged { with(density) { onHeight(it.height.toDp() + 16.dp) } }.padding(horizontal = 12.dp, vertical = 8.dp).testTag(FEATURE_OFFER_TAG)) {
        Column(Modifier.padding(16.dp)) {
            Text(stringResource(offerTitle(offer.capability)), style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(
                    if (offer.upTo) Res.string.photos_offer_body_up_to else Res.string.photos_offer_body_about,
                    offer.megabytes.toInt(),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
            failure?.let { kind ->
                Text(
                    modelSetupFailureText(kind),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(
                    onClick = { state.answer() },
                    modifier = Modifier.testTag(FEATURE_OFFER_NOT_NOW_TAG),
                ) { Text(stringResource(Res.string.photos_offer_not_now)) }
                TextButton(
                    // ⚠ In the holder's scope, so leaving the feed mid-open cannot lose the answer.
                    onClick = { state.setUp { opener.open(offer.topic) } },
                    modifier = Modifier.testTag(FEATURE_OFFER_SET_UP_TAG),
                ) { Text(stringResource(Res.string.photos_offer_set_up)) }
            }
        }
    }
}

/** The offered feature's name. ⚠ Only features [FeatureOffer] can offer; faces are never one. */
private fun offerTitle(capability: InferenceCapability): StringResource = when (capability) {
    InferenceCapability.PET_RECOGNITION -> Res.string.photos_offer_title_pets
    else -> Res.string.photos_offer_title_search
}
