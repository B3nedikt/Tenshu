package org.tenshu.mia.plan

import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import org.tenshu.calendar.SaveEvent
import kotlin.time.Instant
import org.tenshu.mia.MiaSource

/**
 * Utterance → [QueryPlan]. The v1 planner (`mia-query-layer.md` MQ-D4).
 *
 * ⚖️ **Target and mapper are orthogonal.** *What* the planner emits is settled by MQ-D3:
 * a chain, always. *What maps an utterance onto it* is a separate choice, and v1's
 * answer is a deterministic grammar **because v1 has no model** — not because a closed
 * intent set is desirable. Fixing the output format is what lets the mapper be replaced
 * later without disturbing execution, permissions or rendering.
 *
 * ⚠⚠ **Never guess.** The characteristic failure of a keyword router is answering a
 * *different* question confidently, so an utterance that matches no intent returns
 * [QueryPlan.NoMatch] with a list of what Mia can actually be asked. The mock's keyword
 * routing was a demo; a real planner needs an explicit no-match verdict from the start.
 *
 * ⚠ **Two intents, and the boundary is not arbitrary.** MQ-1's scope is "Drive files
 * only — name, type, date", but only two of those three are expressible against the
 * shipped file plane: a **name** fragment pushes down as `contains`, and an image
 * **time window** is exactly what `photosCapturedBetween` answers. A *date* filter over
 * arbitrary files, or a category filter beyond images, needs a comparison predicate the
 * chain DSL does not have (`equalTo` and `contains` are the only two) — that is a
 * `:core` change, and widening the grammar ahead of it would only produce plans that
 * cannot be lowered. Those arrive with MQ-2's sources.
 */
object QueryPlanner {

    /**
     * How many rows one answer may cite. Also MQ-D10's cost bound: every lowered chain
     * carries a terminal `take`, so a plan can never ask the proxy to materialise the
     * whole realm.
     */
    const val DEFAULT_LIMIT = 20

    /** Words that mean "images", the one category the file plane can answer on. */
    private val PHOTO_WORDS = setOf(
        "photo", "photos", "photograph", "photographs",
        "picture", "pictures", "pic", "pics", "image", "images",
    )

    /** Words that mean "any file" — enough to intend a search, not enough to narrow one. */
    private val FILE_WORDS = setOf("file", "files", "document", "documents", "doc", "docs")

    /** Words that turn a device question into a device *command*. */
    private val TURN_ON_WORDS = setOf("on")
    private val TURN_OFF_WORDS = setOf("off")
    private val ACTION_VERBS = setOf("turn", "switch", "put")

    /** Verbs that set a device's level, and the units a level is said in. */
    private val LEVEL_VERBS = setOf("dim", "brighten", "set")
    private val LEVEL_UNITS = setOf("percent", "per", "cent", "pct")

    /** "30 percent", "30%", "30 per cent" → 30; `null` without a unit, or outside 0..100. */
    private fun levelOf(words: List<String>): Int? {
        words.forEachIndexed { i, word ->
            val n = word.removeSuffix("%").toIntOrNull() ?: return@forEachIndexed
            if (word.endsWith("%") || words.getOrNull(i + 1) in LEVEL_UNITS) return n.takeIf { it in 0..100 }
        }
        return null
    }

    /** Smart-home nouns. A device question is always *about* one of these. */
    /**
     * RE-5. ⚠ Both nouns: Home's own UI calls them *automations* and the service calls them
     * *routines*, so a user who has only ever seen the Automations tab must not be told there is
     * no such thing.
     */
    private val ROUTINE_WORDS = setOf("routine", "routines", "automation", "automations")

    /**
     * ⚠⚠ **A routine noun alone is not an instruction.** "show my routines" is a request to *see*
     * them, and firing one in response would be the worst possible misreading — the same rule
     * `deviceIntent` applies to a bare "on". The verb is what makes it a command.
     */
    private val RUN_VERBS = setOf("run", "start", "trigger", "execute", "fire", "activate")

    private val GENERIC_DEVICE_NOUNS = setOf("device", "devices")

    private const val NAME_THE_DEVICE = "Which one? Name the device: “turn on the kitchen light”."

    private val DEVICE_WORDS = setOf(
        "light", "lights", "lamp", "lamps", "plug", "plugs", "socket", "sockets",
        "switch", "switches", "thermostat", "sensor", "sensors", "device", "devices",
    )

    /**
     * Movement verbs and nouns — the vocabulary of a workout question.
     *
     * ⚠⚠ **Every form of every word, and the plurals are not optional.** This list shipped with
     * `run` but not `runs`, and §14.4 measured what that cost on a device: "my **runs** last week"
     * was answered *"I don't know a place called “runs”"*, because a word that misses here does not
     * fall through to "I didn't understand" — it falls through to the arms below, which accept any
     * leftover text. A vocabulary gap becomes a **confident answer about something else**, which is
     * the failure MQ-D4 exists to prevent.
     */
    private val FITNESS_WORDS = setOf(
        "run", "runs", "ran", "running", "walk", "walks", "walked", "walking",
        "ride", "rides", "rode", "riding", "cycling", "cycle", "cycles", "cycled",
        "swim", "swims", "swam", "swimming", "workout", "workouts", "exercise", "exercises",
        "training", "trained", "hike", "hikes", "hiked", "hiking",
    )

    /**
     * Words that mean "put this in my calendar".
     *
     * ⚠⚠ **Verbs only, and `meeting` / `appointment` were deliberately removed (§15.2).** They are
     * nouns, and a noun appears in the *question* as readily as in the instruction: "do I have a
     * meeting tomorrow" carried one and was routed to `CreateEvent`, which then asked what time to
     * put it at. That is §10.3's rule one source over — "is the kitchen light on" stays a question
     * because **the verb is what makes an utterance an instruction** — and it matters more here,
     * because a device command is confirmed and reversible while a misheard event persists, syncs
     * and fires a reminder weeks later (MQ-D1's amendment).
     *
     * ⚠ The cost, accepted: a verbless "meeting with anna tomorrow at 3" no longer creates
     * anything. Asking for a verb is a small price for not writing rows from phrases that were
     * never instructions.
     */
    private val CREATE_EVENT_WORDS = setOf(
        "add", "schedule", "book", "remind", "put", "create",
    )

    /**
     * Words that ask to **read** the calendar (MQ-D4a's read half, §15).
     *
     * ⚠ Introduced in §14.5 as a refusal — *"I can't read your calendar yet"* — because without it
     * "what is on my calendar tomorrow" fell through to the file-name arm and came back **"Searched
     * your files for names containing “calendar tomorrow”"**. It now routes to a real answer.
     *
     * ⚠ Checked *after* [CREATE_EVENT_WORDS], so "add lunch to my calendar" still writes.
     * ⚠ The nouns are here rather than in [CREATE_EVENT_WORDS]: "do I have a meeting tomorrow" is a
     * question about the calendar, and only a verb makes it an instruction.
     */
    private val CALENDAR_READ_WORDS = setOf(
        "calendar", "agenda", "events", "event", "meeting", "meetings",
        "appointment", "appointments",
    )

    /**
     * Words that read the calendar only **beside a calendar time**: "do I have anything today",
     * "am I free on friday", "any plans this weekend".
     *
     * ⚠ Never on their own. "do I have anything from paris" names no day, and the calendar is
     * the wrong answer to it.
     */
    private val CALENDAR_TIME_WORDS = setOf("anything", "plans", "busy", "free")

    /**
     * "what's on next week": the calendar question with no calendar noun in it.
     *
     * ⚠ Adjacent "what's on" only, and only with a calendar time: "what did I do on saturday" has
     * a "what" and an "on" and is a timeline question.
     */
    private fun asksTheCalendar(words: List<String>, nowMs: Long, zone: TimeZone): Boolean {
        val whatsOn = words.zipWithNext().any { (a, b) -> a in setOf("what's", "what’s", "whats") && b == "on" }
        val cue = whatsOn || words.any { it in CALENDAR_TIME_WORDS }
        // ⚠ "was I busy last week" is a calendar question too, now that the agenda grammar reads
        // the past ("last week" is last Monday to Sunday). It used to be refused here, because the
        // grammar resolved it to the rest of THIS week. ⚠ A window still has to resolve: "do I have
        // anything from paris" names no day.
        return cue && !AgendaTimeGrammar.namesAnUnplaceablePast(words) && AgendaTimeGrammar.resolve(words, nowMs, zone) != null
    }

    /**
     * The word that turns a photo question into a question about **what is in** the photo (IN-4).
     *
     * ⚠⚠ Exactly one word, and deliberately: "photos of a cat" is about content, "photos in Munich"
     * is about place, and "photos from Tuesday" is about time. English gives us three prepositions
     * that separate three intents cleanly, and guessing between them without one is the
     * confidently-wrong failure MQ-D4 exists to avoid.
     */
    private const val CONTENT_ANCHOR = "of"

    /**
     * Words that ask for a **visual** match rather than a tag (MQ-4).
     *
     * ⚠⚠ Separate anchors rather than a fallback behind [CONTENT_ANCHOR]. "Of" asks about a label
     * the model already wrote down; these ask to rank the whole library against a description, and
     * they are the phrasings that carry a thing no vocabulary contains — *"photos like my red
     * bicycle by the canal"*. Since the plan is what the user is shown, the two intents have to be
     * separable in the sentence rather than decided invisibly after one of them returns nothing.
     *
     * ⚠ Checked BEFORE the "of" arm. These words are rarer and more deliberate than "of", so when
     * one appears the user has said something specific and it should win.
     */
    private val LIKE_ANCHORS = setOf("like", "showing", "resembling")

    /**
     * Verbs that ask about what a file **says**, not what it is called (CS-D9).
     *
     * ⚠⚠ **A verb, and only after a file noun.** "which file says invoice 2024-113" and "find the
     * document that mentions the marmalade order" are contents questions; "find the invoice",
     * "search my documents for marmalade" and "documents about the move" are not, and stay the
     * name search they were — the ambiguous phrasings keep the existing grammar's answer, which is
     * that leftover text beside a file noun is a *name* (§22). Only an explicit contents verb moves
     * a sentence to this intent, so nothing that was a name search before became something else.
     *
     * ⚠ "About" is deliberately absent: "the document about the move" names its subject the way a
     * file name does, and reading it as a text search would change what an existing sentence means.
     */
    private val CONTAINS_ANCHORS = setOf(
        "mention", "mentions", "mentioning",
        "say", "says", "saying",
        "contain", "contains", "containing",
        "quote", "quotes", "quoting",
    )

    /**
     * ⚠ Words that make a contents verb about the file's NAME: "documents whose **name** contains
     * invoice", "the file **called** …". Between the file noun and the verb they keep the sentence
     * a name search, as it was before contents search existed.
     */
    private val NAME_WORDS = setOf("name", "named", "names", "called", "titled", "title", "filename")

