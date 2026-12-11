package org.tenshu.sdk.ios

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.koin.core.qualifier.named
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.proxy.ClientRegistry
import org.tenshu.core.common.epc.RealmKeyMaterial
import org.tenshu.core.common.security.Ed25519Backend
import org.tenshu.identity.Entitlement
import org.tenshu.identity.EntitlementSignature
import org.tenshu.storage.proxy.EntitlementProducts
import org.tenshu.storage.proxy.EntitlementStorageProvider
import org.tenshu.sync.common.deviceIdForPublicKey
import org.tenshu.sync.common.SyncManager
import platform.Foundation.NSDate
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.timeIntervalSince1970
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ⚠⚠ `drive-shared-placements.md` §17.6: Control mints the entitlement in its own process, into the shared
 * replica, which trips no observer in an app's. With no account the app's personal push gate is shut, and it
 * opens only on the storage figures, so the app re-reads the entitlement at each foreground. Writing straight
 * to the database, below the observers, stands in for Control's process.
 */
class RouteOneEntitlementForegroundTest {

    @AfterTest
    fun stopTestGraphs() = TestGraphs.stopAll()

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun anEntitlementControlMintsWhileTheAppRuns_opensTheGateAtTheNextForeground() = runBlocking {
        val runtime = FirstPartyLocalRuntime(
            FirstPartyLocalRuntime.Config(clientId = APP, secureStorageService = "test.$APP"),
        )
        val a4Public = Random.nextBytes(32)
        val material = RealmKeyMaterial(
            sharedIdentityKey = Random.nextBytes(32),
            sharedVolumeKey = Random.nextBytes(32),
            deviceSigningBlob = (Base64.encode(a4Public) + "|" + Base64.encode(Random.nextBytes(32))).encodeToByteArray(),
            ownerId = OWNER,
            deviceId = deviceIdForPublicKey(a4Public),
            personalRealmOnRelay = false,
        )
        val koin = runtime.assembleBase(
            replicaDirectory = NSTemporaryDirectory() + "route-one-entitlement-foreground-" + Random.nextLong().toString(16),
            secureStorage = InMemorySecureStorageDelegate(),
            handedOffMaterial = material,
            relayBaseUrl = "http://127.0.0.1:1",
        ).koin
        val session = koin.get<ClientRegistry>().getSessionContext(koin.get<String>(named("platformPackageName")))
        val provider = koin.get<EntitlementStorageProvider>()
        assertFalse(koin.get<SyncManager>().joinedFundedRealm, "no account: the gate is the figures' alone")
        assertFalse(provider.observe().first().hasStorage, "no account yet")

        val now = (NSDate().timeIntervalSince1970 * 1000).toLong()
        val validFrom = now - 60_000L
        val validUntil = now + 86_400_000L
        val signature = koin.get<Ed25519Backend>().sign(
            EntitlementSignature.DEV_SEED,
            EntitlementSignature.message(OWNER, EntitlementSignature.DEV_PUBLISHER_ID, EntitlementProducts.FREE, validFrom, validUntil),
        )
        session.database.saveData(
            Entitlement.create(
                context = session.context,
                ownerId = OWNER,
                publisherId = EntitlementSignature.DEV_PUBLISHER_ID,
                productId = EntitlementProducts.FREE,
                validFrom = validFrom,
                validUntil = validUntil,
                publisherSignature = signature,
            ),
        )
        delay(1_500)
        assertFalse(provider.observe().first().hasStorage, "the precondition: nothing in this process saw Control's write")

        runtime.runCurrentGraphForegrounds()
        var open = false
        repeat(50) {
            if (!open) {
                open = provider.observe().first().hasStorage
                if (!open) delay(100)
            }
        }
        assertTrue(open, "the foreground re-reads the entitlement Control minted")
    }

    private companion object {
        const val APP = "app.tenshu.drive.ios"
        const val OWNER = "entitlement-foreground-owner"
    }
}
