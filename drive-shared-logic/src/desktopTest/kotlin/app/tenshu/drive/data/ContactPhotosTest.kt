package app.tenshu.drive.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.tenshu.contact.Person
import org.tenshu.contact.PersonAvatar
import org.tenshu.contact.test.FakeInviteRelay
import org.tenshu.contact.test.createContactProxy
import org.tenshu.core.common.DefaultTenshuClient
import org.tenshu.core.common.TenshuClient
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.request.LocalRequestChain
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The Share screen's photo lookup (`drive-manage-access-ux.md` §10.4): a person's photo comes from the user's own
 * Contacts card, read locally, and anyone without one is left out so the screen draws their monogram.
 */
class ContactPhotosTest {

    private val photo = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)

    // ── the real read, through an in-process :contact-service ───────────────────

    @Test
    fun `the photo on a contact's card is read back for that person, and only the asked-for people`() = runTest {
        val proxy = stackProxy(this)
        seedPerson(proxy, "p-mira", "Mira Okonkwo")
        seedPerson(proxy, "p-sara", "Sara Lindqvist")
        seedPerson(proxy, "p-dad", "Dad")
        seedAvatar(proxy, "p-mira", photo)
        seedAvatar(proxy, "p-dad", byteArrayOf(9, 9))

        val result = TenshuContactsRepository(clientOf(proxy)).contactPhotos(setOf("p-mira", "p-sara"))

        val photos = assertIs<RepositoryResult.Success<Map<String, ByteArray>>>(result).value
        // Sara has no photo, and Dad has one but was not asked for: neither crosses. ⚠ Only the read's `oneOf` keeps Dad
        // out (nothing re-filters on this side), so this fails if the chain filter does.
        assertEquals(setOf("p-mira"), photos.keys)
        assertContentEquals(photo, photos.getValue("p-mira"))
    }

    @Test
    fun `nobody asked for is an empty answer, not a read of every photo`() = runTest {
        val proxy = stackProxy(this)
        seedPerson(proxy, "p-mira", "Mira Okonkwo")
        seedAvatar(proxy, "p-mira", photo)

        val result = TenshuContactsRepository(clientOf(proxy)).contactPhotos(emptySet())

        assertTrue(assertIs<RepositoryResult.Success<Map<String, ByteArray>>>(result).value.isEmpty())
    }

    // ── what is drawable ─────────────────────────────────────────────────────────

    @Test
    fun `an empty or over-cap image is left out, so the person gets a monogram`() {
        val rows = listOf(
            "p-ok" to photo,
            "p-empty" to ByteArray(0),
            "p-huge" to ByteArray(PersonAvatar.MAX_IMAGE_BYTES + 1),
            "p-cap" to ByteArray(PersonAvatar.MAX_IMAGE_BYTES),
            "p-other" to photo,
        )

        val photos = contactPhotosOf(rows)

        assertEquals(setOf("p-ok", "p-cap", "p-other"), photos.keys)
    }

    // ── one in-process proxy hosting :contact-service ───────────────────────────

    private fun stackProxy(scope: CoroutineScope): TestProxy =
        createContactProxy(relay = FakeInviteRelay(), identityPhrase = "drive photos test", coroutineScope = scope).proxy

    private fun clientOf(proxy: TestProxy): TenshuClient = DefaultTenshuClient(
        TenshuEnvironment(
            taskExecutor = proxy.localTaskExecutor,
            schemaRegistry = proxy.schemaRegistry,
            tContext = proxy.tContext,
            requestChainFactory = { ctx -> LocalRequestChain(proxy.localTaskExecutor, ctx) },
        ),
    )

    private fun seedPerson(proxy: TestProxy, personId: String, displayName: String) {
        proxy.executionContext.saveData(Person.create(context = proxy.tContext, personId = personId, displayName = displayName))
    }

    private fun seedAvatar(proxy: TestProxy, personId: String, bytes: ByteArray) {
        proxy.executionContext.saveData(PersonAvatar.create(context = proxy.tContext, personId = personId, imageData = bytes))
    }
}
