package app.tenshu.drive.backup

import app.tenshu.ingest.DeviceIdentity
import app.tenshu.ingest.IngestPreferences
import app.tenshu.ingest.backup.BackupCursors
import app.tenshu.ingest.backup.GALLERY_SOURCE_ID
import app.tenshu.ingest.backup.TenshuBackupPreferences
import app.tenshu.ingest.backup.VideoWatermarks
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Service
import org.tenshu.core.common.DefaultTenshuClient
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.LocalTaskExecutor
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.preference.client.preferenceService
import org.tenshu.preference.client.setForDevice
import org.tenshu.preference.test.createPreferenceProxy
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The rows behind the video watermarks, through the **real** preference store
 * (`VideoWatermarks`, `drive-synced-folders.md` open-Q4).
 *
 * ⚠⚠ Against the store and not a fake on purpose: the store answers an absent row with the
 * preference's default and says "could not read" only when the read failed. A fake that models
 * an absent row as `null` passes a check the device then fails.
 */
class VideoWatermarkRowsTest {

    private val device = "dev1"

    private fun clientOver(proxy: TestProxy): TenshuClient {
        val executor = LocalTaskExecutor(proxy.sessionContext)
        return DefaultTenshuClient(
            TenshuEnvironment(
                taskExecutor = executor,
                schemaRegistry = proxy.schemaRegistry,
                requestChainFactory = { ctx -> LocalRequestChain(executor, ctx) },
                tContext = proxy.tContext,
            ),
        )
    }

    @Test
    fun videosAreOff_untilTheUserTurnsThemOn() = runTest {
        val prefs = TenshuBackupPreferences(clientOver(createPreferenceProxy(backgroundScope)), DeviceIdentity { device })

        assertEquals(false, prefs.readVideos(), "nothing turns videos on but the switch")
        prefs.setEnabled(true)
        assertEquals(false, prefs.readVideos(), "turning backup on decides nothing about videos")
    }

    @Test
    fun turningVideosOn_givesThemWatermarksOfTheirOwn() = runTest {
        val prefs = TenshuBackupPreferences(clientOver(createPreferenceProxy(backgroundScope)), DeviceIdentity { device })

        prefs.setVideos(true)

        assertEquals(true, prefs.readVideos())
        assertEquals(VideoWatermarks.OWN, prefs.videoWatermarks())
    }

    @Test
    fun aDeviceWhoseVideosWereAlreadyOn_sharesThePhotosWatermark_untilADrainSettlesIt() = runTest {
        val client = clientOver(createPreferenceProxy(backgroundScope))
        // As a build from before the two watermarks left it: the switch on, no mark.
        client.preferenceService.setForDevice(IngestPreferences.BackupVideos, true, device)
        val prefs = TenshuBackupPreferences(client, DeviceIdentity { device })

        assertEquals(VideoWatermarks.SHARED_WITH_PHOTOS, prefs.videoWatermarks())
        // The screen writing the value it already shows is not the user turning videos on.
        prefs.setVideos(true)
        assertEquals(VideoWatermarks.SHARED_WITH_PHOTOS, prefs.videoWatermarks())

        prefs.setVideoWatermarksOwn()
        assertEquals(VideoWatermarks.OWN, prefs.videoWatermarks())
    }

    /**
     * ⚠⚠ The switch on with no mark is what a device looks like whose videos were on all along,
     * and a drain then takes the photos' watermark for the videos': the older ones are never
     * offered. A write made while the device's identity is still resolving must not leave that.
     */
    @Test
    fun aTurnOnWhileTheIdentityIsStillResolving_neverStoresTheSwitchWithoutTheMark() = runTest {
        for (unresolvedReads in 0..4) {
            val client = clientOver(createPreferenceProxy(backgroundScope))
            var reads = 0
            val resolving = TenshuBackupPreferences(client, DeviceIdentity { if (reads++ < unresolvedReads) null else device })

            resolving.setVideos(true)

            val settled = TenshuBackupPreferences(client, DeviceIdentity { device })
            if (settled.readVideos()) {
                assertEquals(VideoWatermarks.OWN, settled.videoWatermarks(), "after $unresolvedReads unresolved reads")
            }
        }
    }

    /** ⚠ An iPhone build from before the size limit reads the other row, with no ceiling. */
    @Test
    fun theIphoneSwitch_isARowOfItsOwn_thatAnOlderBuildDoesNotRead() = runTest {
        val client = clientOver(createPreferenceProxy(backgroundScope))
        val iphone = TenshuBackupPreferences(
            client, DeviceIdentity { device }, videosPreference = IngestPreferences.BackupVideosSizeLimited,
        )

        iphone.setVideos(true)

        assertEquals(true, iphone.readVideos())
        assertEquals(VideoWatermarks.OWN, iphone.videoWatermarks())
        assertEquals(false, TenshuBackupPreferences(client, DeviceIdentity { device }).readVideos(), "the row older builds read")
    }

    @Test
    fun theTwoWatermarksOfABucket_areStoredApart() = runTest {
        val prefs = TenshuBackupPreferences(clientOver(createPreferenceProxy(backgroundScope)), DeviceIdentity { device })
        val videos = BackupCursors.videoSource(GALLERY_SOURCE_ID)

        prefs.setCursor(GALLERY_SOURCE_ID, "cam", "9")
        prefs.setCursor(videos, "cam", "4")

        assertEquals(mapOf("cam" to "9"), prefs.readCursors(GALLERY_SOURCE_ID))
        assertEquals(mapOf("cam" to "4"), prefs.readCursors(videos))

        prefs.clearCursor(videos, "cam")
        assertEquals(mapOf("cam" to "9"), prefs.readCursors(GALLERY_SOURCE_ID), "clearing one leaves the other")
        assertEquals(emptyMap(), prefs.readCursors(videos))
    }

    /** A client whose services cannot be reached, as with no Control bound. */
    private class UnreachableControl : TenshuClient {
        override val environment: TenshuEnvironment
            get() = error("No schema registered for service id: tenshu/preference/service")
        override val proxyConnected: StateFlow<Boolean> = MutableStateFlow(false)
        override fun <T : Service> getService(id: String): T = error("No schema registered for service id: $id")
        override fun init() = Unit
        override fun destroy() = Unit
    }

    @Test
    fun aMarkThatCannotBeRead_isUnreadable_notAnAnswer() = runTest {
        assertEquals(
            VideoWatermarks.UNREADABLE,
            TenshuBackupPreferences(UnreachableControl(), DeviceIdentity { device }).videoWatermarks(),
        )
        assertEquals(
            VideoWatermarks.UNREADABLE,
            TenshuBackupPreferences(UnreachableControl(), DeviceIdentity { null }).videoWatermarks(),
            "no device identity yet",
        )
    }
}