    /**
     * ⚠ The past tense is not a contents verb unless a relative pronoun introduces it: "the file
     * **that said** lease" asks what a file says; "the file **anna said** she sent" and "the
     * document **mentioned** in the email" do not.
     */
    private val PAST_ANCHORS = setOf("said", "mentioned")
    private val RELATIVE_PRONOUNS = setOf("that", "which", "who")

    /**
     * Words between a contents verb and what to look for that are not part of it: "mentions **the
     * words** marmalade order", "says **something about** the lease".
     *
     * ⚠ Deliberately narrower than [STOP_WORDS]: the op matches every term (implicit AND), so a
     * stop word left in only narrows, while [STOP_WORDS] would strip words that ARE the text —
     * "photo", "file", "in", "on" are ordinary words in a document.
     */
    private val CONTENTS_FILLER = setOf(
        "the", "a", "an", "word", "words", "phrase", "text", "term", "something", "anything",
        "about", "please",
        // ⚠ The op ANDs every term, so a pronoun left in turns "mentions my lease" into a search
        // for documents that also say "my" — a false "nothing matched".
        "my", "your", "our", "i", "me", "it", "that", "which", "this", "these", "those",
        // …and so does the preposition left behind once its time words are the window's:
        // "the lease FROM last week".
        "from", "since", "until", "during", "on", "in",
    )

    /** Stands in for a quoted phrase while a contents verb is looked for outside it. */
    private const val QUOTED_PLACEHOLDER = "\u0000quoted"

    /**
     * Words that anchor the rest of an utterance to a location.
     *
     * ⚠ **"from" is here even though it also introduces a time** ("photos from yesterday"), and it
     * has to be: "my pictures from Munich" is how people actually ask. It is safe because
     * [placeAnchor] drops time words from the residue, so a temporal "from" leaves nothing behind
     * and the plan falls through to the ordinary windowed photo search.
     */
    private val PLACE_ANCHORS = setOf("in", "at", "near", "around", "from")

    /**
     * Words that make an utterance a question **about the user's own life** rather than about
     * their files (`takeout-import-and-recall.md` TB-D5).
     *
     * ⚠⚠ This set exists to stop the last-resort file-name arm from swallowing recall questions.
     * Measured before it existed: "when was I last in paris" searched files for `"when paris"`
     * and "when did I last visit the gym" for `"when gym"` — a filename grep with an explanation
     * that reads as though Mia understood, which is worse than a refusal (MQ-D4).
     */
    private val RECALL_WORDS = setOf(
        "when", "trip", "trips", "visited", "been", "did",
    )

    /**
     * Recall words that specifically ask for **the latest** one.
     *
     * ⚠ "last" is also a time word ("last week"). The time grammar runs first and consumes it when
     * a unit follows — see [isLatestSignal], which is where that actually gets checked.
     */
    private val LATEST_WORDS = setOf("last", "latest", "recently", "recent")

    /**
     * Whether the word at [index] is asking for **the most recent one**, rather than being part of
     * a time expression the grammar has already used.
     *
     * ⚠⚠ **This check is the fix for §14.4, and its absence is what made "runs last week" a
     * question about a place called "runs".** [LATEST_WORDS]' own comment always claimed the time
     * grammar consumed "last week" — but nothing tested it, so the "last" in "last week" counted as
     * a recall signal too, and the recall arm accepts a bare leftover as a place name. One word ran
     * two intents.
     *
     * The rule: "last" followed by a time word ("last **week**", "last **summer**",
     * "last **Tuesday**") belongs to the window. Followed by anything else ("last **at** the gym",
     * "last **in** Paris") it means *most recent*.
     */
    private fun isLatestSignal(words: List<String>, index: Int): Boolean {
        if (words[index] !in LATEST_WORDS) return false
        val next = words.getOrNull(index + 1) ?: return true
        // ⚠ "last weekend" is a time, not "the most recent …": `TimeGrammar` has no weekend, and
        // reading it as a latest signal sent "what was on my calendar last weekend" to a place recall.
        return !TimeGrammar.isTimeWord(next) && next != "weekend"
    }

    /**
     * Words that ask to **look something up**. Any one of them lets the catch-all search file
     * names, whatever else the sentence says (§22).
     */
    private val LOOKUP_WORDS = setOf(
        "find", "search", "look", "locate", "open", "show", "get", "fetch",
        "where", "where's", "wheres",
    ).withCurlyApostrophes()

    /**
     * First words that make a sentence a **question or a request to Mia**, not a name (§22).
     *
     * ⚠ Checked on the first word only. "notes from the meeting with anna" must stay a name
     * search, and a word list matched anywhere would catch the "with" or "i" inside a file name.
     * ⚠ Not a vocabulary of off-topic subjects: that set is open-ended and the weather would
     * be followed by sport, recipes and jokes. A sentence's opener is a closed class.
     */
    private val NOT_A_LOOKUP_OPENERS = setOf(
        // questions
        "what", "what's", "whats", "who", "who's", "whos", "whose", "why", "how", "how's",
        "hows", "which", "is", "are", "am", "was", "were", "do", "does", "did", "can", "could",
        "would", "will", "should", "shall",
        // requests that are not a lookup
        // ⚠ Not "call", "text" or "set": each is as often the first word of a file name.
        "tell", "explain", "define", "translate", "play", "send", "write", "make", "give", "help",
        // conversation
        "i", "i'm", "im", "you", "you're", "it", "it's", "hey", "hi", "hello", "thanks",
        "thank", "ok", "okay", "yes", "no",
        // ⚠⚠ German, so German small talk is an honest no-match rather than a file search for
        // the whole sentence. This does NOT make Mia answer German: it only stops §22's
        // catch-all reading an unknown opener as a lookup in the one other language we expect.
        "wie", "was", "wer", "warum", "wann", "welche", "welcher", "welches", "wo", "ist",
        "sind", "kannst", "könntest", "erzähl", "erzähle", "sag", "danke", "hallo", "servus",
        "moin", "guten", "ja", "nein",
    ).withCurlyApostrophes()

    /**
     * Whether the leftover text of [words] may be read as a file name (§22).
     *
     * ⭐ A lookup word anywhere says yes ("can you find the invoice"). Without one, a bare phrase
     * ("invoice", "kayaking last week") still says yes, because a name typed on its own is how
     * people search. A sentence that opens as a question or a request to Mia says no.
     */
    private fun readsAsALookup(words: List<String>): Boolean =
        words.any { it in LOOKUP_WORDS } || words.first() !in NOT_A_LOOKUP_OPENERS

    /** Words that name a *place* rather than a file. */
    private val PLACE_WORDS = setOf(
        "place", "places", "cafe", "café", "cafes", "restaurant", "restaurants", "bar",
        "bars", "shop", "shops", "venue", "venues",
    )

    /** Openers and filler the grammar strips before looking for a name fragment. */
    private val STOP_WORDS = setOf(
        "find", "show", "me", "my", "the", "a", "an", "get", "search", "for", "of",
        "look", "up", "where", "is", "are", "what", "which", "do", "did", "i", "have",
        "in", "on", "at", "from", "please", "all", "any", "some", "and", "to",
        "called", "named", "titled", "that", "with", "was", "were", "saved", "stored",
        "far", "long", "much", "many", "how", "been", "go", "went", "visit", "visited",
        "turn", "switch", "put", "off", "please",
        // ⚠ A lookup word, so it reads as a search; it is never part of the name searched for.
        "open",
        // ⚠ The recall vocabulary is stripped from a *name* the same way "find" and "show" are:
        // "when did I last visit the gym" must leave "gym", not "when gym". The words still
        // route the intent — `wantsRecall` reads the raw utterance — they just do not survive
        // into the text being searched for.
        "when", "trip", "trips",
        // ⚠ A lookup addressed to Mia: "can you find the lease agreement" is a search for
        // "lease agreement", not for "can you lease agreement" (§22).
        "can", "could", "you",
    ) + PHOTO_WORDS + FILE_WORDS

    /**
     * ⚠ A one- or two-character leftover is noise, not a search term. Searching for "a"
     * matches every file in the realm, which reads to the user as a broken answer rather
     * than as a bad query.
     */
    private const val MIN_TEXT_LENGTH = 3

    /**
     * @param granted the sources the user currently allows (MQ-D6). A plan whose source is
     *   absent is replaced by a [QueryPlan.NoMatch] that **names it** — MQ-D6's "a revoked
     *   source drops out of planning entirely … and Mia says why, rather than silently
     *   returning less". Defaults to everything so callers that predate grants — and the
     *   grammar tests, which are about language and not permissions — are unaffected.
     * @param actionOffer whether this runtime may offer an action at all. ⚠ Required: see
     *   [MiaActionOffer]. On [MiaActionOffer.WITHHELD] the three action intents plan to
     *   [QueryPlan.ActionWithheld] and every read is untouched.
     */
    fun plan(
        utterance: String,
        nowMs: Long,
        zone: TimeZone,
        actionOffer: MiaActionOffer,
        granted: Set<MiaSource> = MiaSource.entries.toSet(),
    ): QueryPlan {
        val plan = planIgnoringGrants(utterance, nowMs, zone, actionOffer)
        val source = plan.source ?: return plan
        if (source in granted) return plan

        // ⚠ Names the source and where to change it. "I can't answer that" would be
        // indistinguishable from not understanding — the one thing MQ-D4's no-match verdict
        // exists to keep separate.
        return QueryPlan.NoMatch(
            "I understood that, but I'm not allowed to read your ${sourceLabel(source)}. " +
                "You can turn that back on in Mia's settings.",
            final = true,
        )
    }

