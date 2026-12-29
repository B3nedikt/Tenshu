package app.tenshu.mapregion.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.getOrNull
import org.tenshu.core.mapregion.catalog
import org.tenshu.core.mapregion.downloadProgress
import org.tenshu.core.mapregion.downloadRegion
import org.tenshu.core.mapregion.installed
import org.tenshu.core.mapregion.isWholeWorld
import org.tenshu.core.mapregion.readRegionRange
import org.tenshu.core.mapregion.streamRegionRange
import org.tenshu.mapregion.client.mapRegionService

/**
 * The app-side render terminus for offline basemap regions, shared by every `:ui-map` consumer —
 * Maps' place snippets, Timeline's trip routes, (later) Fit's workout routes
 * (`docs/proposals/maps-region-delivery.md` D5/§7). Given a [TenshuClient] reaching the proxy's
 * `MapRegionService` and a platform [RegionBundleStager], it drains an installed region's bytes
 * over `readRegionRange` into the app sandbox and returns the staged `.pmtiles` path to hand
 * `OfflineBasemap`/`RouteBasemap` as `regionBundlePath`.
 *
 * Compose-free and maplibre-free by construction, so an app's *data* layer can depend on it without
 * pulling the basemap engine's native libraries. Behaviourally identical to the staging half of
 * Maps' original `ClientRegionRepository`, lifted here so Timeline/Fit reuse it verbatim.
 *
 * [stager] is the platform file store the drain fills (Android `filesDir`, iOS). ⚠⚠ **Absent, installed
 * regions are read in place** ([readsInstalledInPlace]): the desktop binds none, so an installed region
 * reaches its renderer one range at a time over `readRegionRange` ([installedStream]) and is never
 * copied into the app (`maps-region-delivery.md` §7.2). [renderableRegionPath] then returns `null`.
 */
