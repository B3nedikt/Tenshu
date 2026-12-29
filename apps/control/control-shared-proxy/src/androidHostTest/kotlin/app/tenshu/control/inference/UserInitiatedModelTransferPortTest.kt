package app.tenshu.control.inference

import android.app.job.JobInfo
import android.app.job.JobScheduler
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.tenshu.core.common.proxy.InMemoryFileDatabase
import org.tenshu.inference.proxy.catalog.BackgroundModelDownloader
import org.tenshu.inference.proxy.catalog.ModelTransferAttempts
import org.tenshu.inference.proxy.catalog.ModelTransferRequest
import org.tenshu.inference.proxy.catalog.ModelTransferRunner
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Android 14's transport (`photos-feature-onboarding.md` §12.4): a user-initiated job per ref while
 * the OS allows one, the WorkManager job when it refuses, and one holder per ref across the two.
 *
 * ⚠ No job runs here: what is pinned is what was **asked of the schedulers**, which is where the
 * Wi-Fi rule is enforced. ⚠ The scheduler is the context's own, not the namespaced one: Robolectric
 * shadows no `forNamespace`, and WorkManager's test driver schedules nothing on it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UserInitiatedModelTransferPortTest {

    private lateinit var context: Context
    private lateinit var scheduler: JobScheduler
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
        scheduler = context.getSystemService(JobScheduler::class.java)
    }

    @After
    fun tearDown() = scope.cancel()

    private fun port(graceMs: Long = 0): UserInitiatedModelTransferPort {
        val work = WorkManagerModelTransferPort(context, attempts, runner, scope, partialGraceMs = graceMs)
        return UserInitiatedModelTransferPort(context, attempts, runner, work, scope, partialGraceMs = graceMs, scheduler = scheduler)
    }

    private fun jobOf(ref: String): JobInfo? = scheduler.getPendingJob(UserInitiatedModelTransferPort.jobId(ref))

    private fun workOf(ref: String): List<WorkInfo> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(ModelTransferWorker.uniqueName(ref)).get()

    private fun request(ref: String, cellular: Boolean) = ModelTransferRequest(ref, "https://models.example/a", allowsCellular = cellular)

    @Test
    fun aWifiOnlyDownloadIsAUserInitiatedJobOnAnUnmeteredNetworkAndAMobileDataOneOnAny() {
        val port = port()
        port.start(request(wifiRef, cellular = false))
        port.start(request(anyRef, cellular = true))

        val wifi = assertNotNull(jobOf(wifiRef))
        val any = assertNotNull(jobOf(anyRef))
        assertTrue(wifi.isUserInitiated && any.isUserInitiated)
        assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, @Suppress("DEPRECATION") wifi.networkType)
        assertEquals(JobInfo.NETWORK_TYPE_ANY, @Suppress("DEPRECATION") any.networkType)
        assertTrue(wifi.isPersisted, "a reboot keeps it, as it keeps WorkManager's")
        assertEquals(wifiRef, wifi.extras.getString(UserInitiatedModelTransferPort.KEY_REF))
        assertEquals(emptyList(), workOf(wifiRef), "no second holder")
    }

    @Test
    fun aRefIsNeverStartedTwiceAndIsListedUntilItIsCancelled() = runBlocking {
        val port = port()
        repeat(3) { port.start(request(wifiRef, cellular = false)) }

        assertEquals(1, scheduler.allPendingJobs.size)
        assertEquals(emptyList(), workOf(wifiRef))
        assertEquals(setOf(wifiRef), port.liveRefs())

        port.cancel(wifiRef)
        assertNull(jobOf(wifiRef))
        assertEquals(emptySet(), port.liveRefs())
    }

    /** ⚠⚠ The OS refuses a user-initiated job to an app the user cannot see: the download still runs. */
    @Test
    fun aRefusedJobGoesToWorkManagerWhichThenHoldsTheRefAlone() = runBlocking {
        // ⚠ Refused under an id of its own: the shadow never forgets a refusal, and the second
        // port below must be one the OS would accept.
        shadowOf(scheduler).failOnJob(REFUSED_ID)
        val port = UserInitiatedModelTransferPort(
            context, attempts, runner, WorkManagerModelTransferPort(context, attempts, runner, scope, partialGraceMs = 0), scope,
            partialGraceMs = 0, scheduler = scheduler, idOf = { REFUSED_ID },
        )
        port.start(request(wifiRef, cellular = false))

        assertEquals(emptyList(), scheduler.allPendingJobs)
        val work = workOf(wifiRef).single()
        assertEquals(NetworkType.UNMETERED, work.constraints.requiredNetworkType, "the Wi-Fi rule holds on the fallback too")
        assertEquals(setOf(wifiRef), port.liveRefs())

        // Back in front: the ref is held, so it is not started a second time as a job of the other kind.
        val again = port()
        again.start(request(wifiRef, cellular = false))
        assertNull(jobOf(wifiRef), "WorkManager holds it")
        assertEquals(1, workOf(wifiRef).size)

        again.cancel(wifiRef)
        assertEquals(WorkInfo.State.CANCELLED, workOf(wifiRef).single().state)
        assertEquals(emptySet(), again.liveRefs())
    }

    /** ⚠ Two refs whose ids meet: scheduling the second would replace the first's job and stop it. */
    @Test
    fun aRefWhoseIdIsAnotherRefsJobGoesToWorkManager() = runBlocking {
        val work = WorkManagerModelTransferPort(context, attempts, runner, scope, partialGraceMs = 0)
        val port = UserInitiatedModelTransferPort(context, attempts, runner, work, scope, partialGraceMs = 0, scheduler = scheduler, idOf = { 7 })
        port.start(request(wifiRef, cellular = false))
        port.start(request(anyRef, cellular = true))

        assertEquals(wifiRef, scheduler.getPendingJob(7)?.let(UserInitiatedModelTransferPort::refOf), "the job already there is untouched")
        assertEquals(NetworkType.CONNECTED, workOf(anyRef).single().constraints.requiredNetworkType)
        assertEquals(setOf(wifiRef, anyRef), port.liveRefs())

        // ⚠ A cancel of the one never cancels the other's job.
        port.cancel(anyRef)
        assertEquals(wifiRef, scheduler.getPendingJob(7)?.let(UserInitiatedModelTransferPort::refOf))
        assertEquals(setOf(wifiRef), port.liveRefs())
    }

    /** ⚠⚠ §6: the bytes are the artifact's, so a cancel leaves them to the other choice when it takes them up. */
    @Test
    fun aCancelLeavesThePartialToTheOtherChoiceInEitherTransportAndDropsItOtherwise() = runBlocking {
        val partial = ModelTransferRunner.partialPath(BackgroundModelDownloader.DEFAULT_DOWNLOADS_DIR, wifiRef)
        files.writeRawByteArray(partial, ByteArray(10))
        val port = port(graceMs = Long.MAX_VALUE)
        port.start(request(wifiRef, cellular = false))
        port.cancel(wifiRef)
        // The other choice, refused a job and taken up by WorkManager.
        shadowOf(scheduler).failOnJob(UserInitiatedModelTransferPort.jobId(anyRef))
        port.start(request(anyRef, cellular = true))
        port.dropPartialUnlessTakenUp(wifiRef)
        assertEquals(10L, files.fileSize(partial), "the other choice took it up")

        port.cancel(anyRef)
        port.dropPartialUnlessTakenUp(anyRef)
        assertEquals(null, files.fileSize(partial), "nobody took it up")
    }

    private companion object {
        const val REFUSED_ID = 41
    }
}