    /**
     * Build the plan for an intent **something else chose** — MQ-5's seam (§16).
     *
     * ⭐⭐ **The model picks the question; this file still fills the slots.** A time expression is
     * code and localisation-bearing (MQ-D4), a place needs its anchor word (§12.4), a calendar
     * window leans forward (§15.3) — none of that gets better by being generated, and all of it
     * gets silently worse. So the division is: *which* question is a judgement, *what* it contains
     * is a parse.
     *
     * ⚠⚠ **Returns `null` when the utterance cannot fill the chosen intent**, and the caller then
     * falls back to the deterministic plan. That case is not exotic — it is precisely what a wrong
     * choice looks like ("photos at a place", in a sentence naming no place) — and answering it
     * with a `NoMatch` would let a bad guess *replace* an answer the grammar could have given.
     *
     * ⚠ The grant check runs here too, in [plan]'s own shape: a model-chosen source the user
     * revoked is refused by name, exactly as a grammar-chosen one is. The generator changed; the
     * boundary did not (MQ-D10).
     */
    fun planForIntent(
        utterance: String,
        nowMs: Long,
        zone: TimeZone,
        intent: MiaIntent,
        granted: Set<MiaSource> = MiaSource.entries.toSet(),
    ): QueryPlan? {
        val s = slotsOf(utterance, nowMs, zone) ?: return null

        val plan = when (intent) {
            MiaIntent.FIND_PHOTOS -> findPhotos(s.window, nowMs)
            MiaIntent.FIND_FILES_NAMED -> (s.quoted ?: s.text)?.let { findFilesNamed(it) }
            // ⚠⚠ The slot is the grammar's, and it exists only behind a contents verb (§16.2): a
            // model may say "this is a contents question", never what the contents are.
            MiaIntent.FIND_FILES_CONTAINING -> s.contents?.text?.let { findFilesContaining(it) }
            MiaIntent.FIND_PLACES -> s.text?.let { findPlaces(it) }
            MiaIntent.FIND_PHOTOS_AT_PLACE -> s.atPlace?.let { findPhotosAtPlace(it) }
            MiaIntent.FIND_PHOTOS_OF_LABEL -> s.ofContent?.let { findPhotosOfLabel(it) }
            MiaIntent.FIND_PHOTOS_LIKE -> s.likeContent?.let { findPhotosLike(it) }
            MiaIntent.RECALL_MOMENTS -> s.window?.let { recallMoments(it) }
            MiaIntent.RECALL_AT_PLACE ->
                s.recallPlace?.let { recallAtPlace(it, latest = s.wantsLatest) }
            MiaIntent.FIND_WORKOUTS -> findWorkouts(s.window, nowMs)
            MiaIntent.FIND_DEVICES -> s.text?.let { findDevices(it) }
            MiaIntent.QUERY_CALENDAR -> queryCalendar(s.words, nowMs, zone)
        } ?: return null

        val source = plan.source ?: return plan
        if (source in granted) return plan

        return QueryPlan.NoMatch(
            "I understood that, but I'm not allowed to read your ${sourceLabel(source)}. " +
                "You can turn that back on in Mia's settings.",
            final = true,
        )
    }

    /**
     * ⚠ The label is deliberately the user's word for the source, not the service id: the ids
     * are internal `tenshu/…/service` paths, and the E2g fence banner already established
     * that printing one at a user is worse than saying nothing.
     */
    private fun sourceLabel(source: MiaSource): String = when (source) {
        MiaSource.FILES -> "files"
        MiaSource.TIMELINE -> "timeline"
        MiaSource.FITNESS -> "workouts"
        MiaSource.PLACES -> "places"
        MiaSource.DEVICES -> "smart-home devices"
        MiaSource.LABELS -> "photo contents"
        MiaSource.VISUAL_SEARCH -> "photos by what they look like"
        MiaSource.DOCUMENT_TEXT -> "documents' contents"
        MiaSource.CALENDAR -> "calendar"
        MiaSource.ROUTINES -> "routines"
    }

    /**
     * Everything the grammar can read off one utterance, computed once.
     *
     * ⚠⚠ **Extracted in MQ-5 so that slot extraction and intent *selection* stop being the same
     * expression.** They were one `when`, which is fine while the only router is this file's
     * vocabulary — and impossible the moment something else chooses the intent, because a model
     * picking `findWorkouts` still needs the grammar's window, and a model picking
     * `findPhotosAtPlace` still needs its anchored place. ⭐ The routing below is **byte-for-byte
     * unchanged**; only where its inputs come from moved.
     */
    private class PlanSlots(
        val words: List<String>,
        val quoted: String?,
        val window: TimeWindow?,
        val text: String?,
        val atPlace: String?,
        val ofContent: String?,
        val likeContent: String?,
        val contents: ContentsSlot?,
        val wantsPhotos: Boolean,
        val wantsFiles: Boolean,
        val wantsDevices: Boolean,
        val wantsFitness: Boolean,
        val wantsPlaces: Boolean,
        val wantsEvent: Boolean,
        val wantsRoutine: Boolean,
        val wantsLatest: Boolean,
        val wantsRecall: Boolean,
        val recallPlace: String?,
    )

    private fun slotsOf(utterance: String, nowMs: Long, zone: TimeZone): PlanSlots? {
        val words = tokenize(utterance)
        if (words.isEmpty()) return null

        val quoted = quotedPhrase(utterance)
        val window = TimeGrammar.resolve(words, nowMs, zone)
        val wantsPhotos = words.any { it in PHOTO_WORDS }
        val wantsFiles = words.any { it in FILE_WORDS }
        val wantsDevices = words.any { it in DEVICE_WORDS } || commandsADevice(words)
        val wantsFitness = words.any { it in FITNESS_WORDS }
        val wantsPlaces = words.any { it in PLACE_WORDS }

        // An explicitly quoted phrase is the least ambiguous thing a user can type, so it
        // outranks every other signal — including a photo word, which in `photos of
        // "Berlin"` is describing the name, not asking for the photo intent.
        val text = quoted ?: leftoverText(words, extraStopWords = DEVICE_WORDS + FITNESS_WORDS + PLACE_WORDS)
        // "taken in X" / "from X" / "in X" — the place a photo question is anchored to.
        val atPlace = placeAnchor(words)
        // "photos OF a cat" — what is in the picture, as opposed to where or when it was taken.
        val ofContent = contentAnchor(words)
        // "photos LIKE a sunset over water" — rank the library against a description (MQ-4).
        val likeContent = likeAnchor(words)
        // "the document that MENTIONS the marmalade order" — what a file says (CS-D9).
        val contents = contentsAnchor(utterance, quoted)

        val wantsEvent = words.any { it in CREATE_EVENT_WORDS }
        val wantsRoutine = words.any { it in ROUTINE_WORDS } || commandsARoutine(words, utterance, quoted)
        val wantsLatest = words.indices.any { isLatestSignal(words, it) }
        val wantsRecall = words.any { it in RECALL_WORDS } || wantsLatest
        // ⚠ An anchor is preferred but not required here, unlike the photo intent: "when did I
        // last visit the gym" anchors on the VERB, not on a preposition, and demanding "at" would
        // refuse the most natural phrasing of the question this intent exists for.
        val recallPlace = atPlace ?: text

        return PlanSlots(
            words = words,
            quoted = quoted,
            window = window,
            text = text,
            atPlace = atPlace,
            ofContent = ofContent,
            likeContent = likeContent,
            contents = contents,
            wantsPhotos = wantsPhotos,
            wantsFiles = wantsFiles,
            wantsDevices = wantsDevices,
            wantsFitness = wantsFitness,
            wantsPlaces = wantsPlaces,
            wantsEvent = wantsEvent,
            wantsRoutine = wantsRoutine,
            wantsLatest = wantsLatest,
            wantsRecall = wantsRecall,
            recallPlace = recallPlace,
        )
    }

    private fun planIgnoringGrants(
        utterance: String,
        nowMs: Long,
        zone: TimeZone,
        actionOffer: MiaActionOffer,
    ): QueryPlan {
        // §28: a whole-utterance dismissal with no question open is answered, never searched.
        // ⚠ Its own plan, not a `NoMatch`: a model may overrule a `NoMatch` (§16.3), and "never
        // mind" re-planned by a guess is the file search this replaces.
        if (isDismissal(utterance)) return QueryPlan.Dismissed(DISMISSED_TEXT)
        val s = slotsOf(utterance, nowMs, zone) ?: return noMatch()
        val withheld = actionOffer == MiaActionOffer.WITHHELD
        val words = s.words

        // ⭐ CS-D9 — "which file says invoice 2024-113". Ahead of the write arms, which is the one
        // exception to their "ahead of every read" rule, and only when the sentence does not OPEN
        // with a write verb. Those arms fire on one word anywhere ("schedule", "book", "put",
        // "routine"), so "which document mentions the schedule" would otherwise try to create an
        // event called "document mentions". A contents question needs two signals in order — a
        // file noun, then a contents verb — which is narrower than either write trigger; and
        // "remind me to read the document that mentions the lease" opens with its write verb, so it
        // still reaches the calendar.
        // ⭐ A4 — "how much did I pay for marmalade". A whole-sentence shape, so it is checked before
        // the contents arm ("how much did I pay for the document that mentions …" is still a sum).
        spendQuestion(utterance, s.quoted, nowMs, zone)?.let { return it }

        val contents = s.contents
        if (contents != null && !opensWithAWriteVerb(words)) {
            return contents.text?.let { findFilesContaining(it) } ?: QueryPlan.NoMatch(
                "Which words should I look for? Try “find the document that mentions the marmalade order”.",
                final = true,
            )
        }
        val quoted = s.quoted
        val window = s.window
        val text = s.text
        val atPlace = s.atPlace
        val ofContent = s.ofContent
        val likeContent = s.likeContent
        val wantsPhotos = s.wantsPhotos
        val wantsFiles = s.wantsFiles
        val wantsDevices = s.wantsDevices
        val wantsFitness = s.wantsFitness
        val wantsPlaces = s.wantsPlaces
        val wantsEvent = s.wantsEvent
        val wantsRoutine = s.wantsRoutine
        val wantsLatest = s.wantsLatest
        val wantsRecall = s.wantsRecall
        val recallPlace = s.recallPlace

        return when {
            // ⚠ Ahead of every read: "add lunch with Anna next Tuesday at one" carries a place
            // word ("lunch"? no) and a time, and reading it as a search would silently answer a
            // different question instead of recording anything.
            // ⚠⚠ Withheld at the INTENT, ahead of the slot questions: "I can add that once you
            // tell me when" is itself an offer, and answering it would walk the user through
            // completing a request this runtime then refuses.
            wantsEvent && withheld -> QueryPlan.ActionWithheld(WITHHELD_EVENT)
            wantsEvent -> createEvent(words, casedTokens(utterance, words), nowMs, zone)

            // ⚠ Ahead of the reads for the same reason `wantsEvent` is: "run my evening routine"
            // carries a time word ("evening") and would otherwise be read as a search, quietly
            // answering a different question instead of doing the thing that was asked for.
            // ⚠ Every routine utterance, verb or not: the only thing the grammar can do with a
            // routine is run it, and its no-verb answer ("I can run a routine for you — try …")
            // is the same offer in another form.
            wantsRoutine && withheld -> QueryPlan.ActionWithheld(WITHHELD_ROUTINE)
            wantsRoutine -> routineIntent(commandWords(words))

            quoted != null -> findFilesNamed(quoted)

            // ⚠ Ordered by how *specific* the signal is, not by how much each source
            // holds. A device or fitness noun names exactly one source and is almost never
            // incidental; "photo" and a bare leftover word are the vaguest signals, so
            // they resolve last. Getting this order wrong is how a router answers a
            // different question confidently (MQ-D4).
            wantsDevices -> deviceIntent(commandWords(words), withheld)

            wantsFitness -> findWorkouts(window, nowMs)

            wantsPlaces && text != null -> findPlaces(text)
            // "places I went in Lisbon" with nothing left to match on is not answerable —
            // a place search needs something to search *for*.
            wantsPlaces -> QueryPlan.NoMatch(
                "Tell me part of the name and I can find the place: “where was that café Blue Bottle”."
            )

            // ⚠ Ahead of the plain photo intent: "photos taken in Munich" carries a photo word
            // AND a place, and answering it as "photos from all time" would drop the only part
            // of the sentence that narrows anything.
            // ⚠ Ahead of the place join: "photos of a cat in Munich" is *both*, and content is the
            // narrower of the two — a place matches thousands of photos, a label matches few. The
            // combination is not expressible yet (§14.4), so the more selective one wins.
            // ⚠ Ahead of the "of" arm: "like" / "showing" is rarer and more deliberate than "of",
            // so when a user reaches for one they have asked for a visual match specifically.
            wantsPhotos && likeContent != null -> findPhotosLike(likeContent)

            wantsPhotos && ofContent != null -> findPhotosOfLabel(ofContent)

            wantsPhotos && atPlace != null -> findPhotosAtPlace(atPlace)

            // ⭐ "what did I do in Paris" / "when was I last at the gym". Ahead of the plain
            // photo and file arms, and deliberately AFTER them for photos: "photos in Paris"
            // is a question about pictures that happens to name a place.
            wantsRecall && recallPlace != null ->
                recallAtPlace(recallPlace, latest = wantsLatest)

            wantsPhotos -> findPhotos(window, nowMs)

            // ⚠⚠ The file-name arm is now guarded. A recall question that got this far named
            // no time and no place we could use, and answering it with a filename search is the
            // confidently-wrong failure this guard exists for — say what is missing instead.
            wantsRecall && window == null -> QueryPlan.NoMatch(
                "I can look back over your timeline by time or by place. Try “what did I do " +
                    "last Saturday” or “when was I last at the gym”."
            )

            // ⚠⚠ Ahead of the file-name arm, which is the catch-all that turns every gap in this
            // grammar into a confident answer about something else (§14.5).
            // ⚠ The inferred cue yields to a file word: "find files named plans for next week" is a
            // name search, and only a calendar NOUN outranks the file arm.
            words.any { it in CALENDAR_READ_WORDS } ||
                (!wantsFiles && asksTheCalendar(words, nowMs, zone)) ->
                queryCalendar(words, nowMs, zone)

            // ⚠⚠ Leftover text is a file name only when the sentence reads as a LOOKUP (§22).
            // Otherwise it is a question about something Mia has no source for — "what's the
            // weather tomorrow", "tell me a joke" — and the answer is the no-match, never a file
            // search and never the window arm below ("what you did tomorrow").
            // ⚠⚠ A file word is a positive signal on its own: "which files are named invoice"
            // opens as a question and is still a name search. And a search reached that way is
            // not the catch-all, so a model may not overrule it (§16.3).
            text != null && wantsFiles -> findFilesNamed(text)
            text != null ->
                if (readsAsALookup(words)) findFilesNamed(text, viaCatchAll = true) else noMatch()

            // ⭐ A time window with no other signal is the "what did I do then" question.
            // It reads as a fallback and is in fact the most natural phrasing there is —
            // "last Saturday" on its own means exactly this.
            window != null && !wantsFiles -> recallMoments(window)

            // "my files from last week" names a time but the file plane cannot filter by
            // one: File.CreatedAt is a stored *property*, not a schema field, so no chain
            // predicate can reach it (the way `File.name` needed its own accessor). Say so
            // rather than quietly answering about photos.
            wantsFiles && window != null -> noMatchTimeOnFiles(window)
            else -> noMatch()
        }
    }

