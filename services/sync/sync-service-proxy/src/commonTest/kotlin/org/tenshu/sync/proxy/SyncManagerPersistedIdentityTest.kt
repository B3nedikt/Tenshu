package org.tenshu.sync.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.security.BootstrapSyncCryptoManager
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [SyncManagerImpl.loadPersistedIdentity] (`ios-standalone-first-launch.md` §9.9): an identity written
 * to a shared custody after a manager was built over it is loaded when asked, as at construction. iOS
 * Control relies on it when a Tenshu app set the phone up while Control sat on Welcome.
 */
class SyncManagerPersistedIdentityTest {

    private val testProxy = TestProxy(schemaRegistry = createCoreTestRegistry()).also {
        it.schemaRegistry.registerConfig(syncServiceCommonModule)
    }

    private fun syncManager(custody: InMemorySecureStorageDelegate) = SyncManagerImpl(
        cryptoManager = BootstrapSyncCryptoManager(),
        storageDelegate = custody,
        context = testProxy.tContext,
    )

    @Test
    fun anIdentityAnotherManagerWroteAfterThisOneWasBuiltIsLoadedWhenAsked() = runTest {
        val custody = InMemorySecureStorageDelegate()
        val control = syncManager(custody)
        assertFalse(control.isEnabled(), "built over an empty custody")

        val app = syncManager(custody)
        app.initialize("test recovery phrase placeholder words here")

        control.loadPersistedIdentity()?.join()
        assertTrue(control.isEnabled(), "the app's identity, loaded")
        assertEquals(app.currentOwnerId, control.currentOwnerId, "the same realm, not a second one")
        assertNull(control.loadPersistedIdentity(), "nothing more to do once loaded")
    }

    @Test
    fun aContainedLoadOfAPhraseItCannotDeriveLeavesTheManagerDisabled() = runTest {
        // A phrase `initialize` refuses (here: every phrase). Contained, the refusal is the caller's
        // to see as "still disabled", never an exception escaping the load's scope.
        val refusing = object : org.tenshu.core.security.SyncCryptoManager by BootstrapSyncCryptoManager() {
            override fun deriveKeys(recoveryPhrase: String): org.tenshu.core.security.SyncCryptoManager.DerivedKeys =
                throw IllegalArgumentException("made-up refusal")
        }
        // Built over an empty custody, as Control on Welcome is, so its own construction loads nothing.
        val emptyAtFirst = InMemorySecureStorageDelegate()
        val control = SyncManagerImpl(cryptoManager = refusing, storageDelegate = emptyAtFirst, context = testProxy.tContext)
        emptyAtFirst.storeSecret(SyncManagerImpl.Keys.RECOVERY_PHRASE, "a phrase this build refuses")
        emptyAtFirst.storeSecret(SyncManagerImpl.Keys.OWNER_ID, "made-up-owner")

        val load = control.loadPersistedIdentity(contained = true)
        load?.join()
        assertTrue(load != null && !load.isCancelled, "the load ran to its end")
        assertFalse(control.isEnabled(), "an identity Control cannot load: still disabled, for RG-1's gate")
    }

        @Test
    fun aSealedCustodyLoadsNothing() = runTest {
        val custody = InMemorySecureStorageDelegate()
        val control = syncManager(custody)
        syncManager(custody).initialize("test recovery phrase placeholder words here")
        custody.storeSecret(SyncManagerImpl.Keys.UNLOCK_WRAPPER, "made-up-wrapper")

        assertNull(control.loadPersistedIdentity())
        assertFalse(control.isEnabled(), "a wrapped realm is unlocked, never loaded from the phrase")
    }
}
