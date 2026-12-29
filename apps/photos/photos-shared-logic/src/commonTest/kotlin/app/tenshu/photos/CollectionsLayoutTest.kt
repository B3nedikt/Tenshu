package app.tenshu.photos

import app.tenshu.photos.data.AlbumSummary
import app.tenshu.photos.model.PeopleStatus
import app.tenshu.photos.model.Photo
import app.tenshu.photos.ui.screens.collections.CollectionSection
import app.tenshu.photos.ui.screens.collections.CollectionsLayout
import app.tenshu.photos.ui.screens.collections.CollectionsTile
import app.tenshu.photos.ui.screens.collections.CollectionsUiState
import app.tenshu.photos.ui.screens.collections.IndexingRemedy
import app.tenshu.photos.ui.screens.collections.NOT_INDEXED_INDEX_NOW_IN_CONTROL
import app.tenshu.photos.ui.screens.collections.SectionLoad
import app.tenshu.photos.ui.screens.collections.SmartAlbum
import app.tenshu.photos.ui.screens.collections.peopleStatusLine
import app.tenshu.photos.ui.screens.feed.FeedError
import app.tenshu.photos.ui.screens.search.ModelsSwitchHome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Collections tab, decided once for both shells. */
class CollectionsLayoutTest {

    private fun smart(id: String) = SmartAlbum(id, id, "1 photo", listOf(Photo("/$id.jpg", 1L, isVideo = false, contentId = id)))
    private fun album(id: String) = AlbumSummary(id, id, createdAtMs = 1, photoCount = 1, coverPath = null)

    private fun content(state: CollectionsUiState, groupingRunsHere: Boolean = true) =
        assertIs<CollectionsLayout.Content>(CollectionsLayout.of(state, groupingRunsHere))

    @Test
    fun anUnreachableProxyIsAnError_neverAnEmptyShelf() {
        val layout = CollectionsLayout.of(CollectionsUiState(error = FeedError.Unreachable), groupingRunsHere = true)
        assertTrue((layout as CollectionsLayout.Failed).message.startsWith("Can't reach Tenshu Control."))
    }

    @Test
    fun aFailedRefreshOverContentKeepsTheContent_andSaysSo() {
        val layout = content(CollectionsUiState(albums = listOf(album("a")), error = FeedError.Unreachable))
        assertEquals("Can't reach Tenshu Control — showing what was loaded.", layout.refreshFailure)
        assertEquals(1, layout.albums.size)
    }

    @Test
    fun theTrashIsAlwaysUnderUtilities_evenOverAnEmptyLibrary() {
        // ⚠ `photos-ios.md` PIO-D3: the trash can hold photographs the library no longer shows, and
        // the way back to them must not depend on there being anything else on the tab.
        val utilities = content(CollectionsUiState()).utilities
        assertEquals(listOf(app.tenshu.photos.ui.screens.collections.CollectionsUtility.Kind.TRASH), utilities.map { it.kind })
        assertEquals("Trash", utilities.single().title)
    }

    @Test
    fun theAlbumsRowIsAlwaysThere_viewAllOnlyWithAlbums() {
        val empty = content(CollectionsUiState())
        assertTrue(empty.albums.isEmpty())
        assertEquals(false, empty.albumsViewAll, "nothing to view all of")
        assertNotNull(empty.emptyText, "and the tab says it is empty")
        assertEquals(true, content(CollectionsUiState(albums = listOf(album("a")))).albumsViewAll)
    }

    @Test
    fun derivedRowsAppearOnlyWithSomethingInThem_inOrder_andCappedAtTheRowLimit() {
        val places = List(20) { smart("p$it") }
        val layout = content(CollectionsUiState(places = places, years = listOf(smart("2024"))))
        assertEquals(listOf(CollectionSection.PLACES, CollectionSection.YEARS), layout.rows.map { it.section })
        assertEquals(CollectionsLayout.ROW_LIMIT, layout.rows.first().albums.size)
    }

    @Test
    fun peopleExplainsAnEmptySection_butOnlyWhereThereArePhotographsAndTheRemedyCanBeTaken() {
        val unindexed = CollectionsUiState(
            years = listOf(smart("2024")),
            peopleStatus = PeopleStatus.Unavailable(org.tenshu.inference.FaceGroupsUnavailable.Reasons.NOT_INDEXED),
        )
        assertNotNull(content(unindexed).people?.statusLine, "says why nobody is there")
        assertNull(content(unindexed, groupingRunsHere = false).people, "no nag where faces cannot be grouped")
        assertNull(content(unindexed.copy(years = emptyList())).people, "no photographs, no ask to index them")
    }