    /**
     * A device utterance is either a question or a command, and the difference is one verb.
     *
     * ⚠⚠ **"toggle" is deliberately not a command.** `home-device-service` ships `setPower`
     * rather than `toggle` because a flip is relative to a reading that may already be stale;
     * an utterance is even worse placed to know the current state than a UI control is. Asking
     * for it gets an honest refusal naming the two things that do work.
     */
    private fun deviceIntent(words: List<String>, withheld: Boolean): QueryPlan {
        if (words.any { it == "toggle" }) {
            // ⚠ "but not toggle it" teaches the two commands that do work — which, here, do not.
            if (withheld) return QueryPlan.ActionWithheld(WITHHELD_DEVICE)
            return QueryPlan.NoMatch(
                "I can turn something on or off, but not toggle it, because I'd have to guess what " +
                    "state it is in right now. Try “turn off the kitchen light”."
            )
        }

        // ⭐ "dim the bedroom light to 30 percent" — a level, through `setLevel` (0..100). ⚠ Only
        // with a level heard: "dim the light" with no number says what it needs, never guesses one.
        // ⚠⚠ Only when the level verb OPENS the request (after the polite lead-ins), the rule a
        // create verb follows: "is the kitchen lamp set to 30 percent" asks about a state, and
        // reading its "set" as an instruction would offer to change the lamp (Codex review).
        if (words.dropWhile { it in COMMAND_LEAD_INS }.firstOrNull() in LEVEL_VERBS) {
            val level = levelOf(words)
            if (withheld) return QueryPlan.ActionWithheld(WITHHELD_DEVICE)
            // ⚠ The lead-ins the command check skipped go too: "would you dim the kitchen lamp…" is
            // a search for "kitchen lamp", not "would kitchen lamp" (Codex review).
            val target = deviceText(
                words.dropWhile { it in COMMAND_LEAD_INS }
                    .filterNot { it in LEVEL_VERBS || it in LEVEL_UNITS || it.endsWith("%") },
            )
            if (level == null) {
                return QueryPlan.NoMatch("How bright should it be? Try “dim the bedroom light to 30 percent”.")
            }
            if (target.isEmpty()) return QueryPlan.NoMatch(NAME_THE_DEVICE)
            return QueryPlan.ControlDevice(
                text = target,
                on = level > 0,
                limit = DEFAULT_LIMIT,
                explanation = "Set “$target” to $level%",
                level = level,
            )
        }

        val hasVerb = words.any { it in ACTION_VERBS }
        val on = words.any { it in TURN_ON_WORDS }
        val off = words.any { it in TURN_OFF_WORDS }
        val text = deviceText(words)

        // ⚠ "on" alone is not a command — "is the kitchen light on" is a question, and
        // answering it by turning the light on would be the worst possible misreading. The
        // verb is what makes it an instruction.
        if (!hasVerb || (on == off)) return findDevices(text)

        // ⚠⚠ Only the COMMAND is withheld. The question above — "is the kitchen light on" — is a
        // read and stays one, which is the whole of what a read-only runtime owes devices.
        if (withheld) return QueryPlan.ActionWithheld(WITHHELD_DEVICE)
        // ⚠⚠ A command names its device. "turn on the device" leaves no name once the generic
        // noun is dropped, and a command with an empty name must never reach the device search.
        if (text.isEmpty()) return QueryPlan.NoMatch(NAME_THE_DEVICE)

        return QueryPlan.ControlDevice(
            text = text,
            on = on,
            limit = DEFAULT_LIMIT,
            explanation = if (on) "Turn on “$text”" else "Turn off “$text”",
        )
    }

    /**
     * ⚠⚠ **Asks rather than guesses** (`mia-query-layer.md` §25). A read with a missing slot
     * returns a wrong *answer*, which the user sees and ignores; a write with a missing slot
     * creates a wrong *row* that persists, syncs and fires a reminder three weeks later (MQ-D1's
     * amendment). So a missing or impossible start is a question, never "probably now".
     */
    private fun createEvent(words: List<String>, cased: List<String>, nowMs: Long, zone: TimeZone): QueryPlan {
        val time = EventTimeGrammar.resolve(words, nowMs, zone)
        // ⚠⚠ Ask back only when the request OPENS with its verb ("add …", "can you add …",
        // "remind me …"). A create verb inside a question ("can you recommend a good BOOK") is
        // not a command, and asking "What time?" would coach the user into an event they never
        // asked for. Without a time, such a sentence keeps the plain refusal.
        if (time == null && !opensWithCreateVerb(words)) {
            return QueryPlan.NoMatch(
                "I can add that once you tell me when: “add lunch with Anna tomorrow at 1pm”."
            )
        }
        val partial = EventTimeGrammar.partial(words, nowMs, zone)
        val title = eventTitle(words, cased, time?.consumed ?: partial.consumed)
        return checkEvent(
            title = title,
            start = time?.start,
            day = partial.day,
            dayPart = partial.dayPart,
            nowMs = nowMs,
            zone = zone,
            alternative = time?.alternative,
        )
    }

    /**
     * ⚠⚠ **A command's shape names a device, whatever the device is called** (§25.14). A device's
     * name is the user's, so no noun list covers it: "turn on the bulb", "switch off the fan" and
     * "dim the desk bulb to 30 percent" carry no word from [DEVICE_WORDS], and planned as reads
     * they became a file search for "bulb". The shape is the verb opening the request:
     * "turn"/"switch" with exactly one of on/off, "dim"/"brighten", or "set" with a level heard
     * ("set a reminder" is not a device). ⚠ "put" stays out: "put on some music" is no device.
     */
    private fun commandsADevice(words: List<String>): Boolean {
        val opened = words.dropWhile { it in COMMAND_LEAD_INS }
        return when (opened.firstOrNull()) {
            "turn", "switch" -> opened.any { it in TURN_ON_WORDS } != opened.any { it in TURN_OFF_WORDS }
            "dim", "brighten" -> true
            "set" -> levelOf(opened) != null
            else -> false
        }
    }

    /**
     * ⚠⚠ **A run verb opening the request names a routine, whatever the routine is called** — the
     * routine twin of [commandsADevice] (§25.15). A routine's name is the user's: "run evening
     * lights" carries no word from [ROUTINE_WORDS], and its "lights" made it a device command that
     * could only ask "on or off?". ⚠ Device nouns do not veto it (routine names are full of them);
     * any other source's noun does, so "start a workout" and "run the photo backup" keep their
     * reading. ⚠ Something must be left to name: "run yesterday" is a question about running.
     * ⚠⚠ The verb must stand **outside** a quoted phrase: `"Run Lola Run"` is a file's name, and
     * this arm runs ahead of the quoted one (Codex review). `run "evening lights"` still runs.
     */
    private fun commandsARoutine(words: List<String>, utterance: String, quoted: String?): Boolean {
        if (quoted != null) {
            val head = tokenize(utterance.substring(0, utterance.indexOfFirst { it == '"' || it == '“' }))
            if (head.dropWhile { it in COMMAND_LEAD_INS }.firstOrNull() !in RUN_VERBS) return false
        }
        val opened = words.dropWhile { it in COMMAND_LEAD_INS }
        if (opened.firstOrNull() !in RUN_VERBS) return false
        val rest = opened.drop(1)
        if (rest.any { it in ROUTINE_VETO_WORDS }) return false
        return leftoverText(rest) != null
    }

