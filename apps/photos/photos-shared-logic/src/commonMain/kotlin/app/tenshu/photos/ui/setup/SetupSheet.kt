package app.tenshu.photos.ui.setup

import org.tenshu.inference.InferenceCapability

/**
 * The first-run *Set up Photos* sheet (`photos-feature-onboarding.md` §3, §4, OB-D9): which rows it
 * shows, in what state, and what *Continue* asks for. Pure, so the rules the proposal pins are tests.
 *
 * ⚠⚠ **Every switch starts off, whatever the row says.** A row that is *Ready* is drawn on and cannot be
 * changed here; every other row starts unticked, including one that is on for the user's other devices
 * (§4 *Other devices*). Nothing argues for a feature, and Skip weighs the same as Continue.
 *
 * ⚠⚠ **No row offers a download that already happened** (OB-D9). The size on a row is what the device
 * still lacks for it, and the total under the rows counts a model two rows share once.
 *
 * ⚠ **Unknown is no.** A catalog, install list or consent read that did not answer shows no sheet: it
 * would otherwise offer what the device may already have, or ask again what the user already answered.
 */
object SetupSheet {

    /** One row of *Find your photos*, and the features it turns on, the first one its own switch. */
    enum class Feature(val capabilities: List<InferenceCapability>) {
        /** *By what's in them*. */
        SEARCH(listOf(InferenceCapability.SEMANTIC_IMAGE_SEARCH)),

        /**
         * *By the words in them* (OB-D3). ⚠⚠ The documents switch first: photo text is read into the
         * document index, so the row also makes Drive documents searchable, and says so.
         */
        WORDS(listOf(InferenceCapability.TEXT_IN_DOCUMENTS, InferenceCapability.TEXT_IN_IMAGES)),

        /** *People* (OB-D4). Offered, unticked; the row states custody and deletion. */
        PEOPLE(listOf(InferenceCapability.FACE_CLUSTERING)),

        /** *Pets* (OB-D5): offered like the others, where a model serves `PET_RECOGNITION`. */
        PETS(listOf(InferenceCapability.PET_RECOGNITION)),
        ;

        /** The feature whose consent says whether the row is on. */
        val primary: InferenceCapability get() = capabilities.first()

        /**
         * Whether the row may exist without a model to download: *Search inside documents* needs only
         * the document index, and the proxy refuses it where there is none.
         */
        internal val needsNoModel: Boolean get() = this == WORDS
    }

    enum class Status {
        /** Off here; Continue sets it up, with [Row.bytes] to download. */
        OFF,

        /** On for the user's other devices, not here (§4). Still unticked. */
        ON_ELSEWHERE,

        /** Off here, but everything it needs is already on this device. */
        ALREADY_DOWNLOADED,

        /** On here and nothing left to fetch: drawn on, not offered. */
        READY,
    }

    data class CatalogEntry(val modelId: String, val capabilityIds: List<String>, val byteSize: Long)

    /** One feature's two consent halves, as read. */
    data class Consent(val realm: Boolean, val device: Boolean)

    /** Backup as it stands on this device; `null` where Photos does not back up (desktop, iOS). */
    data class Backup(val enabled: Boolean, val videos: Boolean)

    /** A catalog map region that covers some of the library's photos. */
    data class MapRegion(val regionId: String, val name: String, val byteSize: Long)

    /**
     * The *Places* page (OB-D8) as this device stands. Built wherever Photos draws a places map, whatever
     * the library holds; `null` otherwise, and then there is no second page.
     *
     * @param toDownload the catalog regions covering the library that no installed region covers yet.
     * @param mapsReady some catalog region covers the library and every such part is already installed:
     *   *Download maps* is drawn on, *Ready*.
     * @param mapOnline the map-online switch as stored here; `null` when it could not be read.
     * @param searchOnline *Find places by name online* (§19) as stored here; `null` when it could not be
     *   read, and then there is no page, as for [mapOnline].
     * @param mapOnlineHere whether this platform offers the map-online row at all: iOS streams no map, so
     *   it has none (§21).
     * @param appleMaps *Apple Maps* for the places map (§21) as stored here; `null` when it could not be
     *   read, and then there is no page.
     * @param appleMapsHere whether this platform offers the Apple Maps row: iOS and macOS (AP-D2).
     */
    data class Places(
        val toDownload: List<MapRegion>,
        val mapsReady: Boolean,
        val mapOnline: Boolean?,
        val searchOnline: Boolean?,
        val mapOnlineHere: Boolean = true,
        val appleMaps: Boolean? = null,
        val appleMapsHere: Boolean = false,
    ) {
        /** Whether *Download maps* is drawn: only where a catalog region covers the library (§13.2). */
        val offersMaps: Boolean get() = toDownload.isNotEmpty() || mapsReady

        val mapsBytes: Long get() = toDownload.sumOf { it.byteSize }

        /** Every row this platform draws could be read: an unread one is unknown, and then no page. */
        val known: Boolean
            get() = (!mapOnlineHere || mapOnline != null) && searchOnline != null && (!appleMapsHere || appleMaps != null)

        /** Every row on the page already on: nothing on it to ask. */
        val allOn: Boolean
            get() = (!offersMaps || mapsReady) && (!mapOnlineHere || mapOnline == true) && searchOnline == true &&
                (!appleMapsHere || appleMaps == true)
    }

