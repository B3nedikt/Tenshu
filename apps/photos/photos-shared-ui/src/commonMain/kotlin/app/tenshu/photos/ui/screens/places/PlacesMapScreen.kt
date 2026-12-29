package app.tenshu.photos.ui.screens.places

import androidx.compose.animation.core.animate
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.Job
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.drop
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.tenshu.photos.model.Photo
import app.tenshu.photos.time.PhotoDates
import app.tenshu.photos.ui.components.PhotoTile
import app.tenshu.photos.ui.components.PreviewLoader
import app.tenshu.photos.ui.rememberDateWords
import app.tenshu.ui.image.decodePreviewBitmap

/**
 * What the map slot is handed: the heat map's points, the circle, the opening generation, where to
 * report the user's moves, and where to draw.
 */
typealias PlacesMapSlot = @Composable (
    points: List<PhotoMapPoint>,
    current: PlacesMapCircle?,
    opening: Int,
    onVisibleArea: (PlacesMapArea) -> Unit,
    modifier: Modifier,
) -> Unit

/**
 * The places map (`photos-places-map.md` PM-2, PM-D4, PM-4): the map and the list of photographs with a
 * location, the circle following the list's scroll (PM-D5, PM-D6). Side by side on a wide screen; on a
 * phone the map on top and the list in a sheet under it ([placesMapLayoutFor]).
 *
 * ⚠⚠ **The list drives the circle; nothing drives the camera.** The list's first visible row goes to
 * [onFirstVisibleItem], the view model derives the current photograph, and [map] receives it as
 * [PlacesMapCircle]. What [map] may do with it is [PlacesMap]'s contract.
 *
 * ⚠ Photos with no location are not here (PM-D7), and the bar says so ("12 photos with a location").
 *
 * ⚠⚠ **The list follows the map** (PM-D7, PM-3): the map reports where the user moved it to
 * [onVisibleArea], and the list narrows to it; *Show all* ([onShowAll]) widens it again and reopens
 * the map at the library's extent. The list reaching back into the camera is what PM-D5 forbids.
 *
 * @param map the map seam: [PlacesMap] in the app, a recorder in tests.
 * @param nativeMap the map drawn by a native view instead of [map]: Apple Maps on macOS (§21, AP-2), only
 *   while its switch is on. ⚠⚠ A native view draws above all of Compose, so no sheet may cover it: with
 *   one, the map and the list sit side by side at any width.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlacesMapScreen(
    state: PlacesMapUiState,
    loadPreview: PreviewLoader,
    onFirstVisibleItem: (Int) -> Unit,
    onPhotoClick: (Photo) -> Unit,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onVisibleArea: (PlacesMapArea) -> Unit = {},
    onShowAll: () -> Unit = {},
    map: PlacesMapSlot = { points, current, opening, onArea, m -> PlacesMap(points, current, opening, onArea, m) },
    nativeMap: (@Composable (Modifier) -> Unit)? = null,
) {
    val words = rememberDateWords()
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(PlacesMapCopy.TITLE)
                        if (!state.loading && !state.failed) {
                            Text(
                                if (state.following) {
                                    PlacesMapCopy.inArea(state.photos.size, state.libraryCount)
                                } else {
                                    PlacesMapCopy.subtitle(state.photos.size)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag(PLACES_SUBTITLE_TAG),
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (state.following) {
                        TextButton(onClick = onShowAll, modifier = Modifier.testTag(PLACES_SHOW_ALL_TAG)) {
                            Text(PlacesMapCopy.SHOW_ALL)
                        }
                    }
                },
            )
        },
    ) { padding ->
        BoxWithConstraints(Modifier.padding(padding).fillMaxSize()) {
            // ⚠ Above the layout switch, so turning a phone keeps the circle's thumbnail and the list's
            // place: a state remembered inside one branch would start over in the other.
            val circle = rememberCircle(state.current, loadPreview)
            val grid = rememberLazyGridState()
            // ⚠ The map is composed only once the library read has landed: the scene frames its
            // opening camera from the points it first sees, so composing it on an empty list opens
            // it on the whole world (and on desktop reframes it when the points arrive).
            val drawMap = !state.loading && !state.failed
            val mapHere: @Composable (Modifier) -> Unit = { m ->
                when {
                    !drawMap -> Box(m)
                    nativeMap != null -> nativeMap(m)
                    else -> map(state.points, circle, state.opening, onVisibleArea, m)
                }
            }
            val listHere: @Composable () -> Unit = {
                PlacesListOrStatus(state, grid, loadPreview, onFirstVisibleItem, onPhotoClick, onRetry, onShowAll, words)
            }
            val layout = if (nativeMap != null) PlacesMapLayout.SIDE_BY_SIDE else placesMapLayoutFor(maxWidth.value)
            // ⚠⚠ The other layout composes the map elsewhere, so it reopens at its opening camera: a list
            // left on the old area would then name an area the map no longer shows. *Show all* puts the
            // two back together. Saveable, so an activity recreated across the switch (a phone turned)
            // sees it too.
            var lastLayout by rememberSaveable { mutableStateOf(layout) }
            val following by rememberUpdatedState(state.following)
            val showAll by rememberUpdatedState(onShowAll)
            LaunchedEffect(layout) {
                if (layout != lastLayout) {
                    lastLayout = layout
                    if (following) showAll()
                }
            }
            when (layout) {
                PlacesMapLayout.SIDE_BY_SIDE -> Row(Modifier.fillMaxSize()) {
                    mapHere(Modifier.weight(1f).fillMaxHeight())
                    Box(Modifier.width(LIST_WIDTH).fillMaxHeight(), Alignment.Center) { listHere() }
                }
                PlacesMapLayout.MAP_OVER_SHEET -> MapOverSheet(
                    height = maxHeight,
                    header = { PlacesSheetHeader(state, words) },
                    map = mapHere,
                    list = listHere,
                )
            }
        }
    }
}

/**
 * The phone layout (PM-D4, PM-4): the map takes the top of the screen and the list sits in a sheet
 * under it, as Google's does. The sheet rests at [SHEET_PEEK_FRACTION] of the height and drags up over
 * the map.
 *
 * ⚠⚠ Only the handle and the header drag the sheet; the photographs scroll inside it, as in Google's.
 * Material's `BottomSheetScaffold` took the list's first upward scroll to raise the sheet over the
 * whole map (found on a phone, 2026-12-19), and nested scrolling offers no way to stop that between
 * the list and the sheet, which is why the sheet is drawn here.
 * ⚠ The sheet is as tall as the space above its top edge leaves, never taller: a sheet the height of the
 * screen resting halfway would hide the list's last rows below the screen's edge.
 * ⚠⚠ The map is laid out only above the resting sheet, so the area it reports as visible is the part
 * the user can see; a map drawn under the sheet would narrow the list to places hidden behind it.
 * ⚠⚠ Dragging the sheet moves neither the camera nor the map's size: the sheet covers the map, it never
 * resizes it, so no drag of the sheet can report an area or ask for tiles (PM-D5, §5).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MapOverSheet(
    height: Dp,
    header: @Composable () -> Unit,
    map: @Composable (Modifier) -> Unit,
    list: @Composable () -> Unit,
) {
    val peek = height * SHEET_PEEK_FRACTION
    val restTop = with(LocalDensity.current) { (height - peek).toPx() }
    val heightPx = with(LocalDensity.current) { height.toPx() }
    // The sheet's top edge, in pixels from the top: [restTop] at rest, 0 when raised over the map.
    var top by remember(restTop) { mutableFloatStateOf(restTop) }
    val scope = rememberCoroutineScope()
    // The snap under way, cancelled by the next grab: two writers of [top] would fight under the finger.
    var snap by remember { mutableStateOf<Job?>(null) }
    fun snapTo(target: Float, velocity: Float = 0f) {
        snap?.cancel()
        snap = scope.launch { animate(top, target, velocity) { value, _ -> top = value } }
    }
    val drag = rememberDraggableState { delta -> top = (top + delta).coerceIn(0f, restTop) }
    val raised = top < restTop / 2
    Box(Modifier.fillMaxSize()) {
        // Down to where the resting sheet starts, and under its rounded top corners.
        map(Modifier.fillMaxWidth().height(height - peek + SHEET_CORNER).testTag(PLACES_MAP_AREA_TAG))
        Surface(
            shape = BottomSheetDefaults.ExpandedShape,
            color = BottomSheetDefaults.ContainerColor,
            tonalElevation = BottomSheetDefaults.Elevation,
            modifier = Modifier
                .fillMaxWidth()
                // Read in layout, so a drag moves and resizes the sheet without recomposing the list.
                .layout { measurable, constraints ->
                    val y = top.roundToInt()
                    val h = (heightPx - y).roundToInt().coerceAtLeast(0)
                    val placeable = measurable.measure(constraints.copy(minHeight = h, maxHeight = h))
                    layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(0, y) }
                }
                .testTag(PLACES_SHEET_TAG),
        ) {
            Column(Modifier.fillMaxSize()) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .draggable(
                            state = drag,
                            orientation = Orientation.Vertical,
                            onDragStarted = { snap?.cancel() },
                            onDragStopped = { velocity ->
                                val target = when {
                                    velocity < -SHEET_FLING_PX_PER_S -> 0f
                                    velocity > SHEET_FLING_PX_PER_S -> restTop
                                    top < restTop / 2 -> 0f
                                    else -> restTop
                                }
                                snapTo(target, velocity)
                            },
                        )
                        // ⚠ Without a drag too: TalkBack and switch access raise and lower it from here, as they
                        // could Material's sheet.
                        .semantics {
                            customActions = listOf(
                                if (raised) {
                                    CustomAccessibilityAction(PlacesMapCopy.SHEET_LOWER) { snapTo(restTop); true }
                                } else {
                                    CustomAccessibilityAction(PlacesMapCopy.SHEET_RAISE) { snapTo(0f); true }
                                },
                            )
                        }
                        .testTag(PLACES_SHEET_HANDLE_TAG),
                ) {
                    BottomSheetDefaults.DragHandle(Modifier.align(Alignment.CenterHorizontally))
                    header()
                }
                // ⚠ At the top, not centred: a centred sentence ("No photos in this part of the map")
                // would sit in the middle of a tall sheet, below what the resting sheet shows.
                Box(Modifier.fillMaxWidth().weight(1f), Alignment.TopCenter) { list() }
            }
        }
    }
}

/**
 * The sheet's header: the day the circle's photograph was taken, as Google's sheet shows it while the
 * list scrolls, and how many photographs the list holds.
 */
