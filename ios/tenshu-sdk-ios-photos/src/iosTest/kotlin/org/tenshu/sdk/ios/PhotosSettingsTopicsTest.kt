package org.tenshu.sdk.ios

import org.tenshu.core.common.app.HandlerTable
import org.tenshu.core.common.app.SettingsTopic
import org.tenshu.core.common.app.SettingsTopicRoutes
import org.tenshu.inference.InferenceCapability
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A model topic arriving at Photos on iOS (`control-settings-topics.md` ST-4). */
class PhotosSettingsTopicsTest {

    private fun url(type: String, key: String) = probeOpenTargetUrl(SettingsTopicRoutes.PHOTOS_APP_ID, type, key)!!

    @Test
    fun aModelTopicOpensModelsOrItsFeature() {
        assertEquals(PhotosModelsTopic(null), photosModelsTopicFrom(url(SettingsTopic.TYPE, "models")))
        assertEquals(
            PhotosModelsTopic(InferenceCapability.SEMANTIC_IMAGE_SEARCH),
            photosModelsTopicFrom(url(SettingsTopic.TYPE, "models.capability/semanticImageSearch")),
        )
    }

    @Test
    fun anythingElseIsNotForPhotos() {
        assertNull(photosModelsTopicFrom(url(SettingsTopic.TYPE, "storage")))
        assertNull(photosModelsTopicFrom(url(SettingsTopic.TYPE, "maps.offline")))
        assertNull(photosModelsTopicFrom(url(SettingsTopic.TYPE, "models.capability/notACapability")))
        assertNull(photosModelsTopicFrom(url(SettingsTopic.TYPE, "recovery")))
        assertNull(photosModelsTopicFrom(url(HandlerTable.FILE_TYPE, "models")))
        assertNull(photosModelsTopicFrom("https://example.com/open?x=1"))
    }
}
