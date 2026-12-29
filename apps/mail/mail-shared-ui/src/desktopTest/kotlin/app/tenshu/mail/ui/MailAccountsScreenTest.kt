package app.tenshu.mail.ui

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.v2.runComposeUiTest
import app.tenshu.mail.data.MailRepository
import app.tenshu.mail.di.mailViewModelsModule
import app.tenshu.mail.model.AccountAnswer
import app.tenshu.mail.model.MailAccountInfo
import app.tenshu.mail.model.MailProvider
import app.tenshu.mail.model.MailDiscovery
import app.tenshu.mail.model.MailSendingSetup
import app.tenshu.ui.theme.TenshuTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.tenshu.mail.MailAccount
import org.tenshu.ui.test.NoMotion

/** The accounts dialog (`mail-private-email-service.md` §3.11), rendered over a fake repository. */
@OptIn(ExperimentalTestApi::class)
class MailAccountsScreenTest {

    private object NoFiles : MailFiles {
        override suspend fun pick(maxBytes: Long): PickedFile? = null
        override suspend fun save(suggestedName: String, bytes: ByteArray): Boolean = false
        override suspend fun pickImport(): app.tenshu.mail.data.MailImportSource? = null
    }

    private object NoImages : MailImages {
        override suspend fun load(source: String): androidx.compose.ui.graphics.ImageBitmap? = null
        override suspend fun decode(bytes: ByteArray): androidx.compose.ui.graphics.ImageBitmap? = null
    }

    /** Links the dialog opens: recorded, never handed to a real browser. */
    private val opened = mutableListOf<String>()

