package app.tenshu.control.bridge

import app.tenshu.control.notifications.FeatureSetupNotice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `photos-feature-onboarding.md` §25: what Linux posts, and that each press is said once. */
class FeatureSetupNoticeTextsTest {

    private fun notice(key: String, caller: String, at: Long) = FeatureSetupNotice(key, caller, listOf("FACE_CLUSTERING"), at)

    @Test
    fun eachPressIsSaidOnceAndAPressAfterItIsSaidAgain() {
        val texts = FeatureSetupNoticeTexts()
        val first = listOf(notice("k1", "app.tenshu.photos.ios", 1))
        val said = texts.fresh(first)
        assertEquals(listOf("Photos turned on features"), said.map { it.title })
        said.forEach(texts::said)
        assertTrue(texts.fresh(first).isEmpty())
        val again = texts.fresh(listOf(notice("k2", "app.tenshu.photos.ios", 2)))
        assertEquals(listOf("tenshu.featureSetup.app.tenshu.photos.ios"), again.map { it.notificationKey })
    }

    @Test
    fun aNoticeWhosePostFailedIsOfferedAgain() {
        val texts = FeatureSetupNoticeTexts()
        val first = listOf(notice("k1", "photos", 1))
        texts.fresh(first)
        assertEquals(1, texts.fresh(first).size)
    }

    @Test
    fun theLinuxCallerIdIsNamedFromTheCatalogue() {
        // Linux attests an app by its install directory (`LinuxInstallDir("photos")`).
        val said = FeatureSetupNoticeTexts().fresh(listOf(notice("k", "photos", 1))).single()
        assertEquals("Photos turned on features", said.title)
        assertEquals(FEATURE_SETUP_NOTICE_BODY, said.body)
    }

    @Test
    fun anUnknownCallerIsSaidGenerically() {
        val said = FeatureSetupNoticeTexts().fresh(listOf(notice("k", "unknown", 1))).single()
        assertEquals("An app turned on features", said.title)
    }

    @Test
    fun theNewestIsShownLast() {
        val said = FeatureSetupNoticeTexts { it }.fresh(listOf(notice("b", "B", 2), notice("a", "A", 1)))
        assertEquals(listOf("A turned on features", "B turned on features"), said.map { it.title })
    }
}
