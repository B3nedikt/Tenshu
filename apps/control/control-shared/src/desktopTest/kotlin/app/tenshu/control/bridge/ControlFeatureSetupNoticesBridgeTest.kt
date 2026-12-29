package app.tenshu.control.bridge

import app.tenshu.control.notifications.FeatureSetupNotice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** `photos-feature-onboarding.md` §20: the `featureSetupNotices` payload the macOS agent reads. */
class ControlFeatureSetupNoticesBridgeTest {

    @Test
    fun aNoticeCarriesItsKeyAPerAppIdAndTheCatalogueName() {
        val result = featureSetupNoticesResult(
            listOf(FeatureSetupNotice("featureSetup:app.tenshu.photos.ios:1", "app.tenshu.photos.ios", listOf("FACE_RECOGNITION"), 5L)),
            ::firstPartyAppName,
        )
        @Suppress("UNCHECKED_CAST")
        val row = (result["notices"] as List<Map<String, Any?>>).single()
        assertEquals("featureSetup:app.tenshu.photos.ios:1", row["key"])
        assertEquals("tenshu.featureSetup.app.tenshu.photos.ios", row["notificationId"])
        assertEquals("Photos", row["app"])
    }

    @Test
    fun aCallerTheCatalogueDoesNotKnowIsNotNamed() {
        assertNull(firstPartyAppName("com.example.unknown"))
    }
}