class RegionTerminus(
    private val client: TenshuClient,
    private val stager: RegionBundleStager?,
) {

    /**
     * Whether an installed region is read in place through Control rather than staged into the app:
     * true where no [stager] is bound (the desktop, `maps-region-delivery.md` §7.2).
     */
    val readsInstalledInPlace: Boolean get() = stager == null

    /**
     * Drains the first installed region's bytes into the [stager]'s file store and returns the
     * staged `.pmtiles` path. No stager (headless dev) or nothing installed → `null` → the basemap
     * keeps the bundled demo. Point-agnostic; [renderableRegionPathFor] is the coverage-aware form.
     */
    suspend fun renderableRegionPath(): String? = renderableRegionPathFor(null)

    /**
     * Resolves the installed region that best covers [point] and drains its bytes into the
     * [stager]'s file store, returning the staged `.pmtiles` path. When [point] is null (or no
     * installed region covers it), falls back to the first installed region — so a single-region
     * user always gets a real basemap, while a multi-region user (a Timeline trip crossing borders)
     * gets the tightest covering one ([RegionResolver], D7 granularity). No stager or nothing
     * installed → `null` → the basemap keeps the bundled demo.
     *
     * With [requireCovering], a [point] no installed region covers answers `null` instead of the
     * first region: a caller that would refuse a region missing its point must not have it staged
     * (a region can be gigabytes).
     */
    suspend fun renderableRegionPathFor(point: LatLng?, requireCovering: Boolean = false): String? {
        val stager = stager ?: return null
        val target = installedFor(point, requireCovering) ?: return null
        val regionId = target.regionId.get()
        return stageRegionBundle(stager, regionId, target.byteSize.get()) { offset, length ->
            client.mapRegionService.readRegionRange(regionId, offset, length).getOrNull()?.get()
        }
    }

    /**
     * The installed region that best covers [point], **read in place**: a lazy [RegionStreamHandle]
     * whose reads ride `readRegionRange`, the installed-only op (`maps-region-delivery.md` §7.2). The
     * same choice of region as [renderableRegionPathFor], with nothing copied into the app.
     *
     * ⚠⚠ Never the tile host: `readRegionRange` reads Control's store and fails for a region that is not
     * there, where `streamRegionRange` ([renderableStream]) would fetch it from the CDN. So a caller whose
     * opening view may not be streamed (Photos' places map, `photos-places-map.md` §5) can draw this and
     * tell the tile host nothing. A region deleted under an open map reads as failures, never as a fetch.
     *
     * Null when nothing is installed (or, with [requireCovering], nothing installed covers [point]), or
     * when Control cannot be reached. Asks Control regardless of [stager]; see [readsInstalledInPlace].
     */
    suspend fun installedStream(point: LatLng?, requireCovering: Boolean = false): RegionStreamHandle? {
        val target = installedFor(point, requireCovering) ?: return null
        return inPlace(target.regionId.get(), target.byteSize.get())
    }

    /** The installed region [regionId] read in place, as [installedStream]; null when it is not installed. */
    suspend fun installedStreamOf(regionId: String): RegionStreamHandle? {
        val target = client.mapRegionService.installed().getOrNull()?.toList().orEmpty()
            .firstOrNull { it.regionId.get() == regionId } ?: return null
        return inPlace(regionId, target.byteSize.get())
    }

    private fun inPlace(regionId: String, byteSize: Long): RegionStreamHandle? {
        if (byteSize <= 0L) return null
        return RegionStreamHandle(
            regionId = regionId,
            totalSize = byteSize,
            onDevice = true,
            readRange = { offset, length ->
                client.mapRegionService.readRegionRange(regionId, offset, length).getOrNull()?.get()
            },
        )
    }

    /** The installed region covering [point] (tightest box), else the first unless [requireCovering]. */
    private suspend fun installedFor(point: LatLng?, requireCovering: Boolean) =
        client.mapRegionService.installed().getOrNull()?.toList().orEmpty().takeIf { it.isNotEmpty() }?.let { installed ->
            val covering = point?.let { resolveCovering(it, installed.map { r -> r.regionId.get() }.toSet()) }
            installed.firstOrNull { it.regionId.get() == covering }
                ?: if (requireCovering) null else installed.first()
        }

    /**
     * The staged `.pmtiles` path of the installed region [regionId], or `null` when it is not
     * installed or there is no stager. For a caller that lets the user pick a region by name: where
     * one region's box contains another's centre, [renderableRegionPathFor] answers the tighter
     * one, which is not the one that was picked.
     */
    suspend fun renderableRegionPathOf(regionId: String): String? {
        val stager = stager ?: return null
        val target = client.mapRegionService.installed().getOrNull()?.toList().orEmpty()
            .firstOrNull { it.regionId.get() == regionId } ?: return null
        return stageRegionBundle(stager, regionId, target.byteSize.get()) { offset, length ->
            client.mapRegionService.readRegionRange(regionId, offset, length).getOrNull()?.get()
        }
    }

    /**
     * The D10 streamed default: a lazy [RegionStreamHandle] over the region [streamRegionFor] picks for
     * [point], whose [RegionStreamHandle.readRange] rides the proxy's `streamRegionRange` op. The render
     * fetches only the covering tiles on demand (no full download, no [stager]); the proxy serves a
     * downloaded region from disk and range-fetches any other from the tile host.
     *
     * [prefer] names the region the caller already chose ([anchorFor]'s [LibraryAnchor.regionId]).
     * Returns `null` when the catalog is empty/unreachable, so the caller falls back to the whole-region
     * path then the bundled demo. ⚠ A failed install read counts as nothing downloaded: the map then
     * streams from the network, which is the lesser failure.
     *
     * ⚠ Where installed regions are read in place ([readsInstalledInPlace]) there is no whole-region
     * path to fall back to, so an empty or unreachable catalog answers [installedStream] instead: a
     * downloaded region still draws on a device that cannot reach the tile host. ⚠ With no catalog that
     * region is not chosen by coverage (the first installed one, as the staged fallback was), so a caller
     * that must know whether the *stream* failed passes [installedWithoutCatalog] = false.
     */
    suspend fun renderableStream(
        point: LatLng? = null,
        prefer: String? = null,
        installedWithoutCatalog: Boolean = true,
    ): RegionStreamHandle? {
        val entries = client.mapRegionService.catalog().getOrNull()?.regions?.toList().orEmpty()
        if (entries.isEmpty()) return if (readsInstalledInPlace && installedWithoutCatalog) installedStream(point) else null

        val installed = client.mapRegionService.installed().getOrNull()
            ?.toList()
            ?.map { it.regionId.get() }
            ?.toSet()
            .orEmpty()
        val resolvable = entries.mapNotNull { entry ->
            val bounds = GeoBounds.parseBbox(entry.coverage.get()) ?: return@mapNotNull null
            ResolvableRegion(regionId = entry.regionId.get(), bounds = bounds, bundlePath = entry.regionId.get())
        }
        val worldIds = entries.filter { it.isWholeWorld }.map { it.regionId.get() }.toSet()
        val chosen = streamRegionFor(point, prefer, resolvable, installed, worldIds)
        val entry = entries.firstOrNull { it.regionId.get() == chosen } ?: entries.first()

        val regionId = entry.regionId.get()
        return RegionStreamHandle(
            regionId = regionId,
            totalSize = entry.byteSize.get(),
            onDevice = regionId in installed,
            readRange = { offset, length ->
                client.mapRegionService.streamRegionRange(regionId, offset, length).getOrNull()?.get()
            },
        )
    }

    /**
     * The **offline offer** for [point] (`maps-region-delivery.md` §7.1 track 3d): which catalog region
     * covers this place/route, how big it is, and whether it is already resident. Backs the in-app
     * contextual trigger ("keep this area offline") that D5-amended leaves to the apps, while the
     * canonical management surface stays in Control.
     *
     * ⚠ The map **already works without this** — an uninstalled region streams (D10). So the affordance
     * this feeds is not "make the map work", it is "stop needing the network for it": availability and
     * privacy (a resident region is served from disk, so no per-viewport request pattern reaches the CDN
     * at all — T-MR-03). Callers should say that honestly rather than implying the map is broken.
     *
     * Null when the catalog is unreachable/empty, or when no region covers [point] — there is nothing to
     * offer, and the caller shows nothing.
     *
     * ⚠⚠ The whole-world region ([isWholeWorld]) is never offered: it covers every point, so without this
     * every place outside the downloadable regions would offer the planet, ~70 GB. It streams instead.
     */
    suspend fun offerFor(point: LatLng?): RegionOffer? {
        val catalog = client.mapRegionService.catalog().getOrNull() ?: return null
        val entries = catalog.regions.toList()
        if (entries.isEmpty()) return null

        val allIds = entries.filterNot { it.isWholeWorld }.map { it.regionId.get() }.toSet()
        // Only a region that genuinely covers the point may be offered: falling back to "the first
        // region" here would invite the user to download a bundle that does not contain their place.
        val coveringId = point?.let { resolveCovering(it, allIds) } ?: return null
        val entry = entries.firstOrNull { it.regionId.get() == coveringId } ?: return null

        val residentIds = client.mapRegionService.installed().getOrNull()
            ?.toList()
            ?.map { it.regionId.get() }
            ?.toSet()
            .orEmpty()

        return RegionOffer(
            regionId = coveringId,
            name = entry.name.get(),
            byteSize = entry.byteSize.get(),
            installed = coveringId in residentIds,
        )
    }

    /**
     * The offline offer for a **route** (`maps-region-delivery.md` §7.1 track 3d, Timeline): the set of
     * catalog regions covering *any* point of it, each with its size and residency.
     *
     * A route is not a point. A trip can cross a border — or simply sit near one — so "the region covering
     * this trip" is genuinely a **set**, and its cost is the **sum** of the ones not yet resident. Offering
     * a single region (say, the one under the centroid) would silently under-deliver on exactly the
     * journeys Timeline exists for: the far end of the route would still need the network.
     *
     * Each point resolves to its **tightest** covering region (D7), and the results are deduplicated — a
     * dense polyline inside one city yields one region, not one per vertex. Points that no region covers
     * contribute nothing (they simply cannot be kept offline). Empty when the catalog is unreachable, the
     * route is empty, or nothing covers any of it. ⚠ The whole-world region is not a candidate ([offerFor]).
     */
    suspend fun offersForRoute(points: List<LatLng>): List<RegionOffer> {
        if (points.isEmpty()) return emptyList()
        val catalog = client.mapRegionService.catalog().getOrNull() ?: return emptyList()
        val entries = catalog.regions.toList().filterNot { it.isWholeWorld }
        if (entries.isEmpty()) return emptyList()

        // Catalog + install state are fetched once, then every point is resolved locally — a route can
        // have hundreds of vertices and each must not cost a round trip.
        val residentIds = client.mapRegionService.installed().getOrNull()
            ?.toList()
            ?.map { it.regionId.get() }
            ?.toSet()
            .orEmpty()

        val resolvable = entries.mapNotNull { entry ->
            val bounds = GeoBounds.parseBbox(entry.coverage.get()) ?: return@mapNotNull null
            ResolvableRegion(regionId = entry.regionId.get(), bounds = bounds, bundlePath = entry.regionId.get())
        }
        val coveringIds = points
            .mapNotNull { RegionResolver.coveringRegion(it, resolvable)?.regionId }
            .toSet()

        return entries
            .filter { it.regionId.get() in coveringIds }
            .map { entry ->
                val regionId = entry.regionId.get()
                RegionOffer(
                    regionId = regionId,
                    name = entry.name.get(),
                    byteSize = entry.byteSize.get(),
                    installed = regionId in residentIds,
                )
            }
    }

    /**
     * The catalog regions to download so that every point of the route has an offline map, or `null`
     * when that cannot be told (`control-settings-topics.md` ST-5, Fit).
     *
     * ⚠⚠ Not [offersForRoute] with its `installed` flag: that resolves each point to its *tightest* catalog
     * region, so a route already covered by a larger downloaded region would still read as missing. Here a
     * point that ANY downloaded region covers is satisfied. ⚠ A failed catalog or install read is `null`,
     * never "nothing is installed". ⚠ The whole-world region is never named: a point only it covers cannot
     * be kept offline ([offerFor]).
     */
    suspend fun missingForRoute(points: List<LatLng>): List<String>? {
        if (points.isEmpty()) return emptyList()
        val catalog = client.mapRegionService.catalog().getOrNull() ?: return null
        val installed = client.mapRegionService.installed().getOrNull()
            ?.toList()
            ?.map { it.regionId.get() }
            ?.toSet()
            ?: return null
        val resolvable = catalog.regions.toList().filterNot { it.isWholeWorld }.mapNotNull { entry ->
            val bounds = GeoBounds.parseBbox(entry.coverage.get()) ?: return@mapNotNull null
            ResolvableRegion(regionId = entry.regionId.get(), bounds = bounds, bundlePath = entry.regionId.get())
        }
        return missingRegionsForRoute(points, resolvable, installed)
    }

    /**
     * Where a map of [points] should look for its region, and which region it should stream
     * ([libraryAnchor]): [LibraryAnchor.at] is null when no region covers any of them, and the whole
     * answer is null when the catalog cannot be read. A catalog read and a local match: nothing leaves
     * the device.
     *
     * ⚠⚠ Not the centre of the points' extent: a library in Bavaria and in Portugal has its centre over
     * the Pyrenees, where no region is, and a map that asked there found nothing to draw or offer.
     */
    suspend fun anchorFor(points: List<LatLng>): LibraryAnchor? {
        if (points.isEmpty()) return LibraryAnchor(null)
        val catalog = client.mapRegionService.catalog().getOrNull() ?: return null
        val installed = client.mapRegionService.installed().getOrNull()
            ?.toList()
            ?.map { it.regionId.get() }
            ?.toSet()
            .orEmpty()
        val entries = catalog.regions.toList()
        val resolvable = entries.mapNotNull { entry ->
            val bounds = GeoBounds.parseBbox(entry.coverage.get()) ?: return@mapNotNull null
            ResolvableRegion(regionId = entry.regionId.get(), bounds = bounds, bundlePath = entry.regionId.get())
        }
        val worldIds = entries.filter { it.isWholeWorld }.map { it.regionId.get() }.toSet()
        // One covering lookup per photo: off the caller's (often the main) thread.
        return withContext(Dispatchers.Default) { libraryAnchor(points, resolvable, installed, worldIds) }
            ?: LibraryAnchor(null)
    }

    /**
     * Downloads a region's whole bundle into Control's canonical store ("keep this offline"). Returns
     * whether it landed; the proxy sha256-gates the bytes and swaps them in atomically. Slow — a region
     * is hundreds of MB — so callers must show progress and stay cancellable.
     */
    suspend fun download(regionId: String, allowMetered: Boolean = false): Boolean =
        client.mapRegionService.downloadRegion(regionId, allowMetered).getOrNull() != null

    /**
     * A **push stream** of [regionId]'s downloaded bytes so far, while a [download] is in flight
     * (`maps-region-delivery.md` §7.1, download UX). The proxy pushes a tick per streamed chunk over the
     * `downloadProgress` stream op — a genuine flow, not the old 700 ms poll. Since the download is streamed
     * (track 3e) this is the actual bytes on disk, so a stalled fetch shows a stalled bar. Bytes (not a
     * fraction) so a caller downloading several regions can total them; the flow **completes** when the
     * download finishes, and the caller learns success/failure from [download]'s own return.
     */
    fun downloadProgress(regionId: String): Flow<Long> =
        client.mapRegionService.downloadProgress(regionId).map { it.writtenBytes.get() }.quietOnFailure()

    /**
     * The id of the tightest installed region covering [point], via the catalog's coverage boxes,
     * or null if the catalog is unavailable / no installed region covers the point. Only installed
     * ids ([installedIds]) are considered, so the caller always has bytes to stage.
     */
    private suspend fun resolveCovering(point: LatLng, installedIds: Set<String>): String? {
        val catalog = client.mapRegionService.catalog().getOrNull() ?: return null
        val resolvable = catalog.regions.toList().mapNotNull { entry ->
            val id = entry.regionId.get()
            if (id !in installedIds) return@mapNotNull null
            val bounds = GeoBounds.parseBbox(entry.coverage.get()) ?: return@mapNotNull null
            ResolvableRegion(regionId = id, bounds = bounds, bundlePath = id)
        }
        return RegionResolver.coveringRegion(point, resolvable)?.regionId
    }
}

