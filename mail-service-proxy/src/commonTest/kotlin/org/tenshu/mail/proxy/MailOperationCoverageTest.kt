package org.tenshu.mail.proxy

import org.tenshu.mail.MailService
import org.tenshu.mail.client.mailServiceClientModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every operation the mail client module declares has a proxy implementation.
 *
 * ⚠ Nothing else catches a miss: it is not a compile error and does not fail at startup. It
 * surfaces at the first call as an opaque `error/internal`.
 */
class MailOperationCoverageTest {

    private val components = MailProxyComponents(nowEpochMs = { 0L })

    /** Read from the module, so a new operation is covered the moment it is registered. */
    private fun declaredOperationIds(): Set<String> =
        mailServiceClientModule.operations[MailService.ID]?.keys.orEmpty()

    @Test
    fun theClientModuleDeclaresEveryOperation() {
        // A guard on the guard: were this empty, the test below would pass vacuously.
        assertEquals(
            setOf(
                "tenshu/mail/service/saveMailDraft",
                "tenshu/mail/service/moveMailMessage",
                "tenshu/mail/service/setMailMessageRead",
                "tenshu/mail/service/deleteMailMessage",
                "tenshu/mail/service/sendMailMessage",
                "tenshu/mail/service/syncMail",
                "tenshu/mail/service/addMailAttachment",
                "tenshu/mail/service/removeMailAttachment",
                "tenshu/mail/service/getMailAttachmentData",
            ),
            declaredOperationIds(),
        )
    }

    @Test
    fun everyDeclaredOperationHasAProxyImplementation() {
        val missing = declaredOperationIds()
            .filter { mailServiceProxyImplementationFactory(it, components) == null }
        assertTrue(missing.isEmpty(), "no proxy implementation for: $missing")
    }

    @Test
    fun theFactoryDeclinesIdsItDoesNotOwn() {
        // `null` means "not mine, ask the next factory" in a host's `?:` chain.
        assertTrue(mailServiceProxyImplementationFactory("tenshu/sync/service/drainSync", components) == null)
        assertTrue(mailServiceProxyImplementationFactory("", components) == null)
    }
}
