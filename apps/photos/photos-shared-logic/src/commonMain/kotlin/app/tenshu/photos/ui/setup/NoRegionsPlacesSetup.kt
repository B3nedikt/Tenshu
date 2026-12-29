package app.tenshu.photos.ui.setup

/**
 * The *Places* page's source where Photos downloads no map regions (iOS, `photos-feature-onboarding.md`
 * §21): it offers no region and downloads nothing, so the page asks only its switches (Apple Maps, *Find
 * places by name online*).
 */
object NoRegionsPlacesSetup : PlacesSetupSource {
    override suspend fun regions(): PlacesRegions = PlacesRegions(emptyList(), ready = false)

    override suspend fun download(regionId: String, allowsCellular: Boolean, onBytes: (Long) -> Unit): Boolean = false
}
