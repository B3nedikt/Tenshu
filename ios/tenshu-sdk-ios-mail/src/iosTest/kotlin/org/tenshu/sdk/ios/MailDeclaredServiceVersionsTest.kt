package org.tenshu.sdk.ios

import app.tenshu.control.data.BiometricUnlockDelegate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.file.proxy.ios.IosUploadSourceReader
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertSame

/**
 * ⚠⚠ Mail's half of the per-app guard (`docs/proposals/ios-per-app-frameworks.md` §6.2, D4): the
 * runtime in **Mail's own framework**, assembled the way mail-ios assembles it, declares exactly
 * [PinnedServiceVersions], the list every other app's guard checks too. Mail shares the App Group
 * store with every route-1 app: one service slot behind wipes it, a missing service loses that
 * service's rows at ingest.
 */
class MailDeclaredServiceVersionsTest {

    @BeforeTest
    fun redirectMain() = Dispatchers.setMain(Dispatchers.Default)

    @AfterTest
    fun restoreMain() {
        Dispatchers.resetMain()
        TestGraphs.stopAll()
    }

    @Test
    fun mailDeclaresThePinnedServiceVersions() {
        val replica = NSTemporaryDirectory() + "declared-service-versions-mail-" + Random.nextLong().toString(16)
        val koin = MailLocalRuntime.assemble(replica, InMemorySecureStorageDelegate()).koin
        assertDeclaresPinnedServiceVersions("Mail", koin)
        // D6: every runtime but Drive's binds the base reader, which has no PhotoKit in it.
        assertSame<IosUploadSourceReader>(IosFileUploadSource, koin.get())
        // §3.3: the Face ID realm unlock is Control's alone (P3).
        assertNull(koin.getOrNull<BiometricUnlockDelegate>(), "Mail's graph binds a BiometricUnlockDelegate")
    }
}
