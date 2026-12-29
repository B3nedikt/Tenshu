package app.tenshu.mail

import app.tenshu.error.ErrorCopyKey
import app.tenshu.mail.data.MailSyncSummary
import app.tenshu.mail.ui.ComposeDone
import app.tenshu.mail.ui.MailAction
import app.tenshu.mail.ui.MailProblem
import app.tenshu.mail.ui.MailProblemCopy
import app.tenshu.mail.ui.MailSyncCopy
import app.tenshu.mail.ui.because
import app.tenshu.mail.ui.saysHeld
import app.tenshu.mail.ui.sentence
import org.tenshu.core.InvalidParameter
import org.tenshu.mail.MailSyncResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Which sentence a value earns, for both shells (`MailCopy.kt`). */
class MailCopyTest {

    @Test
    fun theTwoRefusalsAUserCanActOnHaveTheirOwnSentenceAndNoCatalogueEntry() {
        val notReady = MailProblem.Failed(MailAction.SEND, ErrorCopyKey("error_invalid_parameter"), InvalidParameter.Reasons.NOT_READY)
        assertEquals(MailProblemCopy.NOT_READY, notReady.sentence)
        assertNull(notReady.because)
        val tooLarge = MailProblem.Failed(MailAction.ATTACH, null, InvalidParameter.Reasons.OUT_OF_RANGE)
        assertEquals(MailProblemCopy.ATTACH_TOO_LARGE, tooLarge.sentence)
    }

    @Test
    fun aTypedErrorSaysWhyButARefusedParameterOrAnUnexpectedOneDoesNot() {
        assertEquals(ErrorCopyKey.CONTROL_NOT_RUNNING, MailProblem.Failed(MailAction.MOVE, ErrorCopyKey.CONTROL_NOT_RUNNING).because)
        assertNull(MailProblem.Failed(MailAction.MOVE, ErrorCopyKey.UNEXPECTED).because)
        assertNull(MailProblem.Failed(MailAction.MOVE, ErrorCopyKey.CONTROL_NOT_RUNNING, "too-long").because)
        assertEquals(MailProblemCopy.MOVE, MailProblem.Failed(MailAction.MOVE).sentence)
    }

    @Test
    fun anUnaskedCloseNamesWhy() {
        assertEquals(MailProblemCopy.DRAFT_NOT_HERE, MailProblem.DraftNotOpened(ComposeDone.BODY_NOT_HERE).sentence)
        assertEquals(MailProblemCopy.DRAFT_FORMATTED, MailProblem.DraftNotOpened(ComposeDone.FORMATTED).sentence)
        assertEquals(MailProblemCopy.DRAFT_MISSING, MailProblem.DraftNotOpened(ComposeDone.MISSING).sentence)
        assertEquals(MailProblemCopy.READ_FILE, MailProblem.FileFailed(MailAction.ATTACH).sentence)
        assertEquals(MailProblemCopy.WRITE_FILE, MailProblem.FileFailed(MailAction.OPEN_ATTACHMENT).sentence)
    }

    @Test
    fun aLockedControlExplainsEverythingAfterIt() {
        val locked = summary(send = MailSyncResult.Outcome.LOCKED, collect = MailSyncResult.Outcome.OFFLINE, failed = 2, held = 1)
        assertEquals(MailSyncCopy.LOCKED, locked.sentence)
        assertFalse(locked.saysHeld)
    }

    @Test
    fun aGivenUpCopyComesBeforeNotSignedInAndHeldMailIsSaidAfter() {
        val run = summary(send = MailSyncResult.Outcome.NOT_SIGNED_IN, failed = 1, held = 3)
        assertEquals(MailSyncCopy.SOME_FAILED, run.sentence)
        assertTrue(run.saysHeld)
        assertEquals(MailSyncCopy.WAITING, summary(pending = 1).sentence)
        assertEquals(MailSyncCopy.DONE, summary().sentence)
    }

    private fun summary(
        send: String = MailSyncResult.Outcome.COMPLETE,
        collect: String = MailSyncResult.Outcome.COMPLETE,
        failed: Int = 0,
        pending: Int = 0,
        held: Int = 0,
    ) = MailSyncSummary(received = 0, delivered = 0, failed = failed, pending = pending, sendOutcome = send, collectOutcome = collect, held = held)
}
