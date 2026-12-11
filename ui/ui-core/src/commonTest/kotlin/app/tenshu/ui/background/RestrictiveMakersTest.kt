package app.tenshu.ui.background

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RestrictiveMakersTest {

    @Test
    fun xiaomiPhonesAreRestrictiveWhateverTheBrand() {
        assertTrue(isRestrictiveMaker("Xiaomi", "Redmi"))
        assertTrue(isRestrictiveMaker("Xiaomi", "POCO"))
        // Some POCO builds report the sub-brand as the maker too.
        assertTrue(isRestrictiveMaker("POCO", "POCO"))
    }

    @Test
    fun theBrandAloneIsEnough() {
        assertTrue(isRestrictiveMaker("unknown", "OnePlus"))
    }

    @Test
    fun stockAndroidIsNotAsked() {
        assertFalse(isRestrictiveMaker("Google", "google"))
        assertFalse(isRestrictiveMaker("", ""))
    }
}
