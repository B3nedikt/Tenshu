package app.tenshu.photos.ui.setup

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.paging.LoadState
import org.koin.core.context.GlobalContext

/**
 * Whether the feed is settled enough for the first-run sheet: it shows photos, or was read and holds none
 * (§24: a new user's library is empty). ⚠ Not while it loads or failed: that is not an empty library.
 */
internal fun setupSheetMayShow(photos: Int, refresh: LoadState, selecting: Boolean): Boolean =
    !selecting && (photos > 0 || refresh is LoadState.NotLoading)

/**
 * Shows the first-run sheet over the feed ([setupSheetMayShow]), and keeps the holder reading while it could
 * change: whenever the feed shows, Photos comes back to the front, or (desktop) its window regains
 * focus, since the user may have set something up in Control meanwhile. Also when the first photos arrive
 * ([hasPhotos]): the Places step may then offer their maps.
 */
@Composable
fun SetupSheetHost(
    show: Boolean,
    hasPhotos: Boolean,
    state: SetupSheetState? = remember { GlobalContext.getOrNull()?.getOrNull<SetupSheetState>() },
) {
    if (state == null) return
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val resumed = lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    val focused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(state, resumed, show, focused, hasPhotos) { if (resumed && show && focused) state.refresh() }
    val sheet by state.sheet.collectAsState()
    // ⚠⚠ [show] decides the opening alone. The first photo's arrival reloads an empty feed, and a sheet
    // taken away for that moment would come back on its first page with every tick gone.
    var up by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(show, sheet == null) { up = sheet != null && (up || show) }
    val open = sheet ?: return
    if (!up) return
    SetupSheetScreen(sheet = open, onSkip = state::skip, onContinue = state::accept)
}
