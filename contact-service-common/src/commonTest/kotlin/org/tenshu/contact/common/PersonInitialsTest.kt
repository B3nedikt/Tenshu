package org.tenshu.contact.common

import kotlin.test.Test
import kotlin.test.assertEquals

class PersonInitialsTest {

    @Test
    fun `two words give the first letter of each`() {
        assertEquals("MO", personInitials("Mira Okonkwo"))
    }

    @Test
    fun `more than two words give the first and the last`() {
        assertEquals("AL", personInitials("Ada King Lovelace"))
    }

    @Test
    fun `one word gives one upper-cased letter`() {
        assertEquals("D", personInitials("dad"))
    }

    @Test
    fun `leading punctuation is skipped to the first letter or digit`() {
        // A quoted claim or a parenthesised nickname must not render as a quote mark.
        assertEquals("BO", personInitials("“Bob” (Office)"))
    }

    @Test
    fun `no name or one with no letter or digit is a question mark`() {
        assertEquals("?", personInitials(""))
        assertEquals("?", personInitials("   "))
        assertEquals("?", personInitials("— …"))
    }

    @Test
    fun `runs of whitespace are one separator`() {
        assertEquals("SL", personInitials("  Sara \t Lindqvist\n"))
    }
}