    /** The nouns that name another source — a run verb before one of these is not a routine. */
    private val ROUTINE_VETO_WORDS by lazy {
        FITNESS_WORDS + PHOTO_WORDS + FILE_WORDS + PLACE_WORDS + CALENDAR_READ_WORDS + CREATE_EVENT_WORDS
    }

    /**
     * The command without its opening lead-ins, so "hey mia turn on the bulb" names "bulb" and not
     * "hey mia bulb" — the lead-ins [commandsADevice] and [commandsARoutine] skip are no part of a
     * name either (Codex review, §25.15).
     */
    private fun commandWords(words: List<String>): List<String> =
        words.dropWhile { it in COMMAND_LEAD_INS }.ifEmpty { words }

    /** Polite lead-ins a command may open with before its verb. */
    private val COMMAND_LEAD_INS = setOf("please", "can", "could", "would", "will", "you", "hey", "mia", "ok", "okay")

    private fun opensWithCreateVerb(words: List<String>): Boolean =
        words.dropWhile { it in COMMAND_LEAD_INS }.firstOrNull() in CREATE_EVENT_WORDS

    /**
     * The frame's checks, in frame order (`MiaFrames.SAVE_EVENT`): the title, then the start. The
     * first one that fails is the one asked for (CL-D1), so a reply re-enters here and may meet
     * the next.
     */
    private fun checkEvent(
        title: String?,
        start: LocalDateTime?,
        day: LocalDate?,
        dayPart: String?,
        nowMs: Long,
        zone: TimeZone,
        alternative: LocalDateTime? = null,
    ): QueryPlan {
        val now = Instant.fromEpochMilliseconds(nowMs).toLocalDateTime(zone)
        val heard = buildMap<String, Any> {
            title?.let { put(SaveEvent.Params.TITLE, it) }
            start?.let { put(SaveEvent.Params.START_LOCAL, it) }
        }
        fun clarify(param: String, reason: ClarifyReason, question: String, choices: List<Choice>, rejected: LocalDateTime? = null) =
            QueryPlan.Clarify(
                op = SaveEvent.ID,
                heard = heard,
                param = param,
                reason = reason,
                choices = choices,
                day = day,
                dayPart = dayPart,
                rejected = rejected,
                explanation = question,
            )

        if (title == null) {
            return clarify(SaveEvent.Params.TITLE, ClarifyReason.MISSING, "What should I call it?", emptyList())
        }
        if (start == null) {
            return clarify(
                SaveEvent.Params.START_LOCAL,
                ClarifyReason.MISSING,
                startQuestion(day, dayPart, now.date),
                startChoices(day ?: now.date, dayPart, now),
            )
        }
        // ⚠⚠ A start that has already passed is INVALID, not a row to write. At noon, "add a
        // meeting at 10" means tomorrow or tonight, never 10:00 today.
        if (start < now) {
            return clarify(
                SaveEvent.Params.START_LOCAL,
                ClarifyReason.INVALID,
                "${clock(start)} has passed today. When should it be?",
                pastChoices(start, now),
                rejected = start,
            )
        }
        return QueryPlan.CreateEvent(
            title = title,
            startLocal = start,
            explanation = "Add “$title” to your calendar",
            // ⚠ Never one that has passed: "20:00 instead?" at 21:00 offers a row in the past.
            alternativeStart = alternative?.takeIf { it > now },
        )
    }

    /**
     * Fills [clarify]'s param from a reply and checks the command again (`mia-query-layer.md` §25,
     * CL-D5). The result is the completed command, or the next clarification.
     *
     * ⚠⚠ `null` when the reply does not parse as the param. The caller then plans the reply as a
     * new question, so "actually, what's on tomorrow" is answered rather than asked again.
     */
    /**
     * "never mind": the user is declining, not asking something new. While Mia's question is open
     * the reply path closes it (§25.13); with nothing open, [plan] answers [DISMISSED_TEXT] (§28).
     *
     * ⚠⚠ The whole reply, never a word in it: "no, at 9" answers the question, and "cancel my
     * dentist" is a request. Found on the first phone pass (§25.13): "never mind" fell through to
     * the catch-all and searched file names for it.
     */
    fun isDismissal(reply: String): Boolean =
        tokenize(reply).joinToString(" ").replace('’', '\'') in DISMISSALS

    /** What a dismissal with nothing open is answered with (§28). */
    const val DISMISSED_TEXT = "OK."

    private val DISMISSALS = setOf(
        "never mind", "nevermind", "cancel", "forget it", "no", "nope", "no thanks", "stop",
        "skip", "leave it", "don't", "dont", "not now",
    )

    fun answerClarification(clarify: QueryPlan.Clarify, reply: String, nowMs: Long, zone: TimeZone): QueryPlan? {
        if (clarify.op != SaveEvent.ID) return null
        val title = clarify.heard[SaveEvent.Params.TITLE] as? String
        val start = clarify.heard[SaveEvent.Params.START_LOCAL] as? LocalDateTime
        return when (clarify.param) {
            SaveEvent.Params.TITLE -> {
                val given = reply.trim().takeIf { it.length >= MIN_TEXT_LENGTH } ?: return null
                checkEvent(given, start, clarify.day, clarify.dayPart, nowMs, zone)
            }
            SaveEvent.Params.START_LOCAL -> {
                val words = tokenize(reply)
                if (words.isEmpty()) return null
                val given = EventTimeGrammar.resolveReplyTime(words, clarify.day, clarify.dayPart, nowMs, zone)
                    ?: return null
                checkEvent(title, given.start, given.start.date, dayPart = null, nowMs = nowMs, zone = zone, alternative = given.alternative)
            }
            else -> null
        }
    }

    /**
     * What a reply to a *which one?* question picks (`mia-query-layer.md` §25, CL-3): one
     * candidate, or fewer of them to ask about again.
     */
    sealed interface Pick {
        data class One(val choice: Choice) : Pick
        data class Fewer(val clarify: QueryPlan.Clarify) : Pick
    }

    /**
     * Reads a reply to an entity-reference clarification **only against the candidates offered**
     * (CL-D2), never against the realm: a chip's canonical reply, a name, a part of a name only one
     * candidate has ("spot"), or an ordinal ("the second one").
     *
     * ⚠⚠ The reply must be a candidate and nothing else, the rule `resolveReply` has for a time.
     * `null` means it is not, and the caller plans it as a new question. A part that fits several
     * candidates ("kitchen") asks again with just those ([Pick.Fewer]), so the user is never
     * answered with a guess between them.
     */
    fun answerCandidate(clarify: QueryPlan.Clarify, reply: String): Pick? {
        val raw = reply.trim()
        clarify.choices.firstOrNull { it.reply == raw }?.let { return Pick.One(it) }
        val words = tokenize(raw).filterNot { it in CANDIDATE_FILLERS }
        if (words.isEmpty()) return null
        ordinal(words, clarify.choices.size)?.let { return Pick.One(clarify.choices[it]) }
        val text = words.joinToString(" ")
        // ⚠ Both sides normalised the same way: typing an offered label verbatim ("Lamp (Bedroom)")
        // must match it, and the reply loses its punctuation to `tokenize` (Codex review).
        val exact = clarify.choices.filter { candidateKey(it.label) == text }
        val fits = exact.ifEmpty { clarify.choices.filter { text in candidateKey(it.label) } }
        // ⚠⚠ More than one fits, even exactly (two routines may share a name): ask again with those,
        // never pick the first. The card would show the same name either way, so the user could
        // not see the wrong one being chosen (Codex review).
        return when (fits.size) {
            0 -> null
            1 -> Pick.One(fits.single())
            else -> Pick.Fewer(clarify.copy(choices = fits))
        }
    }

    /** A label as a reply would read it: tokenised, without the fillers. */
    private fun candidateKey(label: String): String =
        tokenize(label).filterNot { it in CANDIDATE_FILLERS }.joinToString(" ")

    private val CANDIDATE_FILLERS = setOf(
        "the", "one", "please", "that", "this", "i", "mean", "meant", "its", "it's", "ok", "okay",
        "number", "oh", "um", "uh",
    ).withCurlyApostrophes()

    private fun ordinal(words: List<String>, count: Int): Int? {
        val index = when (words.singleOrNull()) {
            "first", "1", "1st" -> 0
            "second", "2", "2nd" -> 1
            "third", "3", "3rd" -> 2
            "fourth", "4", "4th" -> 3
            "last" -> count - 1
            else -> return null
        }
        return index.takeIf { it in 0 until count }
    }

    /** *"What time tomorrow?"*, *"What time this evening?"*, *"When should it start?"* */
    private fun startQuestion(day: LocalDate?, dayPart: String?, today: LocalDate): String {
        val onDay = when (day) {
            null -> null
            today -> "today"
            today.plus(DatePeriod(days = 1)) -> "tomorrow"
            else -> "on " + day.dayOfWeek.name.lowercase().replaceFirstChar { it.uppercase() }
        }
        return when {
            dayPart == "tonight" -> "What time tonight?"
            dayPart != null && (day == null || day == today) -> "What time this $dayPart?"
            dayPart != null -> "What time $onDay $dayPart?"
            onDay != null -> "What time $onDay?"
            else -> "When should it start?"
        }
    }

    /**
     * Representative starts for a day, or inside the part of day heard (CL-Q1: constants until
     * anyone wants them changed). ⚠ A start already past is never offered.
     */
    private fun startChoices(day: LocalDate, dayPart: String?, now: LocalDateTime): List<Choice> {
        val hours: List<Pair<String?, Int>> = when (dayPart) {
            null -> listOf("Morning" to 9, "Afternoon" to 14, "Evening" to 19)
            "morning" -> listOf(null to 8, null to 9, null to 10)
            "afternoon" -> listOf(null to 13, null to 14, null to 15)
            "evening" -> listOf(null to 18, null to 19, null to 20)
            else -> listOf(null to 20, null to 21, null to 22)
        }
        return hours.map { (name, hour) -> name to LocalDateTime(day.year, day.month, day.day, hour, 0) }
            .filter { (_, at) -> at > now }
            .map { (name, at) -> Choice(label = listOfNotNull(name, clock(at)).joinToString(" "), reply = at.toString()) }
    }

