package app.tenshu.mail

import app.tenshu.mail.data.TenshuMailRepository
import app.tenshu.mail.model.MailPreferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.DefaultTenshuClient
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.mail.test.environmentFor
import org.tenshu.preference.client.preferenceService
import org.tenshu.preference.client.preferenceServiceClientModule
import org.tenshu.preference.client.readOnce
import org.tenshu.preference.common.preferenceServiceCommonModule
import org.tenshu.preference.proxy.initPreferenceService
import org.tenshu.preference.proxy.preferenceServiceProxyImplementationFactory

/**
 * The contacts whose images load without asking, through the real preference service
 * (`MailPreferences.ImagesAlwaysFrom`). ⚠⚠ An unknown answer must read as nobody.
 */
class MailImagesAlwaysFromTest {

    private fun proxyWithPreferences(): TestProxy {
        val registry = createCoreTestRegistry().apply {
            registerConfig(preferenceServiceCommonModule)
            registerConfig(preferenceServiceClientModule)
        }
        return TestProxy(
            schemaRegistry = registry,
            implementationFactoryOverride = { id, _ -> preferenceServiceProxyImplementationFactory(id) },
        ).also { it.sessionContext.initPreferenceService() }
    }

    private fun repositoryOver(proxy: TestProxy) = TenshuMailRepository(DefaultTenshuClient(environmentFor(proxy)), newMessageId = { "m" })

    @Test
    fun theTrustedSendersAreStoredAsARealmSettingAndReadBack() = runTest {
        val proxy = proxyWithPreferences()
        val repository = repositoryOver(proxy)
        assertEquals(emptySet(), repository.imagesAlwaysFrom().first())

        assertTrue(repository.setImagesAlwaysFrom("fp-bob", always = true))
        assertTrue(repository.setImagesAlwaysFrom("fp-ana", always = true))
        assertEquals(setOf("fp-ana", "fp-bob"), repository.imagesAlwaysFrom().first { it.size == 2 })
        val client = DefaultTenshuClient(environmentFor(proxy))
        assertEquals(listOf("fp-ana", "fp-bob"), client.preferenceService.readOnce(MailPreferences.ImagesAlwaysFrom))

        assertTrue(repository.setImagesAlwaysFrom("fp-ana", always = false))
        assertEquals(setOf("fp-bob"), repository.imagesAlwaysFrom().first { it == setOf("fp-bob") })
    }

    /**
     * ⚠⚠ A change is made to the list as stored, so a second repository that never read the list
     * (another device, a screen opened before the read arrived) keeps everyone already on it.
     */
    @Test
    fun aChangeFromARepositoryThatNeverReadTheListKeepsEveryoneOnIt() = runTest {
        val proxy = proxyWithPreferences()
        assertTrue(repositoryOver(proxy).setImagesAlwaysFrom("fp-ana", always = true))
        assertTrue(repositoryOver(proxy).setImagesAlwaysFrom("fp-bob", always = true))
        val client = DefaultTenshuClient(environmentFor(proxy))
        assertEquals(listOf("fp-ana", "fp-bob"), client.preferenceService.readOnce(MailPreferences.ImagesAlwaysFrom))
    }

    /** ⚠⚠ A Control that does not serve preferences reads as nobody trusted, and a change says it failed. */
    @Test
    fun withoutThePreferenceServiceNobodyIsTrusted() = runTest {
        val proxy = TestProxy(schemaRegistry = createCoreTestRegistry())
        val repository = repositoryOver(proxy)
        val answers = repository.imagesAlwaysFrom().take(1).toList()
        assertEquals(listOf(emptySet()), answers)
        assertEquals(false, repository.setImagesAlwaysFrom("fp-ana", always = true))
        assertTrue(repository.imagesAlwaysFrom().first().isEmpty())
    }
}
