package org.tenshu.mail.edge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** What the edge reads from rspamd's `/checkv2` answer. */
class RspamdReplyTest {

    private fun reply(action: String, vararg symbols: String) =
        parseRspamdReply("""{"score":1.5,"required_score":15,"action":"$action","symbols":{${symbols.joinToString(",") { "\"$it\":{\"name\":\"$it\"}" }}}}""")

    @Test
    fun eachActionMapsToOne() {
        assertEquals(SpamVerdict.Action.REJECT, reply("reject").action)
        assertEquals(SpamVerdict.Action.SOFT_REJECT, reply("soft reject").action)
        assertEquals(SpamVerdict.Action.SUSPECT, reply("add header").action)
        assertEquals(SpamVerdict.Action.SUSPECT, reply("rewrite subject").action)
        assertEquals(SpamVerdict.Action.ACCEPT, reply("no action").action)
        assertEquals(SpamVerdict.Action.ACCEPT, reply("greylist").action)
        assertEquals(1.5, reply("no action").score)
    }

    @Test
    fun anAnswerWithNoActionOrScore_isNoAnswer() {
        assertFailsWith<IllegalStateException> { parseRspamdReply("""{"score":1}""") }
        assertFailsWith<IllegalStateException> { parseRspamdReply("""{"action":"no action"}""") }
        assertFailsWith<IllegalStateException> { parseRspamdReply("""{"score":1,"action":"discard"}""") }
    }

    @Test
    fun theVerdicts_comeFromRspamdsSymbols() {
        val pass = reply("no action", "R_SPF_ALLOW", "R_DKIM_ALLOW", "DMARC_POLICY_ALLOW", "ARC_ALLOW")
        assertEquals(listOf("pass", "pass", "pass", "pass"), listOf(pass.spf, pass.dkim, pass.dmarc, pass.arc))
        val fail = reply("no action", "R_SPF_FAIL", "R_DKIM_REJECT", "DMARC_POLICY_REJECT", "ARC_REJECT")
        assertEquals(listOf("fail", "fail", "fail", "fail"), listOf(fail.spf, fail.dkim, fail.dmarc, fail.arc))
        val dns = reply("no action", "R_SPF_DNSFAIL", "R_DKIM_TEMPFAIL", "DMARC_DNSFAIL", "ARC_DNSFAIL")
        assertEquals(listOf("temperror", "temperror", "temperror", "temperror"), listOf(dns.spf, dns.dkim, dns.dmarc, dns.arc))
        val none = reply("no action", "R_SPF_NA", "R_DKIM_NA", "DMARC_NA", "ARC_NA")
        assertEquals(listOf("none", "none", "none", "none"), listOf(none.spf, none.dkim, none.dmarc, none.arc))
        assertEquals("softfail", reply("no action", "R_SPF_SOFTFAIL").spf)
        assertEquals("neutral", reply("no action", "R_SPF_NEUTRAL").spf)
        assertEquals("permerror", reply("no action", "R_SPF_PERMFAIL").spf)
        assertEquals("permerror", reply("no action", "DMARC_BAD_POLICY").dmarc)
        assertEquals("fail", reply("no action", "DMARC_POLICY_QUARANTINE").dmarc)
        assertEquals("pass", reply("no action", "DMARC_POLICY_ALLOW_WITH_FAILURES").dmarc)
    }

    @Test
    fun aSymbolThisCodeDoesNotKnow_isNeverAPass() {
        val v = reply("no action", "DMARC_POLICY_SOMETHING_NEW", "R_DKIM_SOMETHING")
        assertEquals("none", v.dmarc)
        assertEquals("none", v.dkim)
        // A failing signature beside a passing one reads as a failure.
        assertEquals("fail", reply("no action", "R_DKIM_ALLOW", "R_DKIM_REJECT").dkim)
    }

    @Test
    fun aPassNamesItsDomain_andNothingElseDoes() {
        fun domain(symbols: String) = parseRspamdReply("""{"score":1,"action":"no action","symbols":{$symbols}}""").dmarcDomain
        assertEquals("bank.example", domain(""""DMARC_POLICY_ALLOW":{"options":["Bank.Example","reject"]}"""))
        assertEquals("bank.example", domain(""""DMARC_POLICY_ALLOW_WITH_FAILURES":{"options":["bank.example"]}"""))
        for (none in listOf(""""DMARC_POLICY_ALLOW":{}""", """"DMARC_POLICY_ALLOW":{"options":[]}""", """"DMARC_POLICY_ALLOW":{"options":["${"a".repeat(254)}"]}""", """"DMARC_POLICY_REJECT":{"options":["bank.example"]}""")) {
            assertEquals("", domain(none), none)
        }
    }

    @Test
    fun theFloodCapsNetwork_isA24OrA48() {
        assertEquals("192.0.2.0/24", FloodCap.networkOf("192.0.2.77"))
        assertEquals("2001:db8:1::/48", FloodCap.networkOf("IPv6:2001:db8:1:2::5"))
        assertEquals("?", FloodCap.networkOf(null))
    }
}
