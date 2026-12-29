package app.tenshu.control.di

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Source-text audit over every proxy that runs the mail service: **is each piece of its wiring
 * there** (`mail-private-email-service.md` §3.6, *Wired into Control*).
 *
 * ⚠⚠ Each of these compiles, links and passes every other test when it is missing, because the
 * mail service's own tests build their own proxy:
 *  - no **merger**: a message row is last-writer-wins, and a message the user archived on one
 *    device returns to the inbox when another device's copy syncs; a label row is last-writer-wins,
 *    and a label the user removed returns when another device applies it automatically;
 *  - no **init**: rows that arrive by sync are stored and never listed;
 *  - no **factory arm**: every mail operation fails at dispatch;
 *  - no **sync-cycle hook**: `SyncMail` exists and nothing calls it, so mail is only exchanged
 *    while a mail screen is open;
 *  - no shared **gate**: every bound app adds a concurrent `SyncMail`.
 *
 * Same shape as [MiaActionOfferWiringTest].
 */
class MailWiringTest {

    @Test
    fun `every proxy that runs mail registers its merger, its init and its factory`() {
        val violations = MODULES.flatMap { (platform, path) ->
            val text = sourceOf(platform, path)
            listOfNotNull(
                "register(MailMessageMerger())".takeIf { it !in text }?.let { "$platform: MailMessageMerger is not registered." },
                "register(MailLabelEntryMerger())".takeIf { it !in text }?.let { "$platform: MailLabelEntryMerger is not registered." },
                "register(MailLabelMerger())".takeIf { it !in text }?.let { "$platform: MailLabelMerger is not registered." },
                "initMailService { get<FileDatabase>() }".takeIf { it !in text }
                    ?.let { "$platform: initMailService is not called with the file store." },
                "mailServiceProxyImplementationFactory(operationType)".takeIf { it !in text }
                    ?.let { "$platform: no mailServiceProxyImplementationFactory arm in the factory chain." },
            )
        }
        assertTrue(violations.isEmpty(), "Mail is wired incompletely:\n" + violations.joinToString("\n"))
    }

    /**
     * ⚠ The three production proxies only. The system-test proxy has no mail server, and a host
     * with none must not install the hook at all.
     */
    @Test
    fun `every production proxy runs SyncMail from the sync cycle, and only with a mail server`() {
        val violations = MODULES.filter { it.first != "system-test" }.flatMap { (platform, path) ->
            val text = sourceOf(platform, path)
            listOfNotNull(
                "addSyncCycleHook { mailTick.onSyncCycle() }".takeIf { it !in text }
                    ?.let { "$platform: SyncMail is not on the sync cycle." },
                "if (get<String>(named(\"mailServerUrl\")).isNotBlank())".takeIf { it !in text }
                    ?.let { "$platform: the mail sync hook is not gated on a configured mail server." },
                // ⚠⚠ The hook is installed once per client session on a scheduler they all share:
                // without the runtime's one gate, each bound app adds a concurrent SyncMail.
                "single { MailSyncGate() }".takeIf { it !in text }
                    ?.let { "$platform: no runtime-wide MailSyncGate is bound." },
                "MailSyncTick(this, gate = get(),".takeIf { it !in text }
                    ?.let { "$platform: the mail tick does not share the runtime's gate." },
                "syncGate = get(),".takeIf { it !in text }
                    ?.let { "$platform: SyncMail is not single-flight (no syncGate in its components)." },
                // ⚠⚠ The registry takes a token that names the account, and no other server may see that token.
                "addressTokenProvider = { get<MailAddressTokenProvider>().token() },".takeIf { it !in text }
                    ?.let { "$platform: addresses are not registered with the registry's own token." },
                "get<MailAddressTokenProvider>()".takeIf { text.split(it).size != 2 }
                    ?.let { "$platform: the registry's token is used for something else as well." },
                "purpose = MailAccountKey.TOKEN_PURPOSE,".takeIf { text.split(it).size != 2 }
                    ?.let { "$platform: exactly one token names the account." },
                // The share plane, or attachments stay on the device that attached them.
                "shareReader = RestShareReader(".takeIf { it !in text }
                    ?.let { "$platform: mail has no share reader, so received attachments are never fetched." },
            )
        }
        assertTrue(violations.isEmpty(), "Mail's exchange is wired incompletely:\n" + violations.joinToString("\n"))
    }

    /**
     * Accounts at other providers (`mail-private-email-service.md` §3.11): desktop only, the one
     * platform with an `ImapConnector`. ⚠⚠ On a gate of its own, so a slow provider never holds up the
     * Tenshu exchange, and installed whether or not a mail server is configured.
     */
    @Test
    fun `the desktop proxy mirrors accounts at other providers on a gate of its own`() {
        val (platform, path) = MODULES.single { it.first == "desktop" }
        val text = sourceOf(platform, path)
        val violations = listOfNotNull(
            "connector = JvmImapConnector(),".takeIf { it !in text }?.let { "no IMAP connector in the mail components." },
            "secrets = get(),".takeIf { it !in text }?.let { "the account's login is not kept in the secret store." },
            "single(named(MAIL_ACCOUNT_GATE)) { MailSyncGate() }".takeIf { it !in text }
                ?.let { "the mirror has no runtime-wide gate of its own." },
            "gate = get(named(MAIL_ACCOUNT_GATE)),".takeIf { text.split(it).size != 3 }
                ?.let { "the tick and the components do not share the mirror's gate." },
            "addSyncCycleHook { accountTick.onSyncCycle() }".takeIf { it !in text }
                ?.let { "the mirror is not on the sync cycle." },
        )
        assertTrue(violations.isEmpty(), "Accounts are wired incompletely on $platform:\n" + violations.joinToString("\n"))
        // The account hook must not sit inside the mail-server gate.
        val gated = text.substringAfter("if (get<String>(named(\"mailServerUrl\")).isNotBlank()) {").substringBefore("}")
        assertTrue("accountTick" !in gated, "the account mirror runs only with a Tenshu mail server configured.")
    }

    private companion object {
        val MODULES = listOf(
            "Android" to "src/androidMain/kotlin/app/tenshu/control/di/PlatformProxyModule.kt",
            "desktop" to "src/desktopMain/kotlin/app/tenshu/control/di/PlatformProxyModule.kt",
            "iOS" to "src/iosMain/kotlin/app/tenshu/control/di/PlatformProxyModule.kt",
            "system-test" to "../../../tooling/system-test-utils/src/main/kotlin/org/tenshu/systemtest/di/SystemTestPlatformModule.kt",
        )

        /** The module's source with comments stripped, so a note that names a call cannot satisfy the scan. */
        fun sourceOf(platform: String, path: String): String {
            val module = File(path)
            // ⚠ Anti-vacuity: a scan that finds no file passes for the wrong reason.
            assertTrue(module.isFile, "the $platform proxy module moved; this test is no longer guarding.")
            return module.readText().lineSequence().joinToString("\n") { it.substringBefore("//") }
        }
    }
}