@Composable
private fun PlacesSheetHeader(state: PlacesMapUiState, words: app.tenshu.photos.time.DateWords) {
    val day = currentDayAt(state.items, state.current)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            day?.let { PhotoDates.dayLabel(it, words) }.orEmpty(),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f).testTag(PLACES_SHEET_DAY_TAG),
        )
        if (state.statusText == null) {
            Text(
                app.tenshu.photos.ui.screens.collections.photoCount(state.photos.size),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** The list, or the sentence in its place (loading, failed, nothing in view), with its button. */
@Composable
private fun PlacesListOrStatus(
    state: PlacesMapUiState,
    grid: LazyGridState,
    loadPreview: PreviewLoader,
    onFirstVisibleItem: (Int) -> Unit,
    onPhotoClick: (Photo) -> Unit,
    onRetry: () -> Unit,
    onShowAll: () -> Unit,
    words: app.tenshu.photos.time.DateWords,
) {
    val status = state.statusText
    if (status != null) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
            if (state.busy) CircularProgressIndicator(Modifier.padding(bottom = 16.dp))
            Text(status, textAlign = TextAlign.Center, modifier = Modifier.testTag(PLACES_STATUS_TAG))
            if (state.failed) {
                Button(onClick = onRetry, modifier = Modifier.padding(top = 16.dp)) { Text("Try again") }
            }
            if (state.isEmpty && state.following) {
                Button(onClick = onShowAll, modifier = Modifier.padding(top = 16.dp)) { Text(PlacesMapCopy.SHOW_ALL) }
            }
        }
    } else {
        PlacesList(state, grid, loadPreview, onFirstVisibleItem, onPhotoClick) { PhotoDates.dayLabel(it, words) }
    }
}