    /** Everything the sheet is decided from. `null` is unknown. */
    data class Inputs(
        val answered: Boolean?,
        val catalog: List<CatalogEntry>?,
        val installedModelIds: Set<String>?,
        val consents: Map<InferenceCapability, Consent>?,
        val backup: Backup? = null,
        /** Backup exists here but its state could not be read: unknown, so no sheet (§15.1). */
        val backupUnknown: Boolean = false,
        /**
         * Features this device cannot run at all, whatever is downloaded: iOS has no document index.
         * A row is judged and asked for over the rest; a row with none left has no row.
         */
        val notHere: Set<InferenceCapability> = emptySet(),
        /** The *Places* page, or `null` for none ([Places]). */
        val places: Places? = null,
    )

    /** A row of the sheet: [missing] are the models still to fetch, by id, with their sizes. */
    data class Row(
        val feature: Feature,
        val status: Status,
        val missing: Map<String, Long>,
        /** Every capability of the row is on for this device, whatever is still to download. */
        val onHere: Boolean = status == Status.READY,
        /** What the row turns on here: its feature's capabilities but those [Inputs.notHere]. */
        val capabilities: List<InferenceCapability> = feature.capabilities,
        /** Some model serves the row: `false` where it runs without one ([Feature.needsNoModel]). */
        val hasModel: Boolean = true,
    ) {
        val bytes: Long get() = missing.values.sum()

        /** Its models are all on this device, whatever is on: *Already downloaded*, never *No download*. */
        val downloaded: Boolean get() = hasModel && missing.isEmpty()
    }

    /** The sheet: page 1's rows and backup, and [places] for page 2 when there is one. */
    data class Sheet(val rows: List<Row>, val backup: Backup?, val places: Places? = null)

    /** What the user chose: the features ticked, backup, and mobile data for this setup only (OB-D2). */
    data class Choice(
        val features: Set<Feature> = emptySet(),
        val backUp: Boolean = false,
        val videos: Boolean = false,
        val allowsCellular: Boolean = false,
        /** *Download maps for where your photos are* (OB-D8). */
        val downloadMaps: Boolean = false,
        /** *Load the map online where none is downloaded* (OB-D8). */
        val mapOnline: Boolean = false,
        /** *Find places by name online* (§19). */
        val searchOnline: Boolean = false,
        /** *Apple Maps* for the places map (§21). */
        val appleMaps: Boolean = false,
    ) {
        /** *Continue* (or *Done*) with nothing on is the same as Skip (§4). */
        val isEmpty: Boolean
            get() = features.isEmpty() && !backUp && !downloadMaps && !mapOnline && !searchOnline && !appleMaps
    }

    /**
     * What the sheet opens with. ⚠⚠ Every switch starts off **but Apple Maps**, which starts chosen where
     * it is offered and not yet on (AP-D1, the maintainer's call 2026-12-19: most users expect it). This
     * is the sheet's starting answer, not a stored one: nothing is written until *Done*, and a user who
     * never sees the sheet keeps it off.
     */
    fun firstChoice(sheet: Sheet): Choice =
        Choice(appleMaps = sheet.places?.let { it.appleMapsHere && it.appleMaps == false } == true)

    /**
     * The user's answers [edits] over a sheet that was read again ([sheet]): a sheet on screen is re-read
     * as the library syncs, a model lands or the window regains focus. ⚠⚠ The user's edits survive it, so
     * a row unticked stays unticked; only an answer to a row [sheet] no longer has is dropped. *Apple
     * Maps* follows [firstChoice] until the user has touched it ([appleMapsAnswered]), so a page that only
     * now appears still starts on it.
     */
    fun carriedOver(edits: Choice, appleMapsAnswered: Boolean, sheet: Sheet): Choice {
        val places = sheet.places
        val offered = sheet.rows.mapTo(mutableSetOf()) { it.feature }
        return edits.copy(
            features = edits.features intersect offered,
            backUp = edits.backUp && sheet.backup != null,
            videos = edits.videos && sheet.backup != null,
            downloadMaps = edits.downloadMaps && places?.offersMaps == true,
            mapOnline = edits.mapOnline && places?.mapOnlineHere == true,
            searchOnline = edits.searchOnline && places != null,
            appleMaps = if (appleMapsAnswered) edits.appleMaps && places?.appleMapsHere == true else firstChoice(sheet).appleMaps,
        )
    }