/**
 * ⚠ A download's progress is display only: a progress stream that fails upstream ends quietly. Every
 * caller collects it as a sibling of the `downloadRegion` call in one scope, where its throw cancelled
 * that call while Control went on to land the bytes (the map reported failed when it was there), or
 * crashed a view model's scope. The caller's own cancellation still propagates (`Flow.catch` rethrows
 * it), and a throw from the collector's own lambda is the caller's to contain.
 */
fun Flow<Long>.quietOnFailure(): Flow<Long> = catch { }

/**
 * The tightest catalog region for every point that no **downloaded** region covers, deduplicated in
 * route order. Pure, for [RegionTerminus.missingForRoute] and its test.
 */
internal fun missingRegionsForRoute(
    points: List<LatLng>,
    catalog: List<ResolvableRegion>,
    installedIds: Set<String>,
): List<String> {
    val downloaded = catalog.filter { it.regionId in installedIds }
    return points
        .filter { RegionResolver.coveringRegion(it, downloaded) == null }
        .mapNotNull { RegionResolver.coveringRegion(it, catalog)?.regionId }
        .distinct()
}

/**
 * The region a map at [point] streams (`maps-region-delivery.md` §6.2). Pure, for
 * [RegionTerminus.renderableStream] and its test.
 *
 *  1. [prefer], when the catalog has it and its box holds [point].
 *  2. The tightest **downloaded** region whose box holds [point]: the proxy serves it from disk.
 *  3. The whole-world region ([worldIds]) when the catalog has one.
 *  4. Without one, the tightest catalog region whose box holds [point]; null when none does.
 *
 * ⚠⚠ A region that is not downloaded is never streamed while the world is in the catalog. Boxes overlap
 * (Salzburg is inside Bavaria's, which is smaller than Austria's), so "the tightest box" sent a device
 * holding Austria to the network for Bavaria, and kept one tile cache per region for the same ground.
 */