    /**
     * `ios-face-grouping.md` F7: where Photos runs its own proxy (iOS), People's line sends the user to
     * PHOTOS' Settings → Models — Control-on-iOS has no such screen — and a pass there starts with
     * *Index now*, not Android's idle-and-charging schedule. Control's lines are unchanged.
     */
    @Test
    fun peoplesLineNamesThisAppsModelsScreenWhereThisAppRunsItsOwnProxy() {
        fun line(reason: String?, home: ModelsSwitchHome) = (
            CollectionsLayout.of(
                CollectionsUiState(
                    years = listOf(smart("2024")),
                    peopleStatus = reason?.let { PeopleStatus.Unavailable(it) } ?: PeopleStatus.Available,
                ),
                groupingRunsHere = true,
                modelsSwitch = home,
            ) as CollectionsLayout.Content
            ).people?.statusLine
        val reasons = org.tenshu.inference.FaceGroupsUnavailable.Reasons
        assertEquals(
            "To see people here, turn on \"Group photos by people\" for this device in Photos, under Settings → Models.",
            line(reasons.NO_CONSENT, ModelsSwitchHome.THIS_APP),
        )
        assertEquals(
            "To see people here, download the face model in Photos, under Settings → Models.",
            line(reasons.NO_BACKEND, ModelsSwitchHome.THIS_APP),
        )
        assertEquals(
            "People appear after Photos looks through your photos on this device. Tap Index now, under Settings → Models.",
            line(reasons.NOT_INDEXED, ModelsSwitchHome.THIS_APP),
        )
        assertEquals("No people found yet.", line(null, ModelsSwitchHome.THIS_APP))
        assertEquals(
            "To see people here, download the face models in Control, under Settings → Models.",
            line(reasons.NO_BACKEND, ModelsSwitchHome.CONTROL),
        )
        val pending = (
            CollectionsLayout.of(
                CollectionsUiState(years = listOf(smart("2024")), peopleStatus = PeopleStatus.Unavailable(reasons.NO_BACKEND)),
                groupingRunsHere = true,
                modelsSwitch = ModelsSwitchHome.THIS_APP,
                faceModelPending = true,
            ) as CollectionsLayout.Content
            ).people?.statusLine
        assertEquals("People appear once the face model is ready on this device.", pending, "never 'download' a model already here")
        listOf(reasons.NO_CONSENT, reasons.NO_BACKEND, reasons.NOT_INDEXED).forEach { reason ->
            assertTrue("Control" !in line(reason, ModelsSwitchHome.THIS_APP)!!, "$reason names Control on iOS")
        }
    }

    /**
     * ⚠⚠ People whose names synced from another device are on screen before this one has looked at a
     * photograph. "People appear after…" above them reads as broken, so every remedy then says what it
     * ADDS — and still names the same place and button as the line for an empty row.
     */
    @Test
    fun withPeopleAlreadyShownTheLineSaysSomeMayBeMissing_neverThatPeopleAppearLater() {
        val reasons = org.tenshu.inference.FaceGroupsUnavailable.Reasons
        for (home in ModelsSwitchHome.entries) for (reason in listOf(reasons.NO_CONSENT, reasons.NO_BACKEND, reasons.NOT_INDEXED, reasons.UNCALIBRATED)) {
            for (remedy in IndexingRemedy.entries) for (pending in listOf(false, true)) {
                fun line(hasPeople: Boolean) = peopleStatusLine(
                    PeopleStatus.Unavailable(reason), hasPeople, groupingRunsHere = true, modelsSwitch = home,
                    faceModelPending = pending, indexingRemedy = remedy,
                )!!
                val shown = line(hasPeople = true)
                assertTrue(shown.startsWith("Some people may be missing") || shown.startsWith("To see everyone here, "), shown)
                for (named in listOf("Index now", "Settings → Models", "in Control", "in Photos", "download", "charging")) {
                    assertEquals(named in line(hasPeople = false), named in shown, "$named: $shown")
                }
            }
        }
    }