@Composable
private fun PlacesList(
    state: PlacesMapUiState,
    grid: LazyGridState,
    loadPreview: PreviewLoader,
    onFirstVisibleItem: (Int) -> Unit,
    onPhotoClick: (Photo) -> Unit,
    dayLabel: (Long) -> String,
) {
    val report by rememberUpdatedState(onFirstVisibleItem)
    // A new area is a new list: start it from the top, so the circle sits on its newest photograph.
    // ⚠ The list moves; the map does not (PM-D5).
    // ⚠ Only on a *change* of area: the first value is dropped, because coming back from the viewer
    // re-enters this effect with the grid's restored position, which must stay (found in review).
    val area by rememberUpdatedState(state.area)
    LaunchedEffect(grid) {
        snapshotFlow { area }.drop(1).collect { if (grid.firstVisibleItemIndex != 0) grid.scrollToItem(0) }
    }
    // ⚠ The first visible row is the whole signal: the view model turns it into the current photograph.
    LaunchedEffect(grid) {
        snapshotFlow { grid.firstVisibleItemIndex }.collect { report(it) }
    }
    LazyVerticalGrid(
        state = grid,
        columns = GridCells.Adaptive(TILE_MIN),
        contentPadding = PaddingValues(8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxSize().testTag(PLACES_LIST_TAG),
    ) {
        itemsIndexed(
            state.items,
            key = { _, item ->
                when (item) {
                    is PlacesMapItem.DayHeader -> "day-${item.dayStartMs}"
                    is PlacesMapItem.Tile -> item.photo.path
                }
            },
            span = { _, item -> if (item is PlacesMapItem.DayHeader) GridItemSpan(maxLineSpan) else GridItemSpan(1) },
        ) { _, item ->
            when (item) {
                is PlacesMapItem.DayHeader -> Row(
                    Modifier.fillMaxWidth().padding(start = 4.dp, top = 12.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(dayLabel(item.dayStartMs), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    Text(
                        app.tenshu.photos.ui.screens.collections.photoCount(item.count),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                is PlacesMapItem.Tile -> PhotoTile(
                    photo = item.photo,
                    loadPreview = loadPreview,
                    onClick = { onPhotoClick(item.photo) },
                )
            }
        }
    }
}

/**
 * The circle for [photo]: its coordinate at once, its thumbnail when the bytes arrive.
 *
 * ⚠ The thumbnail is dropped the moment the photograph changes, never carried to the next one: an old
 * thumbnail at a new place says a photograph was taken where it was not. ⚠ Loaded here, in the
 * composition, like a tile's: the view model holds no bitmap.
 */
@Composable
private fun rememberCircle(photo: Photo?, loadPreview: PreviewLoader): PlacesMapCircle? {
    val lat = photo?.latE7
    val lng = photo?.lngE7
    if (photo == null || lat == null || lng == null) return null
    var thumbnail by remember(photo.previewPath) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(photo.previewPath) {
        thumbnail = loadPreview(photo.previewPath, CIRCLE_REQUEST_PX)?.decodePreviewBitmap()
    }
    return PlacesMapCircle(lat, lng, thumbnail)
}

private val LIST_WIDTH = 400.dp

/** Where the phone's sheet rests, as a share of the screen under the bar: about half, as Google's. */
private const val SHEET_PEEK_FRACTION = PLACES_SHEET_PEEK_FRACTION

/** How far the map reaches under the sheet's rounded top: Material's large corner. */
private val SHEET_CORNER = 28.dp

/** A drag released faster than this, in pixels a second, goes all the way in its direction. */
private const val SHEET_FLING_PX_PER_S = 1_000f
private val TILE_MIN = 96.dp

/** The circle's thumbnail request, in pixels: a small rung is plenty for a 72 dp disc. */
private const val CIRCLE_REQUEST_PX = 192

const val PLACES_LIST_TAG = "placesList"
const val PLACES_STATUS_TAG = "placesStatus"
const val PLACES_SUBTITLE_TAG = "placesSubtitle"
const val PLACES_SHOW_ALL_TAG = "placesShowAll"
const val PLACES_SHEET_TAG = "placesSheet"

/** The sheet's handle and header: the only part that drags it. */
const val PLACES_SHEET_HANDLE_TAG = "placesSheetHandle"
const val PLACES_SHEET_DAY_TAG = "placesSheetDay"
const val PLACES_MAP_AREA_TAG = "placesMapArea"