internal fun streamRegionFor(
    point: LatLng?,
    prefer: String?,
    catalog: List<ResolvableRegion>,
    installedIds: Set<String>,
    worldIds: Set<String>,
): String? {
    catalog.firstOrNull { it.regionId == prefer && (point == null || it.bounds.contains(point)) }
        ?.let { return it.regionId }
    val regional = catalog.filter { it.regionId !in worldIds }
    RegionResolver.coveringRegion(point, regional.filter { it.regionId in installedIds })?.let { return it.regionId }
    catalog.firstOrNull { it.regionId in worldIds }?.let { return it.regionId }
    return RegionResolver.coveringRegion(point, regional)?.regionId
}

/**
 * [RegionTerminus.anchorFor]'s answer: [at] is null when no catalog region covers any of the points
 * (never, with a whole-world region in the catalog). [regionId] is the region the map should stream
 * ([RegionTerminus.renderableStream]'s `prefer`), null with [at].
 */
data class LibraryAnchor(val at: LatLng?, val regionId: String? = null)

/**
 * Where a map of [points] anchors, and on which region. Pure, for [RegionTerminus.anchorFor] and its test.
 *
 *  1. A regional (not whole-world) region whose box holds **every** point: that one, an installed one
 *     first, then the tightest. Its archive draws the whole library. With a whole-world region in the
 *     catalog only a **downloaded** one counts: any other is not streamed ([streamRegionFor]).
 *  2. Otherwise the point is in the regional region holding the most points (each point counts for its
 *     tightest region, an installed one first, so a downloaded region still draws the opening without the
 *     network), and the region is the **whole-world** one ([worldIds]) when the catalog has it: a map draws
 *     one archive at a time (`PhotoStreamGate`), so a regional one would leave the rest of the library
 *     blank until the user moved off it (`photos-places-map.md` §6.7).
 *  3. Without a whole-world region, case 2's region, as before it was published.
 *
 * Of the chosen points, the one nearest their mean is [LibraryAnchor.at]. Null when no region covers any
 * point.
 *
 * ⚠⚠ Not the centre of the points' extent: a library in Bavaria and in Portugal has its centre over the
 * Pyrenees, where no regional region is.
 */