    private fun accountsTest(repository: FakeMailRepository, body: ComposeUiTest.() -> Unit) {
        startKoin {
            modules(
                module {
                    single<MailRepository> { repository }
                    single<MailFiles> { NoFiles }
                    single<MailImages> { NoImages }
                },
                mailViewModelsModule(),
            )
        }
        try {
            runComposeUiTest(effectContext = NoMotion) {
                val uris = object : androidx.compose.ui.platform.UriHandler {
                    override fun openUri(uri: String) { opened += uri }
                }
                setContent {
                    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalUriHandler provides uris) {
                        TenshuTheme { MailSurface { MailScreen() } }
                    }
                }
                waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("mail-accounts").fetchSemanticsNodes().isNotEmpty() }
                onNodeWithTag("mail-accounts").performClick()
                waitForIdle()
                body()
            }
        } finally {
            stopKoin()
        }
    }

    private fun ComposeUiTest.awaitTag(tag: String) = waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    private fun ComposeUiTest.pick(provider: MailProvider) {
        awaitTag("mail-provider-${provider.name}")
        onNodeWithTag("mail-provider-${provider.name}").performClick()
        awaitTag("mail-account-address")
    }

    @Test
    fun a_gmail_address_fills_in_the_server_and_adds_the_account() {
        val repository = FakeMailRepository()
        accountsTest(repository) {
            onNodeWithTag("mail-account-add").assertIsNotEnabled()
            pick(MailProvider.GOOGLE)
            // Gmail wants an app password: the guide says so before anything is typed, and opens Google's page.
            onNodeWithTag("mail-provider-guide-text").assertTextContains("app password", substring = true)
            onNodeWithTag("mail-provider-guide-open").performClick()
            assertEquals(listOf(MailProvider.GOOGLE.helpUrl), opened)
            onNodeWithTag("mail-account-address").performTextInput("ann@gmail.com")
            onNodeWithTag("mail-account-password").performTextInput("app-pass")
            onNodeWithTag("mail-account-server-toggle").assertTextContains("imap.gmail.com", substring = true)
            onNodeWithTag("mail-account-add").performClick()

            awaitTag("mail-account")
            val (setup, password) = repository.accountAdds.single()
            assertEquals("imap.gmail.com", setup.host)
            assertEquals(993, setup.port)
            assertEquals(MailAccount.Security.TLS, setup.security)
            assertEquals("ann@gmail.com", setup.username)
            assertEquals("app-pass", password)
            // And it sends through Gmail's SMTP, guessed from the same address.
            assertEquals(MailSendingSetup("smtp.gmail.com", 465, MailAccount.Security.TLS), setup.sending)
            onNodeWithTag("mail-account").assertTextContains("ann@gmail.com")
            waitUntil(timeoutMillis = 5_000) { repository.mirrors == 1 }
            // Added: back to the list, and the form, password first of all, is gone with what it held.
            awaitTag("mail-provider-GOOGLE")
            assertEquals(0, onAllNodesWithTag("mail-account-password").fetchSemanticsNodes().size)
            pick(MailProvider.OTHER)
            onNodeWithTag("mail-account-password").assertTextContains("", substring = false)
            onNodeWithTag("mail-account-address").assertTextContains("", substring = false)
        }
    }

    @Test
    fun a_refused_sign_in_keeps_the_form_and_says_why() {
        val repository = FakeMailRepository().apply { accountAnswer = AccountAnswer.AUTH_FAILED }
        accountsTest(repository) {
            pick(MailProvider.OTHER)
            onNodeWithTag("mail-account-address").performTextInput("ann@example.org")
            onNodeWithTag("mail-account-password").performTextInput("wrong")
            onNodeWithTag("mail-account-add").performClick()

            awaitTag("mail-account-outcome")
            onNodeWithTag("mail-account-outcome").assertTextContains("refused", substring = true)
            onNodeWithTag("mail-account-address").assertTextContains("ann@example.org")
            assertEquals("imap.example.org", repository.accountAdds.single().first.host)
            assertEquals(0, onAllNodesWithTag("mail-account").fetchSemanticsNodes().size)
            assertEquals(0, repository.mirrors)
        }
    }

    @Test
    fun the_server_can_be_changed_and_no_encryption_is_offered_only_for_this_computer() {
        val repository = FakeMailRepository()
        accountsTest(repository) {
            pick(MailProvider.OTHER)
            onNodeWithTag("mail-account-address").performTextInput("ann@example.org")
            onNodeWithTag("mail-account-password").performTextInput("pw")
            onNodeWithTag("mail-account-server-toggle").performClick()
            onNodeWithTag("mail-account-security-NONE").assertIsNotEnabled()

            onNodeWithTag("mail-account-host").performTextClearance()
            onNodeWithTag("mail-account-host").performTextInput("127.0.0.1")
            onNodeWithTag("mail-account-port").performTextClearance()
            onNodeWithTag("mail-account-port").performTextInput("1143")
            onNodeWithTag("mail-account-security-NONE").performClick()
            onNodeWithTag("mail-account-add").performClick()

            awaitTag("mail-account")
            val setup = repository.accountAdds.single().first
            assertEquals(listOf("127.0.0.1", "1143", MailAccount.Security.NONE), listOf(setup.host, setup.port.toString(), setup.security))
        }
    }

    @Test
    fun a_changed_address_still_moves_the_server_fields_the_user_did_not_touch() {
        val repository = FakeMailRepository()
        accountsTest(repository) {
            pick(MailProvider.OTHER)
            onNodeWithTag("mail-account-address").performTextInput("ann@example.org")
            onNodeWithTag("mail-account-password").performTextInput("pw")
            onNodeWithTag("mail-account-server-toggle").performClick()
            onNodeWithTag("mail-account-port").performTextClearance()
            onNodeWithTag("mail-account-port").performTextInput("143")
            onNodeWithTag("mail-account-security-STARTTLS").performClick()
            // A typo fixed after the server was changed.
            onNodeWithTag("mail-account-address").performTextClearance()
            onNodeWithTag("mail-account-address").performTextInput("anna@example.net")
            onNodeWithTag("mail-account-add").performClick()

            awaitTag("mail-account")
            val setup = repository.accountAdds.single().first
            assertEquals(
                listOf("anna@example.net", "imap.example.net", "143", MailAccount.Security.STARTTLS, "anna@example.net"),
                listOf(setup.address, setup.host, setup.port.toString(), setup.security, setup.username),
            )
        }
    }

    @Test
    fun an_outlook_address_is_refused_before_any_password_is_sent() {
        val repository = FakeMailRepository()
        accountsTest(repository) {
            pick(MailProvider.OTHER)
            onNodeWithTag("mail-account-address").performTextInput("ann@hotmail.com")
            onNodeWithTag("mail-account-password").performTextInput("real password")
            awaitTag("mail-account-microsoft")
            onNodeWithTag("mail-account-add").assertIsNotEnabled()
            assertEquals(0, repository.accountAdds.size)
        }
    }

    @Test
    fun microsofts_row_says_why_it_cannot_be_chosen_yet() {
        accountsTest(FakeMailRepository()) {
            awaitTag("mail-provider-MICROSOFT")
            onNodeWithTag("mail-provider-MICROSOFT").assertIsNotEnabled()
            onNodeWithTag("mail-provider-MICROSOFT").performClick()
            assertEquals(0, onAllNodesWithTag("mail-account-address").fetchSemanticsNodes().size)
        }
    }

    @Test
    fun a_refused_app_password_provider_says_it_takes_an_app_password() {
        val repository = FakeMailRepository().apply { accountAnswer = AccountAnswer.AUTH_FAILED }
        accountsTest(repository) {
            pick(MailProvider.YAHOO)
            onNodeWithTag("mail-provider-guide-text").assertTextContains("Yahoo", substring = true)
            onNodeWithTag("mail-account-address").performTextInput("ann@yahoo.com")
            onNodeWithTag("mail-account-password").performTextInput("my real password")
            onNodeWithTag("mail-account-add").performClick()

            awaitTag("mail-account-outcome")
            onNodeWithTag("mail-account-outcome").assertTextContains("Yahoo refused the password. It takes an app password", substring = true)
            assertEquals("imap.mail.yahoo.com", repository.accountAdds.single().first.host)
        }
    }

    @Test
    fun gmx_says_to_switch_on_imap_first_and_again_when_refused() {
        val repository = FakeMailRepository().apply { accountAnswer = AccountAnswer.AUTH_FAILED }
        accountsTest(repository) {
            pick(MailProvider.GMX)
            onNodeWithTag("mail-provider-guide-text").assertTextContains("IMAP", substring = true)
            onNodeWithTag("mail-account-address").performTextInput("ann@gmx.de")
            onNodeWithTag("mail-account-password").performTextInput("pw")
            onNodeWithTag("mail-account-add").performClick()

            awaitTag("mail-account-outcome")
            onNodeWithTag("mail-account-outcome").assertTextContains("Check that IMAP is switched on", substring = true)
        }
    }

    @Test
    fun going_back_forgets_what_was_typed_and_adds_nothing_from_the_list() {
        val repository = FakeMailRepository().apply { accountAnswer = AccountAnswer.AUTH_FAILED }
        accountsTest(repository) {
            pick(MailProvider.YAHOO)
            onNodeWithTag("mail-account-address").performTextInput("ann@yahoo.com")
            onNodeWithTag("mail-account-password").performTextInput("pw")
            onNodeWithTag("mail-account-add").performClick()
            awaitTag("mail-account-outcome")

            onNodeWithTag("mail-provider-back").performClick()
            awaitTag("mail-provider-GMX")
            onNodeWithTag("mail-account-add").assertIsNotEnabled()
            assertEquals(0, onAllNodesWithTag("mail-account-outcome").fetchSemanticsNodes().size, "Yahoo's refusal is not GMX's")
            pick(MailProvider.GMX)
            onNodeWithTag("mail-account-address").assertTextContains("", substring = false)
            onNodeWithTag("mail-account-password").assertTextContains("", substring = false)
            assertEquals(0, onAllNodesWithTag("mail-account-outcome").fetchSemanticsNodes().size)
            assertEquals(1, repository.accountAdds.size)
        }
    }

    @Test
    fun a_company_address_under_google_signs_in_at_google() {
        val repository = FakeMailRepository()
        accountsTest(repository) {
            pick(MailProvider.GOOGLE)
            onNodeWithTag("mail-account-address").performTextInput("ann@company.example")
            onNodeWithTag("mail-account-password").performTextInput("app-pass")
            onNodeWithTag("mail-account-add").performClick()
            awaitTag("mail-account")
            val setup = repository.accountAdds.single().first
            assertEquals(listOf("imap.gmail.com", "smtp.gmail.com"), listOf(setup.host, setup.sending?.host))
        }
    }

    @Test
    fun a_domain_with_its_own_settings_is_looked_up_and_used() {
        val repository = FakeMailRepository().apply {
            discoveries["family.example"] = MailDiscovery(
                domain = "family.example",
                incoming = MailSendingSetup("mail.family.example", 993, MailAccount.Security.TLS),
                sending = MailSendingSetup("mail.family.example", 587, MailAccount.Security.STARTTLS),
                localPartUser = true,
            )
        }
        accountsTest(repository) {
            pick(MailProvider.OTHER)
            onNodeWithTag("mail-account-address").performTextInput("ann@family.example")
            onNodeWithTag("mail-account-password").performTextInput("pw")
            awaitTag("mail-account-found")
            onNodeWithTag("mail-account-server-toggle").assertTextContains("mail.family.example", substring = true)
            onNodeWithTag("mail-account-add").performClick()
            awaitTag("mail-account")
            val setup = repository.accountAdds.single().first
            assertEquals(
                listOf("mail.family.example", "ann", "mail.family.example:587:${MailAccount.Security.STARTTLS}"),
                listOf(setup.host, setup.username, setup.sending?.let { "${it.host}:${it.port}:${it.security}" }),
            )
            // Asked once the typing stopped, not once per letter.
            assertEquals(listOf("ann@family.example"), repository.discoveryAsks)
        }
    }

    @Test
    fun a_company_domain_on_microsoft_365_is_refused_as_outlook_is() {
        val repository = FakeMailRepository().apply {
            discoveries["firm.example"] = MailDiscovery(domain = "firm.example", provider = MailProvider.MICROSOFT)
        }
        accountsTest(repository) {
            pick(MailProvider.OTHER)
            onNodeWithTag("mail-account-address").performTextInput("ann@firm.example")
            onNodeWithTag("mail-account-password").performTextInput("pw")
            awaitTag("mail-account-microsoft")
            onNodeWithTag("mail-account-add").assertIsNotEnabled()
        }
    }

    @Test
    fun a_built_in_domain_is_never_looked_up() {
        val repository = FakeMailRepository()
        accountsTest(repository) {
            pick(MailProvider.GOOGLE)
            onNodeWithTag("mail-account-address").performTextInput("ann@gmail.com")
            mainClock.advanceTimeBy(2_000)
            waitForIdle()
            assertEquals(emptyList(), repository.discoveryAsks)
        }
    }

    @Test
    fun the_address_decides_the_guide_over_the_row_picked() {
        accountsTest(FakeMailRepository()) {
            pick(MailProvider.OTHER)
            assertEquals(0, onAllNodesWithTag("mail-provider-guide").fetchSemanticsNodes().size)
            onNodeWithTag("mail-account-address").performTextInput("ann@icloud.com")
            awaitTag("mail-provider-guide")
            onNodeWithTag("mail-provider-guide-text").assertTextContains("app-specific password", substring = true)
            onNodeWithTag("mail-provider-back").performClick()
            awaitTag("mail-provider-OTHER")
        }
    }

    @Test
    fun an_account_that_cannot_send_sets_up_sending_without_its_password() {
        val repository = FakeMailRepository().apply {
            storedAccounts.value = listOf(MailAccountInfo("a0", "ann@posteo.de", "posteo.de", 993, MailAccount.Security.TLS, "ann@posteo.de"))
        }
        accountsTest(repository) {
            awaitTag("mail-account-set-up-sending")
            onNodeWithTag("mail-account-set-up-sending").performClick()
            awaitTag("mail-account-smtp-host")
            onNodeWithTag("mail-account-smtp-host").assertTextContains("posteo.de")
            onNodeWithTag("mail-account-smtp-port").assertTextContains("465")
            onNodeWithTag("mail-account-sending-set").performClick()

            waitUntil(timeoutMillis = 5_000) { repository.storedAccounts.value.single().sending != null }
            assertEquals(MailSendingSetup("posteo.de", 465, MailAccount.Security.TLS), repository.storedAccounts.value.single().sending)
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("mail-account-set-up-sending").fetchSemanticsNodes().isEmpty() }
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("mail-account-smtp-host").fetchSemanticsNodes().isEmpty() }
        }
    }

    @Test
    fun removing_asks_first() {
        val repository = FakeMailRepository().apply {
            storedAccounts.value = listOf(MailAccountInfo("a0", "ann@gmail.com", "imap.gmail.com", 993, MailAccount.Security.TLS, "ann@gmail.com"))
        }
        accountsTest(repository) {
            awaitTag("mail-account")
            onNodeWithTag("mail-account-remove").performClick()
            awaitTag("mail-account-remove-confirm")
            assertEquals(1, repository.storedAccounts.value.size, "nothing removed before the question is answered")
            onNodeWithTag("mail-account-remove-confirm").performClick()

            waitUntil(timeoutMillis = 5_000) { repository.storedAccounts.value.isEmpty() }
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag("mail-account").fetchSemanticsNodes().isEmpty() }
        }
    }
}