    /**
     * ⚠⚠ Where Control indexes, the not-indexed line names the remedy of the platform: Android's
     * idle-and-charging wait (unchanged), and on a desktop *Index now* — whose Control indexes on a
     * schedule only while it runs, on mains power and after five idle minutes, and has no charger to
     * name (`inference-service.md` §32.9, §34). Only that line moves; the others are the same.
     */
    @Test
    fun theNotIndexedLineNamesIndexNowOnADesktop_andTheChargerOnAPhone() {
        val reasons = org.tenshu.inference.FaceGroupsUnavailable.Reasons
        fun line(reason: String, remedy: IndexingRemedy) = (
            CollectionsLayout.of(
                CollectionsUiState(years = listOf(smart("2024")), peopleStatus = PeopleStatus.Unavailable(reason)),
                groupingRunsHere = true,
                indexingRemedy = remedy,
            ) as CollectionsLayout.Content
            ).people?.statusLine
        assertEquals(
            "People appear after this device indexes your photos, while it's idle and charging.",
            line(reasons.NOT_INDEXED, IndexingRemedy.WAIT_FOR_IDLE_AND_CHARGING),
        )
        assertEquals(
            "People appear after this device looks through your photos. " +
                "To start now, choose Index now in Control, under Settings → Models.",
            line(reasons.NOT_INDEXED, IndexingRemedy.INDEX_NOW),
        )
        assertEquals(NOT_INDEXED_INDEX_NOW_IN_CONTROL, line(reasons.NOT_INDEXED, IndexingRemedy.INDEX_NOW))
        assertTrue("charg" !in line(reasons.NOT_INDEXED, IndexingRemedy.INDEX_NOW)!!, "a desktop has no charger to wait on")
        // ⚠ The default is the phone's: a caller that forgets the fact keeps Android's wording.
        assertEquals(
            line(reasons.NOT_INDEXED, IndexingRemedy.WAIT_FOR_IDLE_AND_CHARGING),
            peopleStatusLine(PeopleStatus.Unavailable(reasons.NOT_INDEXED), hasPeople = false, groupingRunsHere = true),
        )
        for (reason in listOf(reasons.NO_CONSENT, reasons.NO_BACKEND, reasons.UNCALIBRATED)) {
            assertEquals(
                line(reason, IndexingRemedy.WAIT_FOR_IDLE_AND_CHARGING),
                line(reason, IndexingRemedy.INDEX_NOW),
                "$reason does not depend on the schedule",
            )
        }
        // ⚠ Where this app owns the models (iOS), its own *Index now* line stands whatever the fact.
        assertEquals(
            "People appear after Photos looks through your photos on this device. Tap Index now, under Settings → Models.",
            peopleStatusLine(
                PeopleStatus.Unavailable(reasons.NOT_INDEXED),
                hasPeople = false,
                groupingRunsHere = true,
                modelsSwitch = ModelsSwitchHome.THIS_APP,
                indexingRemedy = IndexingRemedy.WAIT_FOR_IDLE_AND_CHARGING,
            ),
        )
    }

    /**
     * ⚠⚠ An older Control beside this build (`photos-ai-windows.md` §3.5): it answers NO_BACKEND for good,
     * and where its catalog lists no face model People says so, with no download line and no button.
     * Unknown (`null`) keeps the download line and its button.
     */
    @Test
    fun whereControlOffersNoFaceModelPeopleNeverAsksForADownload() {
        val state = CollectionsUiState(
            years = listOf(smart("2024")),
            peopleStatus = PeopleStatus.Unavailable(org.tenshu.inference.FaceGroupsUnavailable.Reasons.NO_BACKEND),
        )
        fun people(offered: Boolean?) =
            assertIs<CollectionsLayout.Content>(CollectionsLayout.of(state, groupingRunsHere = true, faceModelOffered = offered)).people!!
        val old = people(false)
        assertEquals(app.tenshu.photos.ui.screens.collections.NO_FACE_MODEL_OFFERED, old.statusLine)
        assertNull(old.setup, "no page to open: that Control has no download")
        for (offered in listOf(true, null)) {
            assertEquals("To see people here, download the face models in Control, under Settings → Models.", people(offered).statusLine)
            assertNotNull(people(offered).setup)
        }
    }

