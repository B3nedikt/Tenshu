package app.tenshu.mail

import app.tenshu.mail.ui.MailRecentSearches
import app.tenshu.mail.ui.StoredMailRecentSearches
import kotlin.test.Test
import kotlin.test.assertEquals

/** The recent-search list: its order, its bound, and its round trip through a platform's store. */
class MailRecentSearchesTest {

    @Test
    fun the_newest_is_first_a_repeat_moves_up_and_the_list_is_bounded() {
        var list = emptyList<String>()
        (1..10).forEach { list = MailRecentSearches.added(list, "q$it") }
        assertEquals(MailRecentSearches.MAX, list.size)
        assertEquals("q10", list.first())
        list = MailRecentSearches.added(list, " Q5 ")
        assertEquals(listOf("Q5", "q10", "q9", "q8", "q7", "q6", "q4", "q3"), list, "a repeat, ignoring case, replaces its older copy")
        assertEquals(list, MailRecentSearches.added(list, "   "), "a blank search is not remembered")
    }

    @Test
    fun the_list_survives_its_text_form_even_with_the_separator_typed_into_a_query() {
        val list = MailRecentSearches.added(listOf("ana", "zoë dupont"), "a\u001Fb")
        assertEquals(listOf("a b", "ana", "zoë dupont"), MailRecentSearches.decode(MailRecentSearches.encode(list)))
        assertEquals(emptyList(), MailRecentSearches.decode(null))
        assertEquals(emptyList(), MailRecentSearches.decode(""))
    }

    @Test
    fun a_store_is_read_once_and_written_after_every_change_and_a_broken_one_is_survived() {
        var stored = MailRecentSearches.encode(listOf("old"))
        val recent = StoredMailRecentSearches(load = { MailRecentSearches.decode(stored) }, save = { stored = MailRecentSearches.encode(it) })
        assertEquals(listOf("old"), recent.recent.value)
        recent.add("new")
        assertEquals(listOf("new", "old"), MailRecentSearches.decode(stored))
        recent.remove("old")
        assertEquals(listOf("new"), MailRecentSearches.decode(stored))

        val broken = StoredMailRecentSearches(load = { error("unreadable") }, save = { error("unwritable") })
        broken.add("kept")
        assertEquals(listOf("kept"), broken.recent.value, "the run keeps what the store could not")
    }
}