internal fun libraryAnchor(
    points: List<LatLng>,
    catalog: List<ResolvableRegion>,
    installedIds: Set<String>,
    worldIds: Set<String> = emptySet(),
): LibraryAnchor? {
    if (points.isEmpty()) return null
    val regional = catalog.filter { it.regionId !in worldIds }
    val world = catalog.firstOrNull { it.regionId in worldIds }
    val holdsAll = regional
        .filter { region -> world == null || region.regionId in installedIds }
        .filter { region -> points.all { region.bounds.contains(it) } }
        .minWithOrNull(compareBy<ResolvableRegion>({ it.regionId !in installedIds }, { it.bounds.area }))
    if (holdsAll != null) return LibraryAnchor(nearestMean(points), holdsAll.regionId)

    val best = points.groupBy { RegionResolver.coveringRegion(it, regional)?.regionId }
        .filterKeys { it != null }
        .entries
        .maxWithOrNull(compareBy<Map.Entry<String?, List<LatLng>>>({ it.key in installedIds }, { it.value.size }))
    return when {
        best != null -> LibraryAnchor(nearestMean(best.value), world?.regionId ?: best.key)
        world != null -> LibraryAnchor(nearestMean(points), world.regionId)
        else -> null
    }
}

/** The point of [points] nearest their mean: a real photo's place, never an average over open sea. */
private fun nearestMean(points: List<LatLng>): LatLng {
    val lat = points.sumOf { it.latitude } / points.size
    val lng = points.sumOf { it.longitude } / points.size
    return points.minBy { (it.latitude - lat) * (it.latitude - lat) + (it.longitude - lng) * (it.longitude - lng) }
}