    @Test
    fun theTilesAreFavouritesAndDuplicates_plusVideosWhenThereAreAny() {
        assertEquals(
            listOf(CollectionsTile.Kind.FAVOURITES, CollectionsTile.Kind.DUPLICATES),
            content(CollectionsUiState()).tiles.map { it.kind },
        )
        val videos = smart("videos")
        val tiles = content(CollectionsUiState(videos = videos)).tiles
        assertEquals(videos, tiles.last().smartAlbum)
    }

    @Test
    fun aRouteFindsItsSectionByIdOrByAlias() {
        // ⚠ Naming a second cluster re-keys a person's card; the open route may hold an alias.
        val person = smart("person:1").copy(alternateIds = listOf("person:7"))
        val state = CollectionsUiState(people = listOf(person))
        assertEquals(person, state.smartAlbumFor("person:1"))
        assertEquals(person, state.smartAlbumFor("person:7"), "the alias still reaches it")
        assertNull(state.smartAlbumFor("person:9"))
    }

    @Test
    fun anAlbumScreenSaysWhyThereIsNoGrid_andNothingWhileLoadingOrWithPhotos() {
        val photo = Photo("/a.jpg", 1L, isVideo = false, contentId = "a")
        fun text(s: app.tenshu.photos.ui.screens.albumdetail.AlbumDetailUiState) = s.statusText
        assertNull(text(app.tenshu.photos.ui.screens.albumdetail.AlbumDetailUiState(loading = true)))
        assertNull(text(app.tenshu.photos.ui.screens.albumdetail.AlbumDetailUiState(loading = false, photos = listOf(photo))))
        assertEquals(
            "This album is empty.\nAdd photos to it from the feed.",
            text(app.tenshu.photos.ui.screens.albumdetail.AlbumDetailUiState(loading = false)),
        )
        assertEquals(
            "No favourites yet.\nTap the heart on a photo to keep it here.",
            text(app.tenshu.photos.ui.screens.albumdetail.AlbumDetailUiState(loading = false, editable = false)),
        )
        assertTrue(
            text(app.tenshu.photos.ui.screens.albumdetail.AlbumDetailUiState(loading = false, error = FeedError.Unreachable))!!
                .startsWith("Can't reach Tenshu Control."),
            "an error wins over empty",
        )
    }

    @Test
    fun namedPeopleComeFirstInViewAll_eachHalfKeepingItsOrder() {
        // ⚠ Unnamed clusters (largest first) must not bury the names.
        val big = smart("c1").copy(title = "")
        val ana = smart("c2").copy(title = "Ana")
        val small = smart("c3").copy(title = "")
        val ben = smart("c4").copy(title = "Ben")
        val ordered = CollectionsUiState(people = listOf(big, ana, small, ben)).peopleNamedFirst
        assertEquals(listOf("c2", "c4", "c1", "c3"), ordered.map { it.id })
    }

    // ── §36: per-section states, decided here so both shells draw the same ──────────────────

    @Test
    fun theTabIsDrawnAtOnce_neverAFullScreenSpinner() {
        val layout = CollectionsLayout.of(
            CollectionsUiState(loading = true, libraryLoad = SectionLoad.LOADING, peopleLoad = SectionLoad.LOADING),
            groupingRunsHere = true,
        )
        val content = assertIs<CollectionsLayout.Content>(layout)
        assertTrue(content.libraryPending, "Years shows a placeholder while the walk runs")
        assertTrue(content.people?.pending == true, "People shows a placeholder while its read runs")
    }

    /** ⚠⚠ While People's read is in flight its status holds the default — never said. */
    @Test
    fun peopleSaysNothingAboutModelsWhileItsReadIsInFlight() {
        val people = content(
            CollectionsUiState(years = listOf(smart("year:2026")), peopleLoad = SectionLoad.LOADING),
        ).people
        assertNull(people?.statusLine)
    }

    @Test
    fun aFailedSectionSaysSoBesideItsKeptCards_andAloneWhenItHasNone() {
        val kept = content(CollectionsUiState(years = listOf(smart("year:2026")), libraryLoad = SectionLoad.FAILED))
        assertEquals("Couldn't refresh years.", kept.rows.single { it.section == CollectionSection.YEARS }.failure)

        val none = content(CollectionsUiState(favouriteCount = 1, libraryLoad = SectionLoad.FAILED))
        assertEquals("Couldn't load years.", none.rows.single { it.section == CollectionSection.YEARS }.failure)
        assertNull(none.emptyText, "a failed walk is not an empty library")
    }

