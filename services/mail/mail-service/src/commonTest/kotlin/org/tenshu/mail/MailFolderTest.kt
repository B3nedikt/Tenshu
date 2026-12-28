package org.tenshu.mail

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The placement rules the move operation refuses with and the merger repairs with. */
class MailFolderTest {

    private val received = MailOrigin.RECEIVED to 500L
    private val sent = MailOrigin.OWN to 500L
    private val draft = MailOrigin.OWN to 0L

    private fun allowed(kind: Pair<String, Long>): Set<String> =
        MailFolder.ALL.filter { MailFolder.isAllowed(kind.first, kind.second, it) }.toSet()

    @Test
    fun eachKindOfMessageHasItsOwnSetOfFolders() {
        assertEquals(setOf(MailFolder.INBOX, MailFolder.ARCHIVE, MailFolder.SPAM, MailFolder.TRASH), allowed(received))
        assertEquals(setOf(MailFolder.SENT, MailFolder.ARCHIVE, MailFolder.SPAM, MailFolder.TRASH), allowed(sent))
        assertEquals(setOf(MailFolder.DRAFTS, MailFolder.TRASH), allowed(draft))
    }

    @Test
    fun theDefaultFolderIsAlwaysAnAllowedOne() {
        for (kind in listOf(received, sent, draft)) {
            val default = MailFolder.defaultFor(kind.first, kind.second)
            assertTrue(MailFolder.isAllowed(kind.first, kind.second, default), "$kind → $default")
        }
        assertEquals(MailFolder.INBOX, MailFolder.defaultFor(received.first, received.second))
        assertEquals(MailFolder.SENT, MailFolder.defaultFor(sent.first, sent.second))
        assertEquals(MailFolder.DRAFTS, MailFolder.defaultFor(draft.first, draft.second))
    }

    /**
     * A newer client may file mail in a folder this version does not know. Repairing it would move
     * that mail back to the inbox on every device, so it is kept wherever Archive would be allowed.
     */
    @Test
    fun anUnknownFolderIsKept_whereverArchiveWouldBe() {
        for (folder in listOf("PROMOTIONS", "CATEGORY_SOCIAL", "4f1c2a9e-label-id")) {
            assertTrue(MailFolder.isAllowed(received.first, received.second, folder), folder)
            assertTrue(MailFolder.isAllowed(sent.first, sent.second, folder), folder)
            assertFalse(MailFolder.isAllowed(draft.first, draft.second, folder), "a draft left Drafts: $folder")
        }
    }

    @Test
    fun aMalformedFolderIsNeverAllowed() {
        val tooLong = "X".repeat(MailFolder.MAX_FOLDER_LENGTH + 1)
        for (kind in listOf(received, sent, draft)) {
            for (folder in listOf("", "inbox", "Archive", "two words", "tab\there", tooLong)) {
                assertFalse(MailFolder.isAllowed(kind.first, kind.second, folder), "$kind → '$folder'")
            }
        }
        assertTrue(MailFolder.isWellFormed("X".repeat(MailFolder.MAX_FOLDER_LENGTH)))
    }

    /** An origin this version does not know is placed as received: it can never become editable. */
    @Test
    fun anUnknownOriginIsTreatedAsReceived() {
        assertEquals(MailFolder.INBOX, MailFolder.defaultFor("FORWARDED_BY_EDGE", 0L))
        assertFalse(MailFolder.isAllowed("FORWARDED_BY_EDGE", 0L, MailFolder.DRAFTS))
    }

    // ---- parties ------------------------------------------------------------------------------

    @Test
    fun partiesRoundTrip_inOrder_withoutDuplicates() {
        val parties = listOf(
            MailParty(role = MailParty.Role.TO, fingerprint = "fp-bob", displayName = "Bob — ünïcödé"),
            MailParty(role = MailParty.Role.CC, address = "carol@example.org"),
            MailParty(role = MailParty.Role.TO, fingerprint = "fp-bob", displayName = "Bob — ünïcödé"),
            MailParty(role = MailParty.Role.REPLY_TO, address = "lists@example.org", displayName = "A list, with commas; and \"quotes\""),
        )
        val encoded = MailParty.encode(parties)
        assertEquals(parties.distinct(), MailParty.decode(encoded))
        assertEquals("", MailParty.encode(emptyList()))
        assertEquals(emptyList(), MailParty.decode(""))
    }

    @Test
    fun aPartyThatWouldNotSurviveTheRoundTripIsRefused() {
        val refused = listOf(
            MailParty(role = "sender", fingerprint = "fp"),
            MailParty(role = "", fingerprint = "fp"),
            MailParty(role = MailParty.Role.TO),
            MailParty(role = MailParty.Role.TO, fingerprint = "fp", address = "a@example.org"),
            MailParty(role = MailParty.Role.TO, fingerprint = "f p"),
            MailParty(role = MailParty.Role.TO, fingerprint = "fp", displayName = "line\nbreak"),
            MailParty(role = MailParty.Role.TO, fingerprint = "fp", displayName = "sep\u001Farator"),
        )
        for (party in refused) {
            assertFalse(party.isWellFormed, "$party")
            assertFailsWith<IllegalArgumentException>("$party") { MailParty.encode(listOf(party)) }
        }
    }

    /**
     * ⚠⚠ A role a newer version added is kept, not dropped: dropped, every device one version
     * behind would strip that party on its next write of the row and sync the loss everywhere.
     */
    @Test
    fun aPartyWithARoleThisVersionDoesNotKnowSurvivesTheRoundTrip() {
        val fromTheFuture = MailParty(role = "SENDER_ON_BEHALF", address = "assistant@example.org")
        assertTrue(fromTheFuture.isWellFormed)
        assertFalse(fromTheFuture.isKnownRole)
        val parties = listOf(MailParty.from("fp-alice"), fromTheFuture, MailParty.to("fp-me"))
        assertEquals(parties, MailParty.decode(MailParty.encode(parties)))
    }

    /** A stored string from anywhere decodes without throwing, and never to someone it is not. */
    @Test
    fun aDamagedStoredStringDropsOnlyTheDamagedEntries() {
        val good = MailParty.to("fp-bob")
        val encoded = MailParty.encode(listOf(good)) + "\u001E" + "TO\u001Fonly-two-fields" + "\u001E" + "nope\u001Ffp\u001F\u001F" + "\u001E" + "TO\u001F\u001F\u001F"
        assertEquals(listOf(good), MailParty.decode(encoded))
    }
}
