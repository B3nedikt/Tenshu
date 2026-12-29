package app.tenshu.control.inference

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.inference.proxy.catalog.BackgroundModelDownloader
import org.tenshu.inference.proxy.catalog.ModelTransferAttempts
import org.tenshu.inference.proxy.catalog.ModelTransferRequest
import org.tenshu.inference.proxy.catalog.ModelTransferRunner
import kotlin.test.assertEquals

/**
 * OB-1's Android transport (`photos-feature-onboarding.md` §12.1): one WorkManager job per ref,
 * and the Wi-Fi rule as the job's network constraint.
 *
 * ⚠ No job runs here: the test driver meets no constraint, so what is pinned is what was
 * **asked of WorkManager**, which is where the rule is enforced.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WorkManagerModelTransferPortTest {

    private lateinit var context: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val files = InMemoryFileDatabase()
    private val runner = ModelTransferRunner(HttpClient(OkHttp), files)
    private val attempts = ModelTransferAttempts(runner, { null })

    private val wifiRef = "siglip.vision.0123456789abcdef.wifi"
    private val anyRef = "siglip.vision.0123456789abcdef.any"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
    }

    @After
    fun tearDown() = scope.cancel()

    private fun port(graceMs: Long = 0) = WorkManagerModelTransferPort(context, attempts, runner, scope, partialGraceMs = graceMs)

    private fun jobsOf(ref: String): List<WorkInfo> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(ModelTransferWorker.uniqueName(ref)).get()

    @Test
    fun aWifiOnlyDownloadWaitsForAnUnmeteredNetworkAndAMobileDataOneForAnyNetwork() {
        val port = port()
        port.start(ModelTransferRequest(wifiRef, "https://models.example/a", allowsCellular = false))
        port.start(ModelTransferRequest(anyRef, "https://models.example/a", allowsCellular = true))

        assertEquals(NetworkType.UNMETERED, jobsOf(wifiRef).single().constraints.requiredNetworkType)
        assertEquals(NetworkType.CONNECTED, jobsOf(anyRef).single().constraints.requiredNetworkType)
    }

    @Test
    fun aRefIsNeverStartedTwiceAndIsListedUntilItEnds() = runBlocking {
        val port = port()
        repeat(3) { port.start(ModelTransferRequest(wifiRef, "https://models.example/a", allowsCellular = false)) }

        assertEquals(1, jobsOf(wifiRef).size, "KEEP: one job per ref, however often it is started")
        assertEquals(setOf(wifiRef), port.liveRefs())

        port.cancel(wifiRef)
        assertEquals(WorkInfo.State.CANCELLED, jobsOf(wifiRef).single().state)
        assertEquals(emptySet(), port.liveRefs())
    }

    /** ⚠⚠ §6: the bytes are the artifact's, so a cancel leaves them to the other choice when it takes them up. */
    @Test
    fun aCancelLeavesThePartialToTheOtherChoiceAndDropsItOtherwise() = runBlocking {
        val partial = ModelTransferRunner.partialPath(BackgroundModelDownloader.DEFAULT_DOWNLOADS_DIR, wifiRef)
        files.writeRawByteArray(partial, ByteArray(10))
        // ⚠ A grace that never ends here: the test asks for the end of it itself.
        val port = port(graceMs = Long.MAX_VALUE)
        port.start(ModelTransferRequest(wifiRef, "https://models.example/a", allowsCellular = false))
        port.cancel(wifiRef)
        port.start(ModelTransferRequest(anyRef, "https://models.example/a", allowsCellular = true))
        port.dropPartialUnlessTakenUp(wifiRef)
        assertEquals(10L, files.fileSize(partial), "the other choice took it up")

        port.cancel(anyRef)
        port.dropPartialUnlessTakenUp(anyRef)
        assertEquals(null, files.fileSize(partial), "nobody took it up")
    }
}