    /** An albums failure is the Albums row's; only an unreachable Control is the tab's. */
    @Test
    fun anAlbumsFailureStaysInItsRow() {
        val layout = CollectionsLayout.of(CollectionsUiState(albumsLoad = SectionLoad.FAILED), groupingRunsHere = true)
        assertEquals("Couldn't load your albums.", assertIs<CollectionsLayout.Content>(layout).albumsFailure)
    }

    @Test
    fun aFailedPeopleReadIsSaid_onlyWhereFacesCanBeGrouped() {
        val state = CollectionsUiState(years = listOf(smart("year:2026")), peopleLoad = SectionLoad.FAILED)
        assertEquals("Couldn't load people.", content(state).people?.failure)
        assertNull(content(state, groupingRunsHere = false).people, "no People section to fail in")
    }

    @Test
    fun oneFavouriteReadsOnePhoto() {
        fun favourites(n: Int) = content(CollectionsUiState(favouriteCount = n, favouritesLoad = SectionLoad.LOADED))
            .tiles.single { it.kind == CollectionsTile.Kind.FAVOURITES }.subtitle
        assertEquals("1 photo", favourites(1))
        assertEquals("3 photos", favourites(3))
    }

    @Test
    fun aFailedFavouritesReadDoesNotShowTheOldCount() {
        val tile = content(CollectionsUiState(favouriteCount = 7, favouritesLoad = SectionLoad.FAILED))
            .tiles.single { it.kind == CollectionsTile.Kind.FAVOURITES }
        assertEquals("Couldn't load · Tap to retry", tile.subtitle)
        assertTrue(tile.failed, "and a tap retries")
    }

    /** Every section's own page says its failed read — the same sentence as its row. */
    @Test
    fun everySectionPageSaysItsFailedRead() {
        val state = CollectionsUiState(
            years = listOf(smart("year:2026")),
            libraryLoad = SectionLoad.FAILED,
            albumsLoad = SectionLoad.FAILED,
        )
        assertEquals("Couldn't refresh years.", CollectionsLayout.sectionFailure(CollectionSection.YEARS, state, true))
        assertEquals("Couldn't load your albums.", CollectionsLayout.sectionFailure(CollectionSection.ALBUMS, state, true))
        assertEquals("Couldn't load places.", CollectionsLayout.sectionFailure(CollectionSection.PLACES, state, true), "a failed walk fails places too")
        assertNull(CollectionsLayout.sectionFailure(CollectionSection.PEOPLE, state.copy(peopleLoad = SectionLoad.FAILED), false))
        assertNull(CollectionsLayout.sectionFailure(CollectionSection.YEARS, CollectionsUiState(years = listOf(smart("year:2026"))), true))
    }

    /** No "0 photos" before a favourites read has answered. */
    @Test
    fun favouritesSaysLoadingUntilItsReadAnswers() {
        val tile = content(CollectionsUiState(favouritesLoad = SectionLoad.LOADING, years = listOf(smart("year:2026"))))
            .tiles.single { it.kind == CollectionsTile.Kind.FAVOURITES }
        assertEquals("Loading…", tile.subtitle)
    }

    /** The Videos tile shares the library walk with Years, and its failure. */
    @Test
    fun aFailedLibraryWalkMarksTheKeptVideosTile() {
        val videos = SmartAlbum("videos", "Videos", "3 videos", emptyList())
        val tile = content(CollectionsUiState(videos = videos, libraryLoad = SectionLoad.FAILED))
            .tiles.single { it.kind == CollectionsTile.Kind.VIDEOS }
        assertEquals("Couldn't refresh · Tap to retry", tile.subtitle)
        assertTrue(tile.failed)
    }

    /** Where faces cannot be grouped, a hidden People failure does not hide the empty copy. */
    @Test
    fun aHiddenPeopleFailureDoesNotHideTheEmptyCopy() {
        val state = CollectionsUiState(peopleLoad = SectionLoad.FAILED)
        assertNotNull(content(state, groupingRunsHere = false).emptyText)
        assertNull(content(state, groupingRunsHere = true).emptyText)
    }

