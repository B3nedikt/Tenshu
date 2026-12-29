package org.tenshu.mail.common

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.tenshu.mail.common.MailAddressRules.Refusal

/**
 * The registry's canonical form and claim rules (`mail-private-email-service.md` §3.10 *The
 * registry, bound to accounts*). One test per rule.
 */
class MailAddressRulesTest {

    private val domain = "tenshu.me"

    @Test
    fun theCanonicalFormLowerCases() {
        assertEquals("ana@tenshu.me", canonicalMailAddress("  Ana@Tenshu.ME "))
    }

    @Test
    fun theCanonicalFormDropsAPlusTag() {
        assertEquals("ana@tenshu.me", canonicalMailAddress("ana+news@tenshu.me"))
        assertEquals("ana@tenshu.me", canonicalMailAddress("ana+news+more@tenshu.me"))
        // The tag goes before the separators: a dot inside it changes nothing.
        assertEquals("ana@tenshu.me", canonicalMailAddress("ana+n.e.w.s@tenshu.me"))
    }

    @Test
    fun theCanonicalFormRemovesEverySeparator_soLookalikesAreOneAddress() {
        val forms = listOf("ana.b@tenshu.me", "ana_b@tenshu.me", "ana-b@tenshu.me", "anab@tenshu.me", "A.n-A_b+x@tenshu.me")
        assertEquals(setOf("anab@tenshu.me"), forms.map { canonicalMailAddress(it) }.toSet())
    }

    @Test
    fun theCanonicalFormLeavesTheDomainAlone() {
        assertEquals("anab@my-host.example", canonicalMailAddress("ana.b@my-host.example"))
    }

    @Test
    fun whatIsNotOneAddress_orFoldsToNothing_hasNoCanonicalForm() {
        assertNull(canonicalMailAddress("not-an-address"))
        assertNull(canonicalMailAddress("a@b@tenshu.me"))
        assertNull(canonicalMailAddress("ana b@tenshu.me"))
        assertNull(canonicalMailAddress("+news@tenshu.me"))
        assertNull(canonicalMailAddress(".-_@tenshu.me"))
    }

    @Test
    fun aPlainNameOnTheDomainMayBeClaimed() {
        assertNull(MailAddressRules.claimRefusal("ana@tenshu.me", domain))
        assertNull(MailAddressRules.claimRefusal("Ana.B-9_x@Tenshu.me", domain))
        assertNull(MailAddressRules.claimRefusal("a".repeat(40) + "@tenshu.me", domain))
    }

    @Test
    fun onlyTheConfiguredDomainIsClaimable() {
        assertEquals(Refusal.WRONG_DOMAIN, MailAddressRules.claimRefusal("ana@gmail.com", domain))
        assertEquals(Refusal.WRONG_DOMAIN, MailAddressRules.claimRefusal("ana@mail.tenshu.me", domain))
        assertNull(MailAddressRules.claimRefusal("ana@tenshu.example", "tenshu.example"))
    }

    @Test
    fun notAnAddressIsRefusedAsSuch() {
        assertEquals(Refusal.NOT_AN_ADDRESS, MailAddressRules.claimRefusal("ana", domain))
    }

    @Test
    fun aLocalPartIsThreeToFortyCharacters_writtenAndFolded() {
        assertEquals(Refusal.TOO_SHORT, MailAddressRules.claimRefusal("an@tenshu.me", domain))
        assertEquals(Refusal.TOO_LONG, MailAddressRules.claimRefusal("a".repeat(41) + "@tenshu.me", domain))
        // Three written, two once folded: it would hold `ab`.
        assertEquals(Refusal.TOO_SHORT, MailAddressRules.claimRefusal("a.b@tenshu.me", domain))
    }

    @Test
    fun aLocalPartHoldsLettersDigitsAndSeparatorsOnly() {
        assertEquals(Refusal.BAD_CHARACTER, MailAddressRules.claimRefusal("ana+news@tenshu.me", domain))
        assertEquals(Refusal.BAD_CHARACTER, MailAddressRules.claimRefusal("anä@tenshu.me", domain))
        assertEquals(Refusal.BAD_CHARACTER, MailAddressRules.claimRefusal("ana!@tenshu.me", domain))
    }

    @Test
    fun aLocalPartStartsAndEndsWithALetterOrDigit() {
        assertEquals(Refusal.BAD_ENDS, MailAddressRules.claimRefusal(".ana@tenshu.me", domain))
        assertEquals(Refusal.BAD_ENDS, MailAddressRules.claimRefusal("ana-@tenshu.me", domain))
        assertNull(MailAddressRules.claimRefusal("9ana9@tenshu.me", domain))
    }

    @Test
    fun noTwoSeparatorsInARow() {
        assertEquals(Refusal.DOUBLE_SEPARATOR, MailAddressRules.claimRefusal("ana..b@tenshu.me", domain))
        assertEquals(Refusal.DOUBLE_SEPARATOR, MailAddressRules.claimRefusal("ana._b@tenshu.me", domain))
    }

    @Test
    fun reservedNamesAreRefused_onTheirCanonicalForm() {
        for (name in MailAddressRules.RESERVED) {
            assertEquals(Refusal.RESERVED, MailAddressRules.claimRefusal("$name@tenshu.me", domain), name)
        }
        assertEquals(Refusal.RESERVED, MailAddressRules.claimRefusal("ad.min@tenshu.me", domain))
        assertEquals(Refusal.RESERVED, MailAddressRules.claimRefusal("a-buse@tenshu.me", domain))
        assertEquals(Refusal.RESERVED, MailAddressRules.claimRefusal("Mailer-Daemon@tenshu.me", domain))
        assertEquals(Refusal.RESERVED, MailAddressRules.claimRefusal("no_reply@tenshu.me", domain))
        // A name that only starts like one is free.
        assertNull(MailAddressRules.claimRefusal("adminton@tenshu.me", domain))
    }

    @Test
    fun aServersOwnReservedNamesAreRefusedToo() {
        assertEquals(Refusal.RESERVED, MailAddressRules.claimRefusal("st.atus@tenshu.me", domain, extraReserved = setOf("status")))
        assertNull(MailAddressRules.claimRefusal("status@tenshu.me", domain))
    }

    @Test
    fun theFieldsLocalPartAloneFollowsTheSameRules() {
        assertNull(MailAddressRules.localPartRefusal("Ana.B"))
        assertEquals(Refusal.TOO_SHORT, MailAddressRules.localPartRefusal(""))
        assertEquals(Refusal.BAD_CHARACTER, MailAddressRules.localPartRefusal("ana@b"))
        assertEquals(Refusal.RESERVED, MailAddressRules.localPartRefusal("Post.Master"))
    }
}
