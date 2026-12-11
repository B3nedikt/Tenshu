package app.tenshu.mail.di

import kotlin.test.Test
import kotlin.test.assertEquals
import org.tenshu.contact.ContactService
import org.tenshu.core.common.assertClientGraphRegisters
import org.tenshu.mail.MailService
import org.tenshu.preference.PreferenceService
import org.tenshu.sync.SyncService

/**
 * Every service Mail reads or writes must be in the schema list it announces to Control: a
 * service missing from it resolves on no device and fails only at run time, as an app that
 * shows nothing.
 */
class MailClientGraphTest {

    private val reached = mapOf(
        "the mailbox and every mail operation" to MailService.ID,
        "the contacts mail is addressed to, and their names" to ContactService.ID,
        "the contacts whose remote images load without asking" to PreferenceService.ID,
        "the realm pull fence behind the update banner, and whether Control has a realm" to SyncService.ID,
    )

    @Test
    fun everyServiceTheAppReachesIsRegistered() =
        assertClientGraphRegisters("Mail", mailSchemaConfigs, reached)

    @Test
    fun theAnnouncedAppIdIsTheOneControlKnows() {
        // ⚠ Control's catalogue names the app by this id; a different one is refused at the socket.
        assertEquals("app.tenshu.mail", MAIL_APP_ID)
    }
}