    /** For a start that has passed: the same time tomorrow, or the evening hour today if it is still ahead. */
    private fun pastChoices(start: LocalDateTime, now: LocalDateTime): List<Choice> {
        val tomorrow = start.date.plus(DatePeriod(days = 1))
        val nextDay = LocalDateTime(tomorrow.year, tomorrow.month, tomorrow.day, start.hour, start.minute)
        val evening = start.hour.takeIf { it in 1..11 }?.let {
            LocalDateTime(start.date.year, start.date.month, start.date.day, it + 12, start.minute)
        }?.takeIf { it > now }
        return listOfNotNull(
            Choice(label = "Tomorrow ${clock(nextDay)}", reply = nextDay.toString()),
            evening?.let { Choice(label = "Today ${clock(it)}", reply = it.toString()) },
        )
    }

    private fun clock(at: LocalDateTime): String =
        "${at.hour.toString().padStart(2, '0')}:${at.minute.toString().padStart(2, '0')}"

    /**
     * What is left once the request verb and the time expression the grammar consumed are removed.
     *
     * ⚠⚠ Only the CONSUMED positions, never "anything that looks like time": "lunch at five
     * guys", "one on one with tom" and "book club" are title because the grammar did not read
     * them as time. Stripping by word list cost every one of them a word.
     *
     * ⚠⚠ Deliberately does **not** strip [STOP_WORDS]. A search *query* wants filler removed;
     * a *title* is free text the user will read back — "lunch with anna" must not become
     * "lunch anna". The two look like the same operation and are not.
     */
    private fun eventTitle(words: List<String>, cased: List<String>, consumed: Set<Int>): String? {
        // ⚠ The first request verb only: "add book club tomorrow at 7" keeps its "book".
        val verb = words.indexOfFirst { it in CREATE_EVENT_WORDS }
        // ⚠⚠ Politeness only BEFORE the verb: "please add a dentist appointment" drops its
        // "please", but "add Can we talk tomorrow" keeps its "Can" (Codex review). Matched as a
        // title-prefix word it could not tell the two apart.
        val kept = words.indices.filter { it != verb && it !in consumed && !(it < verb && words[it] in POLITE_LEAD_INS) }
        // ⚠ The request's own scaffolding at the front: "remind me to call mum", "add an event
        // dentist", "schedule a call". Only while something is left, so "add a meeting at 10"
        // stays "meeting".
        var start = 0
        while (start < kept.size - 1 && words[kept[start]] in TITLE_SCAFFOLD) start++
        // ⚠⚠ Matched on the lowercased words, written from the user's own: the title is what the
        // card shows and the calendar keeps, so "dinner with Anna" must not become "… anna".
        return kept.drop(start).joinToString(" ") { cased[it] }.trim().takeIf { it.length >= MIN_TEXT_LENGTH }
    }

    private val TITLE_SCAFFOLD = setOf("me", "to", "a", "an", "event", "appointment", "reminder")

    // ⚠ "please" / "can you": politeness before the request verb is not title ("please add a
    // dentist appointment" was stored as "please a dentist appointment", §25.13).
    private val POLITE_LEAD_INS = setOf("please", "can", "could", "would", "will", "you")

    private fun findDevices(text: String) = QueryPlan.FindDevices(
        text = text,
        limit = DEFAULT_LIMIT,
        explanation = if (text.isEmpty()) {
            "Checked your smart-home devices"
        } else {
            "Checked your smart-home devices matching “$text”"
        },
    )

    /**
     * "What is on my calendar tomorrow" (§15).
     *
     * ⚠⚠ **The default is named, not silent.** An utterance with no time word resolves to *today*
     * and the explanation says so — "Looked at your calendar for **today**" — because a default the
     * user cannot see is indistinguishable from a wrong answer. Track A's §12.2 made the same call
     * for the place it searched around.
     */
    private fun queryCalendar(words: List<String>, nowMs: Long, zone: TimeZone): QueryPlan {
        // ⚠⚠ A past the agenda grammar cannot place is refused by name, never answered about other
        // dates: "what was on my calendar a week ago" is not this week, and not today.
        if (AgendaTimeGrammar.namesAnUnplaceablePast(words)) {
            return QueryPlan.NoMatch(
                "I can look at your calendar for a day, a week or a weekend. Try “what was on my calendar last week”."
            )
        }
        val window = AgendaTimeGrammar.resolve(words, nowMs, zone)
            ?: AgendaTimeGrammar.today(
                Instant.fromEpochMilliseconds(nowMs).toLocalDateTime(zone).date
            )

        return QueryPlan.QueryCalendar(
            window = window,
            limit = DEFAULT_LIMIT,
            explanation = "Looked at your calendar for ${window.label}",
        )
    }

    private fun findWorkouts(window: TimeWindow?, nowMs: Long): QueryPlan.FindWorkouts {
        val resolved = window ?: TimeWindow.everything(nowMs)
        return QueryPlan.FindWorkouts(
            window = resolved,
            limit = DEFAULT_LIMIT,
            explanation = if (window == null) {
                "Looked through your workouts"
            } else {
                "Looked through your workouts from ${resolved.label}"
            },
        )
    }

    /**
     * The place an utterance anchors to, or `null`.
     *
     * ⚠ Requires an explicit anchor word ([PLACE_ANCHORS]). A bare leftover is a
     * *name* search — "photos beach" means files called beach, not photos taken at a place
     * called beach — and guessing between the two is the confidently-wrong failure MQ-D4 exists
     * to avoid.
     */
    private fun placeAnchor(words: List<String>): String? {
        val at = words.indexOfLast { it in PLACE_ANCHORS }
        if (at < 0) return null
        val rest = words.drop(at + 1)
            .filterNot { it in STOP_WORDS || TimeGrammar.isTimeWord(it) }
            .joinToString(" ")
            .trim()
        return rest.takeIf { it.length >= MIN_TEXT_LENGTH }
    }

    /**
     * What follows "of", or `null`.
     *
     * ⚠ "of" is in [STOP_WORDS] so it never survives into a *name* search — this reads the raw
     * word list, before that stripping, which is why the two do not conflict.
     */
    /**
     * What follows "like" / "showing" / "resembling", or `null` (MQ-4).
     *
     * ⚠ Unlike [contentAnchor] the residue is kept nearly whole — only the anchor's own stop words
     * are dropped. A semantic query is a *description*, so trimming it to keywords would throw away
     * exactly the phrasing that makes it worth more than a label: "a sunset over water" and
     * "sunset water" are not the same question.
     */
    private fun likeAnchor(words: List<String>): String? {
        val at = words.indexOfLast { it in LIKE_ANCHORS }
        if (at < 0) return null
        val rest = words.drop(at + 1)
            .filterNot { TimeGrammar.isTimeWord(it) }
            .joinToString(" ")
            .trim()
        return rest.takeIf { it.length >= MIN_TEXT_LENGTH }
    }

    private fun contentAnchor(words: List<String>): String? {
        val at = words.indexOfLast { it == CONTENT_ANCHOR }
        if (at < 0) return null
        val rest = words.drop(at + 1)
            .filterNot { it in STOP_WORDS || TimeGrammar.isTimeWord(it) || it in PLACE_ANCHORS }
            .joinToString(" ")
            .trim()
        return rest.takeIf { it.length >= MIN_TEXT_LENGTH }
    }

    /** What a contents question asks for; [text] is `null` when the verb was followed by nothing. */
    private class ContentsSlot(val text: String?)

    /**
     * A contents question's phrase, or `null` when the sentence is not one (CS-D9).
     *
     * ⚠ The verb is looked for **outside** any quoted phrase, so `find the file called "she says
     * hi"` stays a name search; a quoted phrase *after* the verb is the text, verbatim. ⚠ The
     * residue keeps its words, short ones included: whether a phrase is long enough is the index's
     * call (`queryTooShort`), and Mia says so rather than guessing a threshold of its own.
     */
    private fun contentsAnchor(utterance: String, quoted: String?): ContentsSlot? {
        // ⚠ The quoted phrase WITH its quote marks: replacing the bare phrase would replace its
        // first occurrence anywhere — `which file says "file"` would lose its file noun.
        val bare = if (quoted == null) utterance else replaceQuoted(utterance, quoted)
        val words = tokenize(bare)
        val file = words.indexOfFirst { it in FILE_WORDS }
        if (file < 0) return null
        val at = (file + 1 until words.size).firstOrNull { i ->
            words[i] in CONTAINS_ANCHORS || (words[i] in PAST_ANCHORS && words.getOrNull(i - 1) in RELATIVE_PRONOUNS)
        } ?: return null
        // "documents whose NAME contains invoice" is a name search, as it always was.
        if ((file + 1 until at).any { words[it] in NAME_WORDS }) return null
        val after = words.drop(at + 1)
        if (quoted != null && QUOTED_PLACEHOLDER in after) return ContentsSlot(quoted)
        // ⚠ Time words are the window's, not the text's: "mentions the lease from last week".
        val text = after
            .filterNot { it in CONTENTS_FILLER || it == QUOTED_PLACEHOLDER || TimeGrammar.isTimeWord(it) }
            .joinToString(" ")
            .trim()
        return ContentsSlot(text.ifEmpty { null })
    }

    /** [utterance] with the quoted phrase, quote marks included, replaced by the placeholder. */
    private fun replaceQuoted(utterance: String, quoted: String): String {
        for ((open, close) in QUOTE_PAIRS) {
            val marked = open + quoted + close
            if (marked in utterance) return utterance.replaceFirst(marked, " $QUOTED_PLACEHOLDER ")
        }
        return utterance.replaceFirst(quoted, " $QUOTED_PLACEHOLDER ")
    }

    private val QUOTE_PAIRS = listOf("\"" to "\"", "“" to "”", "„" to "“", "'" to "'", "‘" to "’", "«" to "»", "»" to "«")

    /**
     * Whether a write verb comes BEFORE the file noun — "tomorrow at 9 remind me to sign the
     * document that says lease", "turn on the lamp the document says is broken". Such a sentence
     * is a write about a document, not a question about one, and goes to the write arms; a write
     * word AFTER the file noun ("which document mentions the schedule") is part of the text.
     */
    private fun opensWithAWriteVerb(words: List<String>): Boolean {
        val file = words.indexOfFirst { it in FILE_WORDS }.let { if (it < 0) words.size else it }
        return (0 until file).any { i ->
            val w = words[i]
            w in CREATE_EVENT_WORDS || w in RUN_VERBS || w in ACTION_VERBS || w in LEVEL_VERBS
        }
    }

