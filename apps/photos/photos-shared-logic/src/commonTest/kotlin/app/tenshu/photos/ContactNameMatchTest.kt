package app.tenshu.photos

import app.tenshu.photos.model.ContactNameMatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ContactNameMatchTest {

    private val book = listOf("Anna Schmidt", "Jonas Weber", "Zoë Müller", "Ben")

    @Test
    fun aFirstNameMeansTheOneContactWhoseNameItBegins() {
        assertEquals("Anna Schmidt", ContactNameMatch.match("Anna", book))
        assertEquals("Anna Schmidt", ContactNameMatch.match("anna s", book))
    }

    @Test
    fun caseAccentsAndSpacingAreIgnored() {
        assertEquals("Zoë Müller", ContactNameMatch.match("zoe  muller", book))
        assertEquals("Anna Schmidt", ContactNameMatch.match(" ANNA SCHMIDT ", book))
    }

    @Test
    fun oneTypoIsForgivenInANameLongEnoughToCarryIt() {
        assertEquals("Anna Schmidt", ContactNameMatch.match("Ana Schmidt", book))
        assertEquals("Jonas Weber", ContactNameMatch.match("Jomas", book))
        assertNull(ContactNameMatch.match("Bem", book), "three letters are too short to guess a typo in")
    }

    @Test
    fun anIdenticalNameAsksNothing() {
        assertNull(ContactNameMatch.match("Anna Schmidt", book))
        assertNull(ContactNameMatch.match("Ben", book))
    }

    @Test
    fun twoContactsThatFitEquallyAskNothing() {
        // ⚠⚠ The app cannot know which Anna; asking about the wrong one teaches the user to answer blind.
        assertNull(ContactNameMatch.match("Anna", listOf("Anna Schmidt", "Anna Weber")))
    }

    @Test
    fun aCloserTierWinsOverALooserOne() {
        assertEquals("Anna", ContactNameMatch.match("anna", listOf("Anna", "Anna Weber")))
    }

    @Test
    fun aPartOfAWordIsNotAName() {
        assertNull(ContactNameMatch.match("An", book))
        assertNull(ContactNameMatch.match("Schmidt", book), "a surname alone is not offered")
        assertNull(ContactNameMatch.match("Carla", book))
        assertNull(ContactNameMatch.match("Anna", emptyList()))
    }
}
