package org.tenshu.systemtest

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.tenshu.core.Data
import org.tenshu.core.TByteArray
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.proxy.DataObserver
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.util.compare
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.time.HybridLogicalClock
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailBodyFormat
import org.tenshu.mail.MailFolder
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailLabelEntry
import org.tenshu.mail.MailLabelEntryValues
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageValues
import org.tenshu.mail.MailOrigin
import org.tenshu.mail.MailParty
import org.tenshu.mail.MailSecurity
import org.tenshu.mail.applyMailLabel
import org.tenshu.mail.client.mailService
import org.tenshu.mail.createMailLabel
import org.tenshu.mail.getMailAttachmentData
import org.tenshu.mail.moveMailMessage
import org.tenshu.mail.removeMailLabel
import org.tenshu.mail.saveMailDraft
import org.tenshu.mail.setMailMessageRead
import org.tenshu.mail.starMailMessage
import org.tenshu.mail.syncMail
import org.tenshu.mail.values
import org.tenshu.sync.approvePairingRequest
import org.tenshu.sync.client.syncService
import org.tenshu.sync.common.SyncBlockEmitterHolder
import org.tenshu.sync.common.SyncMetadata
import org.tenshu.sync.getPairingStatus
import org.tenshu.sync.getPendingPairingRequests
import org.tenshu.sync.initiatePairing
import org.tenshu.sync.proxy.WireIdResolver
import org.tenshu.sync.startPairing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * **One mail message changed on more than one device, through real sync**
 * (`docs/proposals/mail-private-email-service.md` §3.9).
 *
 * `MailMessageMergerTest` hands the merger two rows. This file is the other half: each device runs
 * the real mail operations against its own store, the blocks travel through the in-process relay,
 * and every peer applies them through `SyncProcessor`'s ingest. So it covers what the merger's own
 * test cannot: that ingest asks the merger at all (`MailMessage` declares
 * `ConflictStrategy.Merge`), and what ingest does with a block **before** the merger is reached.
 *
 * ## Stepped, so the arrival order is the test's
 *
 * The system is stepped (`TestSystem` KDoc): a device pushes and then pulls, only when the test
 * syncs it. "The later change reaches the relay first" is `sync(later)` before `sync(earlier)`.
 *
 * "Earlier" and "later" mean the same by the register stamps (the mail service's clock) and by the
 * blocks' HLCs, because every change is followed by [sealed] before the next device makes its own:
 * a save returns before its block exists, and the block takes its HLC when the emit consumer seals
 * it, so without the wait the first device's block could be stamped after the second's.
 *
 * ## Every device converges, whatever order the blocks reach the relay in
 *
 * A device pulls its own pushed block back (the echo is not filtered), and that block counts as
 * the last one it ingested for the row. So when the later change reaches the relay first, the
 * earlier one arrives at that device, and at any bystander that pulled the later block first, as
 * a block **older** than the last ingested one. Ingest merges it all the same, because
 * `MailMessageMerger` declares `mergesOlderStates`: its merge is the same whichever state is the
 * newer. The "pushed first" pairs below run each case in both orders and assert one outcome.
 *
 * ⚠⚠ The `…whenTheLater…IsPushedFirst` tests and the three-device "late" test are the ones that
 * fail if ingest goes back to dropping an older block, or the merger stops declaring it: the
 * device that pushed the later change is then left without the earlier one for good.
 *
 * No merged row is sent on. Each device reaches the same row from the same blocks by itself.
 *
 * Rows are read straight off each device's store by key.
 */
class MailMessageMergeSyncSystemTest {

    // ── two devices, different registers ────────────────────────────────────

    /**
     * ⚠⚠ The test that fails if `MailMessage` stops declaring `ConflictStrategy.Merge`: under last
     * writer wins the tablet's later block replaces the phone's row whole, and the tablet refuses
     * the phone's older one, so the mark-read is lost on both.
     */
    @Test
    fun aReadOnOneDeviceAndAnArchiveOnAnother_bothSurviveOnBoth_whenTheEarlierChangeIsPushedFirst() =
        devices("phone", "tablet") { (phone, tablet) ->
            aReadOnThePhoneThenAnArchiveOnTheTablet(phone, tablet)

            system.sync(phone, tablet)
            system.syncUntilQuiet()

            listOf(phone, tablet).forEach { device ->
                val row = messageOn(device)
                assertTrue(row.read, "[${device.deviceId}] the phone's mark-read survives")
                assertEquals(MailFolder.ARCHIVE, row.folder, "[${device.deviceId}] the tablet's archive survives")
            }
            assertEquals(messageOn(phone), messageOn(tablet), "both devices hold the same row")
        }

    /**
     * ⚠⚠ The tablet pushes the later change first and pulls its own block back, so the phone's
     * block reaches it older than the last one it ingested. It is merged in all the same.
     */
    @Test
    fun aReadOnOneDeviceAndAnArchiveOnAnother_bothSurviveOnBoth_whenTheLaterChangeIsPushedFirst() =
        devices("phone", "tablet") { (phone, tablet) ->
            aReadOnThePhoneThenAnArchiveOnTheTablet(phone, tablet)
            val markBeforeItsOwnPush = assertNotNull(lastIngested(tablet), "the tablet ingested the collected message")

            system.sync(tablet)
            // The mechanism, not just the outcome: nothing but the tablet's own block has reached
            // the relay since the mark was read, and the mark has moved.
            val markAfterItsOwnPush = assertNotNull(lastIngested(tablet))
            assertTrue(
                markAfterItsOwnPush.compare(markBeforeItsOwnPush) > 0,
                "the tablet's own block came back and counts as its last ingested one",
            )

            system.sync(phone, tablet)
            system.syncUntilQuiet()

            listOf(phone, tablet).forEach { device ->
                val row = messageOn(device)
                assertTrue(row.read, "[${device.deviceId}] the phone's mark-read survives")
                assertEquals(MailFolder.ARCHIVE, row.folder, "[${device.deviceId}] the tablet's archive survives")
            }
            assertEquals(messageOn(phone), messageOn(tablet), "both devices hold the same row")
            // Merging the older block did not move the tablet's mark back to it.
            assertEquals(
                0,
                assertNotNull(lastIngested(tablet)).compare(markAfterItsOwnPush),
                "the tablet's last-ingested mark is still its own later block",
            )
        }

    private suspend fun aReadOnThePhoneThenAnArchiveOnTheTablet(phone: TestClient, tablet: TestClient) {
        aReceivedMessageOnEveryDevice(collectedBy = phone)
        phone.mail.setMailMessageRead(listOf(MESSAGE), read = true).orFail("setMailMessageRead")
        sealed(phone)
        tablet.mail.moveMailMessage(MESSAGE, MailFolder.ARCHIVE).orFail("moveMailMessage")
    }

    // ── two devices, different registers: the message row and its labels ───
    //
    // Starred and labels are `MailLabelEntry` rows beside the message (§3.6 *Labels, starred and
    // user folders*), so each pair below is a change to the message row on one device and to a
    // membership row on the other, or to two membership rows. Each runs in both push orders and
    // checks the message row and every membership row it touched on both devices.

    /** The phone stars the message; the tablet, not yet synced, moves it to the archive. */
    @Test
    fun aStarOnOneDeviceAndAMoveOnAnother_bothSurviveOnBoth_inBothPushOrders() {
        for (laterFirst in listOf(false, true)) {
            devices("phone", "tablet") { (phone, tablet) ->
                aReceivedMessageOnEveryDevice(collectedBy = phone)
                phone.mail.starMailMessage(MESSAGE).orFail("starMailMessage")
                sealed(phone)
                tablet.mail.moveMailMessage(MESSAGE, MailFolder.ARCHIVE).orFail("moveMailMessage")
                sealed(tablet)

                syncInOrder(earlier = phone, later = tablet, laterFirst = laterFirst)

                val case = "laterFirst=$laterFirst"
                listOf(phone, tablet).forEach { device ->
                    assertTrue(entryOn(device, MailLabel.STARRED).applied, "[${device.deviceId}, $case] the phone's star survives")
                    assertEquals(MailFolder.ARCHIVE, messageOn(device).folder, "[${device.deviceId}, $case] the tablet's move survives")
                }
                assertBothAgree(phone, tablet, MailLabel.STARRED)
            }
        }
    }

    /** The phone marks the message read; the tablet, not yet synced, applies a user label to it. */
    @Test
    fun aReadOnOneDeviceAndALabelOnAnother_bothSurviveOnBoth_inBothPushOrders() {
        for (laterFirst in listOf(false, true)) {
            devices("phone", "tablet") { (phone, tablet) ->
                aLabelOnEveryDevice(WORK, by = phone)
                aReceivedMessageOnEveryDevice(collectedBy = phone)
                phone.mail.setMailMessageRead(listOf(MESSAGE), read = true).orFail("setMailMessageRead")
                sealed(phone)
                tablet.mail.applyMailLabel(MESSAGE, WORK).orFail("applyMailLabel")
                sealed(tablet)

                syncInOrder(earlier = phone, later = tablet, laterFirst = laterFirst)

                val case = "laterFirst=$laterFirst"
                listOf(phone, tablet).forEach { device ->
                    assertTrue(messageOn(device).read, "[${device.deviceId}, $case] the phone's mark-read survives")
                    val entry = entryOn(device, WORK)
                    assertTrue(entry.applied, "[${device.deviceId}, $case] the tablet's label survives")
                    assertTrue(entry.byUser, "[${device.deviceId}, $case] as the user's")
                }
                assertBothAgree(phone, tablet, WORK)
            }
        }
    }

    /**
     * Labelled Work everywhere. The phone takes Work off; the tablet, not yet synced, puts Home on.
     * Two membership rows, one per label, so neither change can overwrite the other.
     */
    @Test
    fun aLabelRemovedOnOneDeviceAndAnotherAddedOnAnother_bothSurviveOnBoth_inBothPushOrders() {
        for (laterFirst in listOf(false, true)) {
            devices("phone", "tablet") { (phone, tablet) ->
                aLabelOnEveryDevice(WORK, by = phone)
                aLabelOnEveryDevice(HOME, by = phone)
                aReceivedMessageOnEveryDevice(collectedBy = phone)
                phone.mail.applyMailLabel(MESSAGE, WORK).orFail("applyMailLabel (Work)")
                sealed(phone)
                system.syncUntil("every device holds Work on the message") {
                    system.clients.all { entryOrNull(it, WORK)?.applied == true }
                }
                system.syncUntilQuiet()
                aLaterMillisecond()

                phone.mail.removeMailLabel(MESSAGE, WORK).orFail("removeMailLabel (Work)")
                sealed(phone)
                tablet.mail.applyMailLabel(MESSAGE, HOME).orFail("applyMailLabel (Home)")
                sealed(tablet)

                syncInOrder(earlier = phone, later = tablet, laterFirst = laterFirst)

                val case = "laterFirst=$laterFirst"
                listOf(phone, tablet).forEach { device ->
                    val work = entryOn(device, WORK)
                    assertFalse(work.applied, "[${device.deviceId}, $case] the phone's removal of Work survives")
                    assertTrue(work.byUser, "[${device.deviceId}, $case] as the user's")
                    assertTrue(entryOn(device, HOME).applied, "[${device.deviceId}, $case] the tablet's Home survives")
                    // Neither label change wrote the message row.
                    assertEquals(MailFolder.INBOX, messageOn(device).folder, "[${device.deviceId}, $case] still in the inbox")
                }
                assertBothAgree(phone, tablet, WORK, HOME)
            }
        }
    }

    /** Pushes and pulls both devices, the later change's device first when [laterFirst], then until quiet. */
    private suspend fun syncInOrder(earlier: TestClient, later: TestClient, laterFirst: Boolean) {
        if (laterFirst) system.sync(later, earlier) else system.sync(earlier, later)
        system.syncUntilQuiet()
    }

    /** A user label [labelId], created on [by] and synced to every device, so each may apply it. */
    private suspend fun aLabelOnEveryDevice(labelId: String, by: TestClient) {
        by.mail.createMailLabel(labelId, MailLabel.Kind.LABEL, name = labelId.removePrefix("l-"), color = "")
            .orFail("createMailLabel ($labelId)")
        sealed(by)
        system.syncUntil("every device holds $labelId") {
            system.clients.all { it.sessionContext.database.getData(labelDataId(it, labelId)) != null }
        }
        system.syncUntilQuiet()
        aLaterMillisecond()
    }

    /** Both devices hold the same message row and the same membership row for each of [labelIds]. */
    private fun assertBothAgree(a: TestClient, b: TestClient, vararg labelIds: String) {
        assertEquals(messageOn(a), messageOn(b), "both devices hold the same message row")
        labelIds.forEach { labelId ->
            assertEquals(entryOn(a, labelId), entryOn(b, labelId), "both devices hold the same membership row for $labelId")
        }
    }

    // ── two devices, the same register ──────────────────────────────────────

    @Test
    fun twoMovesOfOneMessage_theLaterMoveWinsOnBoth_whenTheEarlierMoveIsPushedFirst() =
        devices("phone", "tablet") { (phone, tablet) ->
            anArchiveOnThePhoneThenATrashOnTheTablet(phone, tablet)
            system.sync(phone, tablet)
            system.syncUntilQuiet()
            assertTheLaterMoveWon(phone, tablet)
        }

    /** The earlier move reaches the tablet as an older block and is merged; it loses the merge, as it must. */
    @Test
    fun twoMovesOfOneMessage_theLaterMoveWinsOnBoth_whenTheLaterMoveIsPushedFirst() =
        devices("phone", "tablet") { (phone, tablet) ->
            anArchiveOnThePhoneThenATrashOnTheTablet(phone, tablet)
            system.sync(tablet, phone)
            system.syncUntilQuiet()
            assertTheLaterMoveWon(phone, tablet)
        }

    private suspend fun anArchiveOnThePhoneThenATrashOnTheTablet(phone: TestClient, tablet: TestClient) {
        aReceivedMessageOnEveryDevice(collectedBy = phone)
        phone.mail.moveMailMessage(MESSAGE, MailFolder.ARCHIVE).orFail("moveMailMessage (earlier)")
        sealed(phone)
        tablet.mail.moveMailMessage(MESSAGE, MailFolder.TRASH).orFail("moveMailMessage (later)")
    }

    private fun assertTheLaterMoveWon(earlier: TestClient, later: TestClient) {
        val laterStamp = messageOn(later).folderChangedAtEpochMs
        listOf(earlier, later).forEach { device ->
            val row = messageOn(device)
            assertEquals(MailFolder.TRASH, row.folder, "[${device.deviceId}] the later move is the one kept")
            assertEquals(laterStamp, row.folderChangedAtEpochMs, "[${device.deviceId}] with the later move's stamp")
        }
        assertEquals(messageOn(earlier), messageOn(later), "both devices hold the same row")
    }

    // ── a draft edited on two devices ───────────────────────────────────────

    @Test
    fun aDraftEditedOnTwoDevices_isTheLaterEditWholeOnBoth_whenTheEarlierEditIsPushedFirst() =
        devices("phone", "tablet") { (phone, tablet) ->
            anEditOnThePhoneThenAnEditOnTheTablet(phone, tablet)
            system.sync(phone, tablet)
            system.syncUntilQuiet()
            assertTheLaterEditWonWhole(phone, tablet)
        }

    @Test
    fun aDraftEditedOnTwoDevices_isTheLaterEditWholeOnBoth_whenTheLaterEditIsPushedFirst() =
        devices("phone", "tablet") { (phone, tablet) ->
            anEditOnThePhoneThenAnEditOnTheTablet(phone, tablet)
            system.sync(tablet, phone)
            system.syncUntilQuiet()
            assertTheLaterEditWonWhole(phone, tablet)
        }

    private suspend fun anEditOnThePhoneThenAnEditOnTheTablet(phone: TestClient, tablet: TestClient) {
        phone.mail.saveMailDraft(DRAFT, recipients = emptyList(), subject = "Lunch", body = "When?")
            .orFail("saveMailDraft (first)")
        system.syncUntil("every device holds the draft") { system.clients.all { rowOn(it, DRAFT) != null } }
        system.syncUntilQuiet()
        aLaterMillisecond()

        phone.mail.saveMailDraft(DRAFT, recipients = TO_ALICE, subject = EARLIER_SUBJECT, body = EARLIER_BODY)
            .orFail("saveMailDraft (earlier)")
        sealed(phone)
        tablet.mail.saveMailDraft(DRAFT, recipients = TO_BOB, subject = LATER_SUBJECT, body = LATER_BODY)
            .orFail("saveMailDraft (later)")
    }

    private fun assertTheLaterEditWonWhole(earlier: TestClient, later: TestClient) {
        listOf(earlier, later).forEach { device ->
            val row = assertNotNull(rowOn(device, DRAFT), "[${device.deviceId}] holds the draft")
            // The whole content, read together: a subject from one device with the body or the
            // recipients of the other is the failure this guards.
            assertEquals(
                Triple(LATER_SUBJECT, LATER_BODY, TO_BOB),
                Triple(row.subject, row.body, row.parties),
                "[${device.deviceId}] the later edit's subject, body and recipients, all three",
            )
            assertEquals(MailMessageValues.previewOf(LATER_BODY), row.preview, "[${device.deviceId}] and its preview")
        }
        assertEquals(rowOn(earlier, DRAFT), rowOn(later, DRAFT), "both devices hold the same row")
    }

    // ── a draft with an off-row body edited on two devices ─────────────────

    @Test
    fun aLongDraftBodyEditedOnTwoDevices_isTheLaterVersionWholeOnBoth_whenTheEarlierEditIsPushedFirst() =
        devices("phone", "tablet") { (phone, tablet) ->
            aLongBodyOnThePhoneThenOneOnTheTablet(phone, tablet)
            system.sync(phone, tablet)
            system.syncUntilQuiet()
            assertTheLaterLongBodyWonWhole(earlier = phone, later = tablet)
        }

    /**
     * ⚠⚠ The test that fails if `bodyFormat` or `contentId` ever merges apart from the row's body:
     * the phone would hold the tablet's content version with its own start of the body, or the
     * other way round, and then pull a body piece that is not the body it shows.
     */
    @Test
    fun aLongDraftBodyEditedOnTwoDevices_isTheLaterVersionWholeOnBoth_whenTheLaterEditIsPushedFirst() =
        devices("phone", "tablet") { (phone, tablet) ->
            aLongBodyOnThePhoneThenOneOnTheTablet(phone, tablet)
            system.sync(tablet, phone)
            system.syncUntilQuiet()
            assertTheLaterLongBodyWonWhole(earlier = phone, later = tablet)
        }

    private suspend fun aLongBodyOnThePhoneThenOneOnTheTablet(phone: TestClient, tablet: TestClient) {
        phone.mail.saveMailDraft(DRAFT, recipients = emptyList(), subject = "Notes", body = "Short.")
            .orFail("saveMailDraft (first)")
        system.syncUntil("every device holds the draft") { system.clients.all { rowOn(it, DRAFT) != null } }
        system.syncUntilQuiet()
        aLaterMillisecond()

        phone.mail.saveMailDraft(DRAFT, recipients = TO_ALICE, subject = EARLIER_SUBJECT, body = EARLIER_LONG_BODY)
            .orFail("saveMailDraft (earlier, long)")
        sealed(phone)
        tablet.mail.saveMailDraft(DRAFT, recipients = TO_BOB, subject = LATER_SUBJECT, body = LATER_LONG_BODY)
            .orFail("saveMailDraft (later, long)")
        sealed(tablet)
    }

    private suspend fun assertTheLaterLongBodyWonWhole(earlier: TestClient, later: TestClient) {
        val laterContentId = assertNotNull(rowOn(later, DRAFT)).contentId
        assertTrue(laterContentId.isNotEmpty(), "sanity: a long body is off-row content")
        listOf(earlier, later).forEach { device ->
            val row = assertNotNull(rowOn(device, DRAFT), "[${device.deviceId}] holds the draft")
            assertEquals(
                listOf(LATER_SUBJECT, MailBodyFormat.TEXT, laterContentId),
                listOf(row.subject, row.bodyFormat, row.contentId),
                "[${device.deviceId}] the later edit's subject, format and content version, together",
            )
            assertTrue(LATER_LONG_BODY.startsWith(row.body), "[${device.deviceId}] and the start of the later body")
            assertTrue(
                bodyPieceOn(device, laterContentId) != null,
                "[${device.deviceId}] holds the later version's body piece",
            )
        }
        assertEquals(rowOn(earlier, DRAFT), rowOn(later, DRAFT), "both devices hold the same row")

        // The later body exists only on the device that wrote it until that device publishes it.
        later.mail.syncMail().orFail("syncMail (publishes the body)")
        val bodyId = MailAttachment.bodyIdFor(laterContentId)
        var pulled: ByteArray? = null
        system.syncUntil("[${earlier.deviceId}] pulled the later body") {
            val result = earlier.mail.getMailAttachmentData(bodyId)
            pulled = ((result as? TResult.Success<*>)?.value as? TByteArray)?.get()
            pulled != null
        }
        assertEquals(LATER_LONG_BODY, pulled!!.decodeToString(), "the earlier device reads the later body whole")
    }

    private fun bodyPieceOn(client: TestClient, contentId: String): MailAttachment? =
        client.sessionContext.database.getData(
            DataId.StringDataId.create(
                context = client.sessionContext.context,
                type = MailAttachment.ID,
                keyValue = MailAttachment.bodyIdFor(contentId),
            )
        ) as? MailAttachment

    // ── one message collected by two devices ────────────────────────────────

    @Test
    fun aMessageCollectedByTwoDevices_keepsTheEarlierReceiptAndTheUsersState_whenTheFiledCopyIsPushedFirst() =
        devices("phone", "tablet") { (phone, tablet) ->
            collectedAndFiledOnThePhoneThenCollectedOnTheTablet(phone, tablet)

            system.sync(phone, tablet)
            system.syncUntilQuiet()

            listOf(phone, tablet).forEach { device ->
                val row = messageOn(device)
                assertEquals(FIRST_RECEIPT, row.receivedAtEpochMs, "[${device.deviceId}] received when the first device got it")
                assertEquals(MailFolder.ARCHIVE, row.folder, "[${device.deviceId}] still archived")
                assertTrue(row.read, "[${device.deviceId}] still read")
            }
            // One key, so one row per device by construction; what is asserted is that it is the same row.
            assertEquals(messageOn(phone), messageOn(tablet), "both devices hold the same row")
        }

    /**
     * ⚠⚠ The tablet's freshly collected copy is the later block and is pushed first. The phone's
     * filed copy reaches the tablet as an older block, and still files the message there.
     */
    @Test
    fun aMessageCollectedByTwoDevices_keepsTheEarlierReceiptAndTheUsersState_whenTheFreshCopyIsPushedFirst() =
        devices("phone", "tablet") { (phone, tablet) ->
            collectedAndFiledOnThePhoneThenCollectedOnTheTablet(phone, tablet)

            system.sync(tablet, phone)
            system.syncUntilQuiet()

            listOf(phone, tablet).forEach { device ->
                val row = messageOn(device)
                assertEquals(FIRST_RECEIPT, row.receivedAtEpochMs, "[${device.deviceId}] received when the first device got it")
                assertEquals(MailFolder.ARCHIVE, row.folder, "[${device.deviceId}] still archived")
                assertTrue(row.read, "[${device.deviceId}] still read")
            }
            assertEquals(messageOn(phone), messageOn(tablet), "both devices hold the same row")
        }

    /** The phone collects the message and the user reads and archives it there; then the tablet collects it too. */
    private suspend fun collectedAndFiledOnThePhoneThenCollectedOnTheTablet(phone: TestClient, tablet: TestClient) {
        collect(on = phone, receivedAtEpochMs = FIRST_RECEIPT)
        phone.mail.setMailMessageRead(listOf(MESSAGE), read = true).orFail("setMailMessageRead")
        phone.mail.moveMailMessage(MESSAGE, MailFolder.ARCHIVE).orFail("moveMailMessage")
        sealed(phone)
        // The tablet has synced nothing: its copy is the collected one, in the inbox, unread, with
        // a later receipt and a later block.
        collect(on = tablet, receivedAtEpochMs = SECOND_RECEIPT)
    }

    // ── three devices ───────────────────────────────────────────────────────

    @Test
    fun threeDevices_allHoldBothChanges_whenTheChangesReachTheRelayInTheOrderTheyWereMade() =
        devices("phone", "tablet", "laptop") { (phone, tablet, laptop) ->
            anArchiveOnThePhoneThenAReadOnTheTablet(phone, tablet)

            system.sync(phone, tablet, laptop)
            system.syncUntilQuiet()

            listOf(phone, tablet, laptop).forEach { device ->
                val row = messageOn(device)
                assertEquals(MailFolder.ARCHIVE, row.folder, "[${device.deviceId}] the phone's archive")
                assertTrue(row.read, "[${device.deviceId}] the tablet's mark-read")
            }
            assertEquals(setOf(messageOn(phone)), setOf(messageOn(tablet), messageOn(laptop)), "all three hold the same row")
        }

    /**
     * ⚠⚠ The phone archives first and pushes last. The laptop changed nothing: it pulled the
     * tablet's later block first, so the phone's archive is older than its last ingested block
     * when it comes, as it is for the tablet, which pulled its own block back. All three end with
     * both changes from the two blocks alone: no device writes the row again, and none sends its
     * merged row on.
     */
    @Test
    fun threeDevices_allHoldBothChanges_whenTheEarlierChangeReachesTheRelayLast() =
        devices("phone", "tablet", "laptop") { (phone, tablet, laptop) ->
            anArchiveOnThePhoneThenAReadOnTheTablet(phone, tablet)

            system.sync(tablet)
            system.sync(laptop)
            system.sync(phone)
            system.sync(laptop)
            system.syncUntilQuiet()

            listOf(phone, tablet, laptop).forEach { device ->
                val row = messageOn(device)
                assertEquals(MailFolder.ARCHIVE, row.folder, "[${device.deviceId}] the phone's archive")
                assertTrue(row.read, "[${device.deviceId}] the tablet's mark-read")
            }
            assertEquals(setOf(messageOn(phone)), setOf(messageOn(tablet), messageOn(laptop)), "all three hold the same row")
        }

    /**
     * The phone pushes its earlier archive after the tablet's later mark-read reached the relay,
     * then pulls both blocks: the tablet's is newer and is merged in, and its own comes back older
     * than that and holds nothing the merged row lacks. That echo must not be written again.
     */
    @Test
    fun aDevicesOwnOlderBlockComingBack_isNotWrittenToTheRowAgain() =
        devices("phone", "tablet") { (phone, tablet) ->
            anArchiveOnThePhoneThenAReadOnTheTablet(phone, tablet)
            system.sync(tablet)
            var ingestWrites = 0
            phone.sessionContext.proxy.observerRegistry.add(object : DataObserver {
                override fun onDataSaved(data: Data, origin: WriteOrigin) {
                    val isTheMessage = data is MailMessage || (data is Entity<*> && data.type.get() == MailMessage.ID)
                    if (isTheMessage && origin == WriteOrigin.SYNC_INGEST) ingestWrites++
                }
                override fun onDataDeleted(dataId: DataId, origin: WriteOrigin) = Unit
            })

            system.sync(phone)
            system.syncUntilQuiet()

            val row = messageOn(phone)
            assertTrue(row.read, "sanity: the tablet's block was merged in")
            assertEquals(MailFolder.ARCHIVE, row.folder, "sanity: the phone's archive is still there")
            assertEquals(1, ingestWrites, "the row was written for a block that added nothing")
        }

    private suspend fun anArchiveOnThePhoneThenAReadOnTheTablet(phone: TestClient, tablet: TestClient) {
        aReceivedMessageOnEveryDevice(collectedBy = phone)
        phone.mail.moveMailMessage(MESSAGE, MailFolder.ARCHIVE).orFail("moveMailMessage")
        sealed(phone)
        tablet.mail.setMailMessageRead(listOf(MESSAGE), read = true).orFail("setMailMessageRead")
    }

    // ── harness ─────────────────────────────────────────────────────────────

    private lateinit var system: TestSystem

    /** A stepped system of paired devices; the first is the realm's host. */
    private fun devices(vararg names: String, block: suspend (List<TestClient>) -> Unit) = runBlocking {
        val system = TestSystem.builder().stepped().build()
        try {
            this@MailMessageMergeSyncSystemTest.system = system
            val host = system.client(names.first(), TestClientRole.RealmHost)
            host.bootstrapAsHost(deviceName = names.first()).valueOrFail("bootstrapAsHost")
            val joiners = names.drop(1).map { name ->
                system.client(name, TestClientRole.JoiningDevice).also { join(host, it, name) }
            }
            block(listOf(host) + joiners)
        } finally {
            system.shutdown()
        }
    }

    /** The pairing handshake for one more device of a realm [host] already bootstrapped. */
    private suspend fun join(host: TestClient, joiner: TestClient, name: String) {
        host.tenshuClient.syncService.startPairing().valueOrFail("startPairing")
        val uri = PairingUri.parse(assertNotNull(host.syncManager.getPairingString(), "no pairing string on the host"))
        joiner.tenshuClient.syncService.initiatePairing(
            ownerId = uri.ownerId,
            pairingSecret = uri.secret,
            deviceName = name,
            otherDevicePublicKey = uri.hostPairingPublicKey,
        ).valueOrFail("initiatePairing")
        val request = host.tenshuClient.syncService.getPendingPairingRequests()
            .valueOrFail("getPendingPairingRequests")!!.toList().single()
        host.tenshuClient.syncService.approvePairingRequest(request.deviceId.get()).valueOrFail("approvePairingRequest")
        system.syncUntil("$name is paired", devices = listOf(host, joiner)) {
            val status = joiner.tenshuClient.syncService.getPairingStatus(
                pairingSecret = uri.secret,
                otherDevicePublicKey = uri.hostPairingPublicKey,
            )
            status is TResult.Success && status.value?.get() == true
        }
    }

    private val TestClient.mail get() = tenshuClient.mailService

    /**
     * What collecting [MESSAGE] from the mail server writes on [on]: the row as received, in the
     * inbox, unread, every state stamp at `0`. A system test has no mail server, so the row is
     * saved the way `MailExchange` saves it: an ordinary local write, which sync then carries.
     */
    private fun collect(on: TestClient, receivedAtEpochMs: Long) {
        on.sessionContext.saveData(
            MailMessage.create(
                on.sessionContext.context,
                MailMessageValues(
                    messageId = MESSAGE,
                    threadId = MESSAGE,
                    origin = MailOrigin.RECEIVED,
                    parties = listOf(MailParty(role = MailParty.Role.FROM, fingerprint = "c0ffee", displayName = "Carol")),
                    subject = "Hello",
                    preview = MailMessageValues.previewOf("Are you there?"),
                    body = "Are you there?",
                    sizeBytes = 19L,
                    security = MailSecurity.CONTACT_SEALED,
                    editedAtEpochMs = SENT,
                    sentAtEpochMs = SENT,
                    receivedAtEpochMs = receivedAtEpochMs,
                    folder = MailFolder.INBOX,
                ),
            ),
        )
    }

    /** The precondition of every "changed on two devices" case: all of them start from one synced row. */
    private suspend fun aReceivedMessageOnEveryDevice(collectedBy: TestClient) {
        collect(on = collectedBy, receivedAtEpochMs = FIRST_RECEIPT)
        system.syncUntil("every device holds the received message") { system.clients.all { rowOn(it, MESSAGE) != null } }
        system.syncUntilQuiet()
        aLaterMillisecond()
    }

    /**
     * Returns once every change [device] has made is sealed into an outbound block, and the wall
     * clock has moved on from the millisecond that happened in. Whatever any device does next is
     * then later by both orders the tests speak of: its register stamp is a later millisecond, and
     * its block's HLC is later than the HLC of every block [device] has sealed.
     */
    private suspend fun sealed(device: TestClient) {
        device.koinApp.koin.get<SyncBlockEmitterHolder>().emitter?.awaitEmitIdle()
        aLaterMillisecond()
    }

    /** Returns once the wall clock reads a later millisecond than it does now. */
    private suspend fun aLaterMillisecond() {
        val now = System.currentTimeMillis()
        while (System.currentTimeMillis() <= now) delay(1)
    }

    private fun messageId(client: TestClient, messageId: String): DataId =
        DataId.StringDataId.create(context = client.sessionContext.context, type = MailMessage.ID, keyValue = messageId)

    private fun rowOn(client: TestClient, messageId: String): MailMessageValues? =
        (client.sessionContext.database.getData(messageId(client, messageId)) as? MailMessage)?.values()

    private fun messageOn(client: TestClient): MailMessageValues =
        assertNotNull(rowOn(client, MESSAGE), "[${client.deviceId}] holds the message")

    private fun labelDataId(client: TestClient, labelId: String): DataId =
        DataId.StringDataId.create(context = client.sessionContext.context, type = MailLabel.ID, keyValue = labelId)

    private fun entryOrNull(client: TestClient, labelId: String): MailLabelEntryValues? = (
        client.sessionContext.database.getData(
            DataId.StringDataId.create(
                context = client.sessionContext.context,
                type = MailLabelEntry.ID,
                keyValue = MailLabelEntry.keyOf(MESSAGE, labelId),
            )
        ) as? MailLabelEntry
        )?.values()

    private fun entryOn(client: TestClient, labelId: String): MailLabelEntryValues =
        assertNotNull(entryOrNull(client, labelId), "[${client.deviceId}] holds the membership row for $labelId")

    /**
     * The HLC of the last block [client] ingested for [MESSAGE]: the mark `SyncProcessor` measures
     * "newer" against for a `ConflictStrategy.Merge` type.
     */
    private fun lastIngested(client: TestClient): HybridLogicalClock? {
        val sessionContext = client.sessionContext
        val wireId = WireIdResolver(client.syncManager).ofOrNull(messageId(client, MESSAGE)) ?: return null
        return (
            sessionContext.database.getData(
                DataId.StringDataId.create(context = sessionContext.context, type = SyncMetadata.ID, keyValue = wireId)
            ) as? SyncMetadata
            )?.hlc
    }

    private fun TResult<*>.orFail(what: String) {
        assertTrue(this is TResult.Success<*>, "$what failed: $this")
    }

    private companion object {
        const val MESSAGE = "received-1"
        const val DRAFT = "draft-1"
        const val WORK = "l-work"
        const val HOME = "l-home"

        const val SENT = 1_700_000_000_000L
        const val FIRST_RECEIPT = 1_700_000_100_000L
        const val SECOND_RECEIPT = 1_700_000_200_000L

        const val EARLIER_SUBJECT = "Lunch on Tuesday"
        const val EARLIER_BODY = "Tuesday at noon, the usual place."
        const val LATER_SUBJECT = "Lunch on Friday"
        const val LATER_BODY = "Friday at one, somewhere new."
        val EARLIER_LONG_BODY = "Tuesday. ".repeat(MailBodyFormat.INLINE_MAX_CHARS / 9 + 10)
        val LATER_LONG_BODY = "Friday! ".repeat(MailBodyFormat.INLINE_MAX_CHARS / 8 + 10)
        val TO_ALICE = listOf(MailParty(role = MailParty.Role.TO, fingerprint = "a11ce", displayName = "Alice"))
        val TO_BOB = listOf(MailParty(role = MailParty.Role.TO, fingerprint = "b0b", displayName = "Bob"))
    }
}