    /**
     * The spend question (A4), or `null` when the sentence is not one. ⚠ Matched on the whole
     * sentence, never on a word: "pay" or "cost" alone is too common to route on.
     *
     * A span (`core-chain-aggregates.md` §4.6) is read only as a **run of time words at the end of
     * the thing** — "coffee last month" — and becomes the window documents are filtered by. ⚠⚠ Every
     * other place a time word can stand is refused, never guessed, because a wrong span is a wrong
     * total said confidently:
     *  - a time word inside the thing ("spring water", "sat nav", "the may festival") — quote it;
     *  - "since" / "seit": the grammar has no open-ended span, and reading "since March" as March
     *    would answer a smaller question;
     *  - a German span in an English question; a German question reads its own spans with
     *    [GermanTimeGrammar] ([germanSpendQuestion]).
     */
    private fun spendQuestion(utterance: String, quoted: String?, nowMs: Long, zone: TimeZone): QueryPlan? {
        val sentence = utterance.trim().trimEnd('?', '!', '.', ' ').lowercase()
        val (pattern, match) = SPEND_QUESTIONS.firstNotNullOfOrNull { p -> p.regex.matchEntire(sentence)?.let { p to it } } ?: return null
        val unquoted = if (quoted == null) sentence else replaceQuoted(sentence, quoted.lowercase())
        val tokens = tokenize(unquoted)
        if (tokens.any { it in OPEN_SPAN_WORDS }) {
            return QueryPlan.NoMatch(
                "I can add up a month, a week or a year, but not \u201Csince\u201D a date yet \u2014 ask for one span.",
                final = true,
            )
        }
        if (pattern.german) {
            // ⚠ The quoted thing is one placeholder token, so no word inside it is read as a span.
            val groups = (if (quoted == null) match else pattern.regex.matchEntire(unquoted.trim()) ?: match).groupValues
            return germanSpendQuestion(groups, pattern, quoted, nowMs, zone)
        }
        val raw = match.groupValues[pattern.thing]
        if (tokens.any { it in GERMAN_TIME_WORDS }) {
            return QueryPlan.NoMatch(
                "I can't read a time span in a German question yet \u2014 ask without it, or in English: " +
                    "\u201Chow much did I spend on Kaffee last month\u201D.",
                final = true,
            )
        }
        if (quoted != null) {
            // ⚠ The thing is quoted, so a time word outside the quotes can only be the span.
            return sumPaid(quoted.trim(), window = TimeGrammar.resolve(tokens, nowMs, zone))
        }
        val words = raw.split(' ')
            .filter { it.isNotBlank() }
            .dropWhile { it in SPEND_LEADING_FILLER }
            .dropLastWhile { it in SPEND_TRAILING_FILLER }
            .map { it.trim('"', '“', '”', '„', '\'') }
            .filter { it.isNotEmpty() }
        if (words.isEmpty()) {
            return QueryPlan.NoMatch("What should I add up? Try \u201Chow much did I pay for marmalade\u201D.", final = true)
        }
        val firstTime = words.indexOfFirst { isSpanWord(it) }
        if (firstTime < 0) return sumPaid(words.joinToString(" "), window = null)
        // The span starts at its first time word, with the little words that tie it on ("in", "last").
        var start = firstTime
        while (start > 0 && words[start - 1] in SPEND_TIME_FILLER) start--
        val span = words.drop(start)
        val window = if (start > 0 && span.all { isSpanWord(it) || it in SPEND_TIME_FILLER }) {
            TimeGrammar.resolve(span, nowMs, zone)
        } else {
            null
        }
        if (window == null) {
            return QueryPlan.NoMatch(
                "I'm not sure whether \u201C${words.joinToString(" ")}\u201D names a time or a thing. If it is all the " +
                    "thing, put it in quotes: how much did I pay for \u201Csummer camp\u201D.",
                final = true,
            )
        }
        return sumPaid(words.take(start).joinToString(" "), window)
    }

    private fun isSpanWord(word: String) = TimeGrammar.isTimeWord(word) || (word.length == 4 && word.all { it.isDigit() })

    /**
     * A German spend question (`core-chain-aggregates.md` §4.8). A span may stand in three places:
     * before "für" ("wie viel habe ich **im März** für Kaffee ausgegeben"), at the end of the thing
     * ("für Kaffee **im März**") or after the verb ("… ausgegeben **letzten Monat**").
     *
     * ⚠⚠ The same refusals as English, never a guess: a span [GermanTimeGrammar] cannot read whole,
     * two spans, or a time word left inside the thing — each is refused, because dropping it would
     * answer over all time.
     */
    private fun germanSpendQuestion(
        groups: List<String>,
        pattern: SpendPattern,
        quoted: String?,
        nowMs: Long,
        zone: TimeZone,
    ): QueryPlan {
        fun wordsOf(group: Int?) = group?.let { groups.getOrNull(it) }.orEmpty()
            .split(' ').map { it.trim('"', '“', '”', '„', '\'') }.filter { it.isNotEmpty() }
        fun unreadable(words: List<String>) = QueryPlan.NoMatch(
            "I can't read \u201C${words.joinToString(" ")}\u201D in that question \u2014 ask with just the thing and a " +
                "month, a week or a year: \u201Cwie viel habe ich im März für Kaffee ausgegeben\u201D.",
            final = true,
        )
        val spans = ArrayList<List<String>>()
        // ⚠⚠ Before "für" and after the verb: nothing but filler and one span read whole. A word the
        // grammar does not know is refused, never skipped — "heuer" or "am Wochenende" skipped is a
        // total over all time. ⚠ Each place is refused on its own, so a span in the other is never
        // mistaken for "two spans".
        for (group in listOf(pattern.slot, pattern.tail)) {
            val words = wordsOf(group).filterNot { it in GERMAN_SPEND_FILLER }
            if (words.isEmpty()) continue
            if (GermanTimeGrammar.canonical(words) == null) return unreadable(words)
            spans += words
        }
        var thing = wordsOf(pattern.thing)
            .dropWhile { it in SPEND_LEADING_FILLER }
            .dropLastWhile { it in SPEND_TRAILING_FILLER }
        // The longest run of words at the end of the thing that is a span, leaving the thing a word.
        (1 until thing.size).firstOrNull { GermanTimeGrammar.canonical(thing.drop(it)) != null }?.let { start ->
            spans += thing.drop(start)
            thing = thing.take(start)
        }
        // ⚠ The quoted thing is one placeholder token, never a time word: quoting is the way out. And
        // a thing ending in a word that leads into a span ("Kaffee im Laufe") lost that span's head.
        if (thing.any { GermanTimeGrammar.isTimeWord(it) || isSpanWord(it) } || thing.lastOrNull() in GERMAN_SPAN_LEAD_INS) {
            return QueryPlan.NoMatch(
                "I'm not sure whether \u201C${thing.joinToString(" ")}\u201D names a time or a thing. If it is all the " +
                    "thing, put it in quotes: wie viel habe ich für \u201CSommerfest\u201D ausgegeben.",
                final = true,
            )
        }
        if (spans.size > 1) {
            return QueryPlan.NoMatch("That names two spans of time \u2014 ask for one.", final = true)
        }
        val text = thing.joinToString(" ") { if (it == QUOTED_PLACEHOLDER && quoted != null) quoted.trim() else it }.trim()
        if (text.isEmpty()) {
            return QueryPlan.NoMatch("What should I add up? Try \u201Cwie viel habe ich für Marmelade bezahlt\u201D.", final = true)
        }
        val window = spans.singleOrNull()?.let { GermanTimeGrammar.resolve(it, nowMs, zone) ?: return unreadable(it) }
        return sumPaid(text, window)
    }

    private fun sumPaid(thing: String, window: TimeWindow?): QueryPlan = QueryPlan.SumPaid(
        text = thing,
        // ⚠ Says where the numbers come from: the amounts the documents mention, not a bank.
        explanation = "Added up the amounts your documents mention for \u201C$thing\u201D" + (window?.let { " (${it.label})" } ?: ""),
        window = window,
    )

    private fun findFilesContaining(text: String) = QueryPlan.FindFilesContaining(
        text = text,
        limit = DEFAULT_LIMIT,
        // ⚠ Says "mention", never "named": the rows are about to arrive with a passage under each,
        // and the explanation is what tells the user this searched inside the documents on THIS
        // device's index rather than their names across the realm.
        explanation = "Searched inside your documents for “$text”",
    )

    private fun findPhotosLike(text: String) = QueryPlan.FindPhotosLike(
        text = text,
        limit = DEFAULT_LIMIT,
        // ⚠ Says "look like", never "of": the user is about to be shown ranked guesses rather than
        // rows that carry the word they typed, and the explanation is the only thing that sets
        // their expectation before the results land.
        explanation = "Photos that look like “$text”.",
    )

    /**
     * "cats" → "cat", "boxes" → "box", on the last word only, **by truncation only**.
     *
     * ⚠⚠ Truncation is what keeps every old match: the result is a prefix of the original phrase,
     * so any label that contains the original still contains it, and the search (a substring
     * match) finds strictly more. A rewrite would not: "puppies" → "puppy" loses a stored
     * "puppies" label, and "James Davies" → "james davy" loses a named face. So "-ies" is left
     * alone, and irregular plurals ("mice", "children") pass through.
     */
    private fun singular(text: String): String {
        val words = text.split(' ')
        val last = words.last()
        val one = when {
            last.endsWith("ies") -> last
            last.length > 4 && listOf("ses", "xes", "zes", "ches", "shes").any { last.endsWith(it) } ->
                last.dropLast(2)
            last.length > 3 && last.endsWith("s") && listOf("ss", "us", "is").none { last.endsWith(it) } ->
                last.dropLast(1)
            else -> last
        }
        return (words.dropLast(1) + one).joinToString(" ")
    }

    private fun findPhotosOfLabel(raw: String) = singular(raw).let { text -> QueryPlan.FindPhotosOfLabel(
        text = text,
        limit = DEFAULT_LIMIT,
        explanation = "Searched your photos for “$text”",
    ) }

    private fun findPhotosAtPlace(text: String) = QueryPlan.FindPhotosAtPlace(
        text = text,
        limit = DEFAULT_LIMIT,
        explanation = "Searched your photos taken around “$text”",
    )

    private fun recallAtPlace(text: String, latest: Boolean) = QueryPlan.RecallAtPlace(
        text = text,
        // ⚠ One row when the question is "when", because "when were you last there" has exactly
        // one true answer and a list of five would be answering "when have you been there".
        limit = if (latest) 1 else DEFAULT_LIMIT,
        latestOnly = latest,
        explanation = if (latest) "Looked for the last time you were at “$text”"
        else "Looked at what you did at “$text”",
    )

    private fun findPlaces(text: String) = QueryPlan.FindPlaces(
        text = text,
        limit = DEFAULT_LIMIT,
        explanation = "Searched the places you have been for “$text”",
    )

    private fun recallMoments(window: TimeWindow) = QueryPlan.RecallMoments(
        window = window,
        limit = DEFAULT_LIMIT,
        explanation = "Looked at what you did ${window.label}",
    )

