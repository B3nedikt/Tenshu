package app.tenshu.photos.ui.setup

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalWindowInfo
import org.koin.core.context.GlobalContext
import org.tenshu.inference.InferenceCapability

/**
 * Whether the Control on this device lists a face model ([ControlModelOffer]), `null` while unknown or
 * where no holder is bound (a test, a shell without one), which keeps People's lines as they were.
 *
 * ⚠ Asked again when the window regains focus (on desktop the lifecycle stays RESUMED for the window's
 * life, so coming back from Control shows up only as focus), and only while the answer is not yet "yes".
 * ⚠ A focus gain is a request, not a read: [ControlModelOffer.refresh] asks Control again for a known
 * "no" at most once per [ControlModelOffer.MIN_INTERVAL]; the first show always reads.
 */
@Composable
fun rememberFaceModelOffered(
    offer: ControlModelOffer? = remember { GlobalContext.getOrNull()?.getOrNull<ControlModelOffer>() },
): Boolean? {
    if (offer == null) return null
    val focused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(offer, focused) { if (focused) offer.refresh() }
    val ids by offer.offered.collectAsState()
    return ControlModelOffer.offers(ids, InferenceCapability.FACE_CLUSTERING)
}