    /**
     * ⚠⚠ Pets without faces (`photos-ai-windows.md` A2): the People & pets section
     * exists there, so it says it is loading and that its read failed, and a failed read is not an
     * empty tab — while every line about FACES stays silent, since their remedy cannot be taken.
     */
    @Test
    fun petsWithoutFaces_theSectionLoadsAndFails_butNeverTalksAboutFaces() {
        fun petsOnly(state: CollectionsUiState) = assertIs<CollectionsLayout.Content>(
            CollectionsLayout.of(state, groupingRunsHere = false, petGroupingRunsHere = true),
        )
        val failed = CollectionsUiState(years = listOf(smart("year:2026")), peopleLoad = SectionLoad.FAILED)
        assertEquals("Couldn't load people.", petsOnly(failed).people?.failure)
        assertEquals("Couldn't refresh people.", petsOnly(failed.copy(people = listOf(smart("pet:mochi")))).people?.failure)
        assertEquals(
            "Couldn't load people.",
            CollectionsLayout.sectionFailure(CollectionSection.PEOPLE, failed, groupingRunsHere = false, petGroupingRunsHere = true),
        )
        assertNull(petsOnly(CollectionsUiState(peopleLoad = SectionLoad.FAILED)).emptyText, "a failed read is not an empty tab")

        val loading = CollectionsUiState(years = listOf(smart("year:2026")), peopleLoad = SectionLoad.LOADING)
        assertEquals(true, petsOnly(loading).people?.pending, "a placeholder row while the read is in flight")

        // Loaded, no pets yet, faces unavailable: no face line and no setup button — the row stays away.
        val noBackend = CollectionsUiState(
            years = listOf(smart("year:2026")),
            peopleStatus = PeopleStatus.Unavailable(org.tenshu.inference.FaceGroupsUnavailable.Reasons.NO_BACKEND),
        )
        assertNull(petsOnly(noBackend).people)
        val withPets = petsOnly(noBackend.copy(people = listOf(smart("pet:mochi")), petsOn = true)).people
        assertNotNull(withPets)
        assertNull(withPets.statusLine, "no face line beside pet cards")
        assertNull(withPets.setup)
        assertEquals("People & pets", withPets.title)

        // Neither faces nor pets: the section never exists, as before.
        val neither = assertIs<CollectionsLayout.Content>(CollectionsLayout.of(failed, groupingRunsHere = false, petGroupingRunsHere = false))
        assertNull(neither.people)
        assertNull(CollectionsLayout.sectionFailure(CollectionSection.PEOPLE, failed, groupingRunsHere = false, petGroupingRunsHere = false))
    }

    /** After a failed walk, kept Places and Things cards say they are not current. */
    @Test
    fun keptPlacesAndThingsSayAFailedWalkToo() {
        val state = CollectionsUiState(
            places = listOf(smart("place:a")),
            libraryLoad = SectionLoad.FAILED,
            placesLoad = SectionLoad.FAILED,
            thingsLoad = SectionLoad.FAILED,
        )
        val rows = content(state).rows
        assertEquals("Couldn't refresh places.", rows.single { it.section == CollectionSection.PLACES }.failure)
        assertTrue(rows.none { it.section == CollectionSection.THINGS }, "an empty Things leaves the walk's failure to Years")
    }

    @Test
    fun aPreparingFaceModelHidesOnlyTheDownloadButton() {
        // ⚠ ST-4: while the model is being prepared the line says it will be ready, so a button to
        // download it would ask for one the phone already has. Other reasons keep their button.
        fun setup(reason: String, pending: Boolean) = assertIs<CollectionsLayout.Content>(
            CollectionsLayout.of(
                CollectionsUiState(years = listOf(smart("2024")), peopleStatus = PeopleStatus.Unavailable(reason)),
                groupingRunsHere = true,
                modelsSwitch = app.tenshu.photos.ui.screens.search.ModelsSwitchHome.THIS_APP,
                faceModelPending = pending,
            ),
        ).people?.setup
        val reasons = org.tenshu.inference.FaceGroupsUnavailable.Reasons
        kotlin.test.assertNull(setup(reasons.NO_BACKEND, pending = true))
        kotlin.test.assertNotNull(setup(reasons.NO_BACKEND, pending = false))
        kotlin.test.assertNotNull(setup(reasons.NO_CONSENT, pending = true))
        kotlin.test.assertNotNull(setup(reasons.NOT_INDEXED, pending = true))
    }
}