    private fun findFilesNamed(text: String, viaCatchAll: Boolean = false) =
        QueryPlan.FindFilesNamed(
            text = text,
            limit = DEFAULT_LIMIT,
            explanation = "Searched your files for names containing “$text”",
            viaCatchAll = viaCatchAll,
        )

    private fun findPhotos(window: TimeWindow?, nowMs: Long): QueryPlan.FindPhotos {
        val resolved = window ?: TimeWindow.everything(nowMs)
        return QueryPlan.FindPhotos(
            window = resolved,
            limit = DEFAULT_LIMIT,
            explanation = if (window == null) {
                "Searched your files for photos"
            } else {
                // Naming the resolved range is what makes a hemisphere- or
                // calendar-dependent word correctable instead of silently wrong.
                "Searched your files for photos from ${resolved.label}"
            },
        )
    }

    private fun noMatchTimeOnFiles(window: TimeWindow) = QueryPlan.NoMatch(
        "I can only search files by name, not by date yet, " +
            "though I can find photos from ${window.label}."
    )

    private fun noMatch() = QueryPlan.NoMatch(CAPABILITIES)

    // ⚠⚠ Three sentences on one pattern, each naming (a) the thing that is not available, (b)
    // that THIS DEVICE and not the request is the reason, and (c) the read that does work.
    // "This device" rather than a platform name: the planner is common code, and the same
    // runtime is an iPad's.
    // ⚠ [CAPABILITIES] needs no twin — it has never listed an action.
    private const val WITHHELD_DEVICE =
        "I can't switch anything on or off from this device yet. Here I can only look things " +
            "up. I can tell you what state something is in: “is the kitchen light on”."

    private const val WITHHELD_ROUTINE =
        "I can't run routines from this device yet. Here I can only look things up."

    private const val WITHHELD_EVENT =
        "I can't add anything to your calendar from this device yet. Here I can only look " +
            "things up. I can tell you what is already there: “what's on my calendar tomorrow”."

    /**
     * ⚠ Says what Mia *can* do rather than apologising. A no-match that teaches the
     * grammar is the difference between a closed intent set that feels small and one
     * that feels broken.
     */
    private const val CAPABILITIES =
        "I can find photos from a time you name (“photos from last summer”), files by name " +
            "(“find the invoice”), what you did on a day (“last Saturday”), places you have " +
            "been (“where was that café Blue Bottle”), documents by what they say (“which " +
            "file mentions the marmalade order”), your workouts (“how far did I run " +
            "this week”), and the state of your smart-home devices (“is the kitchen light on”)."

    private fun tokenize(utterance: String): List<String> =
        utterance.lowercase()
            .split(' ', '\t', '\n', '\r', ',', ';', '?', '!')
            .map { it.trim('.', '\'', '’', '"', '“', '”', '(', ')') }
            .filter { it.isNotEmpty() }

    /**
     * [tokenize] without the lowercasing: the same tokens at the same positions, in the user's own
     * case. Falls back to [words] in the rare case lowercasing changed where a token splits.
     */
    private fun casedTokens(utterance: String, words: List<String>): List<String> {
        val cased = utterance
            .split(' ', '\t', '\n', '\r', ',', ';', '?', '!')
            .map { it.trim('.', '\'', '’', '"', '“', '”', '(', ')') }
            .filter { it.isNotEmpty() }
        return if (cased.size == words.size && cased.indices.all { cased[it].lowercase() == words[it] }) cased else words
    }

    /** The contents of the first `"…"` or `“…”` pair, if the user quoted anything. */
    private fun quotedPhrase(utterance: String): String? {
        val open = utterance.indexOfFirst { it in QUOTE_CLOSERS }
        if (open < 0) return null
        // ⚠ German quotes open low and close high, „so“: the “ is the CLOSING mark there, and
        // reading it as an opener lost the quote — and with it the way out of a time word.
        val closers = QUOTE_CLOSERS.getValue(utterance[open])
        val close = utterance.drop(open + 1).indexOfFirst { it in closers }
        if (close < 0) return null
        return utterance.substring(open + 1, open + 1 + close).trim().takeIf { it.isNotEmpty() }
    }

    /** Each opening quote mark and the marks that close it. */
    private val QUOTE_CLOSERS: Map<Char, Set<Char>> = mapOf(
        '"' to setOf('"', '”'),
        '“' to setOf('”', '"'),
        '„' to setOf('“', '”', '"'),
    )

    /**
     * What is left once openers, filler and time words are removed — the name fragment
     * the user is really after. `null` when nothing substantial survives, which is what
     * keeps "show me my files" from becoming a search for the empty string.
     */
    /**
     * The device name the user meant, keeping the device noun itself — "kitchen light" is
     * the name on the row, so stripping "light" would search for "kitchen".
     */
    /**
     * A routine utterance is either a request to run one or a request to see them, and — exactly as
     * with devices — the difference is one verb (RE-5).
     *
     * ⚠⚠ Listing is **not** implemented, and this says so rather than falling through to a search
     * that would answer with files. Home's Automations tab is the place that lists them; naming it
     * is more useful than a generic no.
     */
    private fun routineIntent(words: List<String>): QueryPlan {
        if (words.none { it in RUN_VERBS }) {
            return QueryPlan.NoMatch(
                "I can run a routine for you. Try “run my good morning routine”. To see them all, " +
                    "open the Automations tab in Home."
            )
        }

        val text = leftoverText(words, extraStopWords = ROUTINE_WORDS + RUN_VERBS)
            ?: return QueryPlan.NoMatch("Which routine should I run?")

        return QueryPlan.RunRoutine(text = text, explanation = "Run “$text”")
    }

    // ⚠ The kind words stay ("kitchen light" names a light), but the generic noun names nothing:
    // "what devices do I have" searched for a device called "devices" (§25.13).
    private fun deviceText(words: List<String>): String =
        words.filterNot { it in STOP_WORDS || it in GENERIC_DEVICE_NOUNS || TimeGrammar.isTimeWord(it) }
            .joinToString(" ")
            .trim()

    private fun leftoverText(words: List<String>, extraStopWords: Set<String> = emptySet()): String? {
        val remaining = words.filterNot {
            it in STOP_WORDS || it in extraStopWords || TimeGrammar.isTimeWord(it)
        }
        val joined = remaining.joinToString(" ").trim()
        return joined.takeIf { it.length >= MIN_TEXT_LENGTH }
    }


}

/** The spend questions A4 answers. ⚠ Ordered most specific first. */
private val SPEND_QUESTIONS = listOf(
    // ⚠ The object may be missing ("how much did I pay for"): still this question, and the planner
    // asks what to add up rather than letting another arm guess at the sentence.
    SpendPattern(Regex("""how much (?:money )?(?:did|have|had) i (?:pay|paid|spend|spent)(?: in total| altogether)? (?:for|on)(?: (.*))?""")),
    SpendPattern(Regex("""what (?:did|have) i (?:pay|paid|spend|spent) (?:for|on)(?: (.*))?""")),
    SpendPattern(Regex("""how much (?:did|do|does) (.+?) cost(?: me)?(?: in total| altogether)?""")),
    SpendPattern(Regex("""what did (.+?) cost(?: me)?""")),
    // ⚠ No "how much was / were X": it catches "how much were the photos from Paris" and "how much
    // was the weather", and the spend arm runs ahead of every other.
    // ⚠ Up to six words before "für" ("bisher", "im März", "in der letzten Woche"), and a span may
    // follow the verb. ⚠⚠ Every span is read whole by `GermanTimeGrammar` or refused, never dropped.
    SpendPattern(
        Regex("""wie ?viele? (?:geld )?(?:habe|hab) ich ((?:[\p{L}\d.]+ ){0,6}?)(?:für|fuer|fur) (.+?) (?:bezahlt|ausgegeben|gezahlt)(?: (.+))?"""),
        german = true, slot = 1, thing = 2, tail = 3,
    ),
    SpendPattern(
        Regex("""was (?:habe|hab) ich ((?:[\p{L}\d.]+ ){0,6}?)(?:für|fuer|fur) (.+?) (?:bezahlt|ausgegeben|gezahlt)(?: (.+))?"""),
        german = true, slot = 1, thing = 2, tail = 3,
    ),
    // ⚠⚠ "gekostet" REQUIRED: optional, "was hat anna gesagt" was a sum over "anna gesagt".
    SpendPattern(Regex("""(?:was|wie ?viel) (?:hat|haben) (.+?)(?: insgesamt)? gekostet"""), german = true),
    SpendPattern(Regex("""(?:was|wie ?viel) (?:kostete|kosteten) (.+)"""), german = true),
)

/**
 * One spend question's pattern, matched against the WHOLE lowercased sentence, and the groups that
 * hold the thing paid for, the words before "für" ([slot]) and after the verb ([tail]).
 */
private class SpendPattern(
    val regex: Regex,
    val german: Boolean = false,
    val thing: Int = 1,
    val slot: Int? = null,
    val tail: Int? = null,
)

/** Words that only lead into a span; a thing ending in one has had its span cut out from under it. */
private val GERMAN_SPAN_LEAD_INS = setOf(
    "im", "in", "am", "an", "der", "die", "das", "den", "dem", "des", "laufe", "während", "waehrend", "seit", "vor",
    "bis", "von", "ab",
)

/** Words a German spend question may carry around its span that name neither time nor thing. */
private val GERMAN_SPEND_FILLER = setOf("bisher", "insgesamt", "schon", "so", "denn", "eigentlich", "zusammen", "alles", "geld")

/** Words that open the thing paid for but are not it: "for THE marmalade", "für DIE Reparatur". */
private val SPEND_LEADING_FILLER = setOf(
    "the", "a", "an", "my", "our", "all", "der", "die", "das", "den", "dem", "des", "ein", "eine", "einen",
    "meine", "meinen", "mein", "unsere", "unser", "alle",
)

/** Words that tie a span to the thing: "coffee IN march", "coffee THIS week", "coffee LAST month". */
private val SPEND_TIME_FILLER = setOf("in", "on", "during", "this", "last", "past", "previous")

/** An open-ended span the grammar cannot read: refused, never narrowed to its start. */
private val OPEN_SPAN_WORDS = setOf("since", "seit")

/** German span words in an ENGLISH question: refused, never dropped — the English grammar cannot read them. */
private val GERMAN_TIME_WORDS = setOf(
    "januar", "jänner", "februar", "märz", "maerz", "april", "mai", "juni", "juli", "august", "september", "oktober",
    "november", "dezember", "monat", "monats", "woche", "wochen", "jahr", "jahres", "gestern", "heute", "vorgestern",
    "letzten", "letzte", "letztes", "vorigen", "voriges", "diesen", "diesem", "dieses", "diese",
)

private val SPEND_TRAILING_FILLER = setOf("so", "far", "in", "total", "altogether", "insgesamt", "bisher", "overall")