    /**
     * The rows, whatever has been answered: Settings → On-device recognition draws the same rows (§4), and the
     * sheet is [sheet] over them. `null` when anything they are read from is unknown.
     */
    fun rows(inputs: Inputs): List<Row>? {
        // A device that runs none of the features has no rows, whatever the catalog says: on iOS without
        // on-device AI the catalog is not readable, and the sheet may still have a *Places* page (§21).
        val offered = Feature.entries.any { feature ->
            feature.primary.offerableInOnboarding && feature.capabilities.any { it !in inputs.notHere }
        }
        if (!offered) return emptyList()
        val catalog = inputs.catalog ?: return null
        val installed = inputs.installedModelIds ?: return null
        val consents = inputs.consents ?: return null
        return Feature.entries.mapNotNull { feature ->
            if (!feature.primary.offerableInOnboarding) return@mapNotNull null
            val here = feature.capabilities.filterNot { it in inputs.notHere }
            if (here.isEmpty()) return@mapNotNull null
            val serving = catalog.filter { entry -> here.any { it.id in entry.capabilityIds } }
            // ⚠ A row that cannot state its size is asking for a decision without its price (§4).
            if (serving.any { it.byteSize <= 0 }) return@mapNotNull null
            if (serving.isEmpty() && !feature.needsNoModel) return@mapNotNull null
            val missing = serving.filter { it.modelId !in installed }.associate { it.modelId to it.byteSize }
            // ⚠ Every capability of the row, not only its first: *By the words* with documents on and
            // photo text off is not *Ready*, and its Continue asks for both.
            val each = here.map { consents[it] ?: Consent(realm = false, device = false) }
            val onHere = each.all { it.realm && it.device }
            val elsewhere = !onHere && each.any { it.realm && !it.device }
            val status = when {
                onHere && missing.isEmpty() -> Status.READY
                elsewhere -> Status.ON_ELSEWHERE
                missing.isEmpty() && serving.isNotEmpty() -> Status.ALREADY_DOWNLOADED
                else -> Status.OFF
            }
            Row(feature, status, missing, onHere, here, hasModel = serving.isNotEmpty())
        }
    }

    /**
     * The sheet to show once, or `null`: answered, unknown, nothing to offer, or every row already on
     * here and backup already on where it exists (OB-D9).
     */
    fun sheet(inputs: Inputs): Sheet? {
        if (inputs.answered != false || inputs.backupUnknown) return null
        val rows = rows(inputs) ?: return null
        val backupDone = inputs.backup?.enabled ?: true
        // ⚠ A Places page whose switch could not be read is unknown, so no page, never "off".
        // A page whose every row is already on has nothing to ask: no page.
        val places = inputs.places?.takeIf { it.known && !it.allOn }
        val placesDone = places?.allOn ?: true
        if (rows.all { it.status == Status.READY } && backupDone && placesDone) return null
        if (rows.isEmpty() && inputs.backup == null && places == null) return null
        return Sheet(rows, inputs.backup, places)
    }

    /**
     * What *Continue* or *Done* will download in all: the ticked rows' models and, with *Download maps*
     * on, the regions still missing (§13.2: the line on page 2 is the total of both pages).
     */
    fun totalBytes(sheet: Sheet, rows: List<Row>, choice: Choice): Long =
        downloadBytes(rows, choice.features) + (if (choice.downloadMaps) sheet.places?.mapsBytes ?: 0L else 0L)

    /** What the ticked rows will download, a model two rows share counted once. */
    fun downloadBytes(rows: List<Row>, features: Set<Feature>): Long =
        rows.filter { it.feature in features && it.status != Status.READY }
            .flatMap { it.missing.entries }
            .associate { it.key to it.value }
            .values.sum()

    /** The features [setUpFeatures] is asked for: every ticked row's, not one already *Ready*. */
    fun capabilitiesFor(rows: List<Row>, features: Set<Feature>): List<InferenceCapability> =
        rows.filter { it.feature in features && it.status != Status.READY }.flatMap { it.capabilities }

    /** *Videos too* turns *Back up* on; *Back up* off turns videos off (§4). */
    fun withBackUp(choice: Choice, on: Boolean): Choice = choice.copy(backUp = on, videos = choice.videos && on)

    fun withVideos(choice: Choice, on: Boolean): Choice = choice.copy(videos = on, backUp = choice.backUp || on)

    /** Whole megabytes, at least 1, the way a person reads a download size. */
    fun megabytes(bytes: Long): Long = maxOf(1L, (bytes + 500_000L) / 1_000_000L)
}
