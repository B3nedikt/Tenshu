package org.tenshu.core.common.app

import org.tenshu.core.common.createTestContext
import org.tenshu.core.entity.DataId
import org.tenshu.core.get
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The settings-topic allowlist (`control-settings-topics.md` ST-D2).
 *
 * ⚠⚠ **The list is pinned whole.** Adding a topic must change this test, because the review of that
 * line is the security review: a topic is a page any first-party app may send the user to.
 */
class SettingsTopicTest {

    private val context = createTestContext()

    @Test
    fun theAllowlistIsExactlyTheseTopics() {
        val accepted = listOf(
            "maps.offline" to SettingsTopic.OfflineMaps,
            "maps.offline/europe-italy" to SettingsTopic.OfflineMapsRegion("europe-italy"),
            "models" to SettingsTopic.Models,
            "models.capability/petRecognition" to SettingsTopic.ModelCapability("petRecognition"),
            "storage" to SettingsTopic.Storage,
        )
        accepted.forEach { (key, topic) ->
            assertEquals(topic, SettingsTopic.parse(key), key)
            assertEquals(key, topic.key)
        }
    }

    @Test
    fun pagesWhereLandingIsAnAttackAidAreNeverTopics() {
        // ⚠⚠ ST-D2's never-list. Spelled out so a future "while we're at it" addition fails here.
        listOf(
            "recovery", "recoveryPhrase", "pairing", "sync", "devices", "deviceRemoval", "forgetDevice",
            "accountDeletion", "keys", "reiKey", "security", "permissions", "apps", "settings",
        ).forEach { key -> assertNull(SettingsTopic.parse(key), key) }
    }

    @Test
    fun malformedArgumentsAreRefused() {
        listOf(
            "", "maps", "maps.offline/", "maps.offline/a/b", "maps.offline/has space",
            "models.capability/", "models.capability/${"x".repeat(65)}", "storage/extra",
            "models/petRecognition", "unknown/x", "MAPS.OFFLINE",
        ).forEach { key -> assertNull(SettingsTopic.parse(key), key) }
    }

    @Test
    fun aTopicSurvivesAsADataIdOfItsOwnType() {
        val id = SettingsTopic.ModelCapability("petRecognition").toDataId(context)

        assertEquals(SettingsTopic.TYPE, id.type.get())
        assertEquals(SettingsTopic.ModelCapability("petRecognition"), SettingsTopic.parse(id))
    }

    @Test
    fun aRowOfAnotherTypeIsNotATopicEvenWithATopicShapedKey() {
        val id = DataId.StringDataId.create(context = context, type = HandlerTable.FILE_TYPE, keyValue = "models")

        assertNull(SettingsTopic.parse(id))
    }

    @Test
    fun onIosModelTopicsGoToPhotosAndNothingElseIsRouted() {
        // ⚠⚠ ST-4: Photos owns Settings → Models under route 1; maps wait for ST-5, and storage keeps
        // the plain Control route because Control on iOS is not a registered app.
        val ios = SettingsTopicRoutes.IOS
        assertEquals(SettingsTopicRoutes.PHOTOS_APP_ID, ios.ownerOf(SettingsTopic.Models))
        assertEquals(SettingsTopicRoutes.PHOTOS_APP_ID, ios.ownerOf(SettingsTopic.ModelCapability("petRecognition")))
        assertNull(ios.ownerOf(SettingsTopic.OfflineMaps))
        assertNull(ios.ownerOf(SettingsTopic.OfflineMapsRegion("x")))
        assertNull(ios.ownerOf(SettingsTopic.Storage))
    }

    @Test
    fun aFailedOpenNamesItsKindAndAnOldControlIsNeverAMissingFeature() {
        assertNull(SettingsTopicFailure.of(OpenTargetResult.Delivered))
        assertNull(SettingsTopicFailure.of(OpenTargetResult.LaunchRequested))
        assertEquals(SettingsTopicFailure.UNREACHABLE, SettingsTopicFailure.of(OpenTargetResult.Unreachable))
        assertEquals(
            SettingsTopicFailure.OLD_CONTROL,
            SettingsTopicFailure.of(OpenTargetResult.Refused(org.tenshu.core.app.OpenTargetUnavailable.Reasons.NO_HANDLER, "")),
        )
        assertEquals(
            SettingsTopicFailure.NOT_IN_FRONT,
            SettingsTopicFailure.of(OpenTargetResult.Refused(org.tenshu.core.app.OpenTargetUnavailable.Reasons.NOT_PERMITTED, "")),
        )
        assertEquals(SettingsTopicFailure.OTHER, SettingsTopicFailure.of(OpenTargetResult.Refused("newer", "")))
    }
}
