package org.tenshu.mail.edge

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.tenshu.mail.mime.MailMime

/** Who the edge takes a message to be from (§3.10 *How a message passes the edge* step 4). */
class FromHeaderCheckTest {

    private fun raw(headers: String) = "$headers\r\n\r\nbody\r\nFrom: not a header\r\n".toByteArray(Charsets.ISO_8859_1)
    private fun author(headers: String) = FromHeaderCheck.authorOf(raw(headers))
    private fun address(headers: String) = assertNotNull(author(headers), "refused: $headers").address

    @Test
    fun oneMailbox_inAnyOfItsForms_isItsAddress() {
        assertEquals("a@example.org", address("From: a@example.org"))
        assertEquals("a@example.org", address("From: Ana <a@example.org>"))
        assertEquals("jane@example.org", address("From: \"Doe, Jane\" <jane@example.org>"))
        assertEquals("jane@example.org", address("From: jane@example.org (Jane, at work)"))
        assertEquals("x@example.org", address("From: \"a\\\"b, c\" <x@example.org>"))
        assertEquals("j@example.org", address("From: =?utf-8?Q?J=C3=B6rg?= <j@example.org>"))
        assertEquals("a@example.org", address("From: a@example.org <a@example.org>"))
        assertEquals("a@example.org", address("from: a@example.org"), "the name is case-insensitive")
        assertEquals("a@example.org", address("From: \"Long Name\"\r\n <a@example.org>"), "folded")
    }

    @Test
    fun twoHeaders_orTwoMailboxes_areRefused() {
        assertNull(author("From: a@example.org\r\nFrom: b@example.org"))
        assertNull(author("From: a@example.org, b@example.org"))
        assertNull(author("From: a@example.org,\r\n\tb@example.org"))
        assertNull(author("From: Ana <a@example.org>, Bob <b@example.org>"))
        assertNull(author("From: team: a@example.org, b@example.org;"))
    }

    @Test
    fun onlyTheHeaderSection_isRead() {
        val raw = "Subject: x\r\nFrom: a@example.org\r\n\r\nFrom: b@example.org\r\n".toByteArray()
        assertEquals("a@example.org", FromHeaderCheck.authorOf(raw)?.address)
        assertEquals(listOf("Subject" to "x", "From" to "a@example.org"), FromHeaderCheck.headerFields(raw))
    }

    /** Headers real mail carries: a refusal would lose the message, so it arrives with nothing vouched for. */
    @Test
    fun aSloppyHeader_isDelivered_withNoAddress() {
        assertNull(address("Subject: no from at all"))
        for (value in listOf(
            "", "undisclosed:;", "root (Cron Daemon)", "Mail Delivery Subsystem <MAILER-DAEMON>", "\"root\" <root>", "<>",
            "\"Foo\" a@example.org", "<a@example.org> Name", "John <Johnny> Doe <a@example.org>", "'Foo' <mailto:a@example.org>",
            "Doe, John <a@example.org>", "=?utf-8?Q?Doe,_John?= <a@example.org>", "John Doe; Sales <a@example.org>",
            "Re: Ana <a@example.org>", "team: a@example.org;", "Ana <a@example.org",
        )) assertNull(address("From: $value"), value)
    }

    /** ⚠⚠ rspamd can read `evil.example` in each of these and a device `bank.example`. */
    @Test
    fun aHeaderWithTwoReadings_hasNoAddress() {
        for (value in listOf(
            "mallory@evil.example ceo@bank.example",
            "<mallory@evil.example> <ceo@bank.example>",
            "<mallory@evil.example> ceo@bank.example",
            "mallory@evil.example <ceo@bank.example> x",
            "<mallory@evil.example ceo@bank.example>",
            "<mallory@evil.example,ceo@bank.example>",
            "mallory@evil.example@bank.example",
            // The device takes the last `<` it finds, wherever it stands.
            "<mallory@evil.example> (<ceo@bank.example>)",
            "mallory@evil.example (<ceo@bank.example>)",
            "<mallory@evil.example> \"<ceo@bank.example>\"",
            "mallory@evil.example x: ceo@bank.example",
            "mallory@evil.example From: ceo@bank.example",
            "mallory@evil.example\r\n \r\n From: ceo@bank.example",
            "<mallory@evil.example>:(<ceo@bank.example>",
            "(x <ceo@bank.example>\" mallory@evil.example",
            "a@example.org\u0000b",
            "a@example.org\rFrom: b@example.org",
        )) assertNull(address("From: $value"), value)
    }

    /** What is compared with rspamd's domain must be the domain an app that compares nothing itself goes on to show. */
    @Test
    fun theDomain_isTheOneADeviceShows() {
        val pieces = listOf("mallory@evil.example", "ceo@bank.example", "<", ">", "(", ")", "\"", "\\", ",", ":", ";", " ", "x", "=?utf-8?Q?=3Cq=40r.example=3E?=", "\t")
        val random = Random(20261217)
        var named = 0
        repeat(200_000) {
            val raw = raw("From: " + List(random.nextInt(1, 8)) { pieces.random(random) }.joinToString(""))
            val address = FromHeaderCheck.authorOf(raw)?.address ?: return@repeat
            named++
            // A device that reads nobody shows nobody as verified.
            val shown = MailMime.read(raw).from.firstOrNull()?.address ?: return@repeat
            assertEquals(address.substringAfterLast('@').lowercase(), shown.substringAfterLast('@'), String(raw))
        }
        assertTrue(named > 1_000, "only $named headers named an address")
    }
}
