package app.tenshu.photos.model

/**
 * Which contact a person's typed name probably means (`photos-people-and-pets.md` §6a F6c.10).
 *
 * ⚠⚠ **A question, never a fact.** The answer only lets People ask *"Is this Anna Schmidt from your
 * contacts?"*; nothing is renamed until the user says Yes, and the Yes is an ordinary rename to the
 * contact's display name. No link to the contact is stored (D10 still defers a `personId`).
 *
 * Loose on purpose, in three tiers, the first that matches deciding:
 * 1. the same name once case, accents and spacing are ignored ("anna schmidt");
 * 2. every word of the name begins the contact's words in order ("Anna" → "Anna Schmidt",
 *    "Anna S" → "Anna Schmidt");
 * 3. one typo in a name of at least [TYPO_MIN_LENGTH] letters ("Ana Schmidt" → "Anna Schmidt"), or in
 *    a first name typed alone ("Jomas" → "Jonas Weber").
 *
 * ⚠⚠ **Two contacts at the deciding tier answer `null`**: with two Annas in the address book the app
 * cannot know which one, and asking about the wrong one teaches the user to answer without reading.
 * ⚠ A name identical to a contact's asks nothing: there is nothing to change.
 */
object ContactNameMatch {

    const val TYPO_MIN_LENGTH: Int = 4

    fun match(name: String, contacts: List<String>): String? {
        val typed = normalised(name)
        if (typed.isEmpty()) return null
        val candidates = contacts.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (candidates.any { it == name.trim() }) return null
        val tiers: List<(String) -> Boolean> = listOf(
            { contact -> normalised(contact) == typed },
            { contact -> beginsWords(typed, normalised(contact)) },
            { contact -> oneTypo(typed, normalised(contact)) },
        )
        for (tier in tiers) {
            val hits = candidates.filter(tier).distinctBy { normalised(it) }
            when (hits.size) {
                0 -> continue
                1 -> return hits.single()
                else -> return null
            }
        }
        return null
    }

    /** Lower case, accents folded, inner whitespace collapsed. */
    fun normalised(name: String): String =
        name.trim().lowercase().map { FOLD[it] ?: it.toString() }.joinToString("")
            .split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")

    /** ⚠ The first word whole ("An" is not "Anna"); every later word may be an initial or a prefix. */
    private fun beginsWords(typed: String, contact: String): Boolean {
        val words = typed.split(' ')
        val theirs = contact.split(' ')
        if (words.size > theirs.size || words[0] != theirs[0]) return false
        return (1 until words.size).all { theirs[it].startsWith(words[it]) }
    }

    private fun oneTypo(typed: String, contact: String): Boolean {
        if (typed.replace(" ", "").length < TYPO_MIN_LENGTH) return false
        if (distanceAtMostOne(typed, contact)) return true
        // A first name alone against a full name: the typo is in the first word.
        val words = typed.split(' ')
        val theirs = contact.split(' ')
        return words.size == 1 && theirs.size > 1 && distanceAtMostOne(words[0], theirs[0])
    }

    /** Levenshtein distance ≤ 1, without building the matrix. */
    private fun distanceAtMostOne(a: String, b: String): Boolean {
        if (a == b) return true
        if (kotlin.math.abs(a.length - b.length) > 1) return false
        var i = 0
        var j = 0
        var edits = 0
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) {
                i++; j++; continue
            }
            if (++edits > 1) return false
            when {
                a.length > b.length -> i++
                a.length < b.length -> j++
                else -> { i++; j++ }
            }
        }
        edits += (a.length - i) + (b.length - j)
        return edits <= 1
    }

    /** ⚠ Hand-written: common code has no Unicode normaliser. The letters a European address book holds. */
    private val FOLD: Map<Char, String> = buildMap {
        fun fold(to: String, from: String) = from.forEach { put(it, to) }
        fold("a", "àáâãäåāăą"); fold("c", "çćčĉċ"); fold("d", "ďđ"); fold("e", "èéêëēėęěĕ")
        fold("g", "ğĝġģ"); fold("i", "ìíîïīįıĭ"); fold("l", "łľĺļ"); fold("n", "ñńňņ")
        fold("o", "òóôõöøōőŏ"); fold("r", "řŕŗ"); fold("s", "śšşŝș"); fold("t", "ťţț")
        fold("u", "ùúûüūůűųŭ"); fold("y", "ýÿŷ"); fold("z", "źžż")
        put('ß', "ss"); put('æ', "ae"); put('œ', "oe"); put('þ', "th")
    }
}
