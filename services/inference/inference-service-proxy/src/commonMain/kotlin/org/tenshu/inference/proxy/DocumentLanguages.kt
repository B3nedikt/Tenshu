package org.tenshu.inference.proxy

/**
 * **The words a language prints on its receipts and invoices** (`core-chain-aggregates.md` §4.7).
 * [AmountRules] and [DocumentDates] build their patterns from every pack in [DocumentLanguages.ALL];
 * nothing in them names a word of any language.
 *
 * Two kinds of word, two sources:
 *  - **Calendar words** — month names — are not written here: [CalendarWords] is generated from the
 *    CLDR data the JDK ships, and `CalendarWordsTest` fails when the JDK knows a month word the
 *    table lacks. [monthExtras] holds only what no CLDR locale prints ("maerz").
 *  - **Document words** — titles, total labels, date labels, the words that make a date or an
 *    amount something else — are written by hand, and each list's name says the rule it feeds.
 *    ⚠ CLDR has none of these; the EN 16931 term names are a reference for what a field is called,
 *    not for how a shop prints it, so a word earns its place by appearing on real documents.
 *
 * **Word syntax** (one convention for every list that becomes a pattern):
 *  - a trailing `*` takes any further letters, for compounds: `liefer*` is "Lieferdatum",
 *    "Lieferung";
 *  - a space takes any run of white space;
 *  - an apostrophe takes `'` or `’`;
 *  - every other character is itself, case-insensitively, and the word never starts or ends inside
 *    another word.
 *
 * ⚠ Bump [AmountRules.VERSION] or [DocumentDates.VERSION] when a pack changes what it finds: the
 * version is in every document's freshness stamp, so every document is read again once.
 */
class DocumentLanguage(
    /** BCP 47. */
    val tag: String,
    /**
     * Also accept every word with its accents removed: French printed in capitals often drops them
     * ("ECHEANCE", "FEVRIER"). ⚠ Never for German, whose unaccented forms are spelled differently
     * ("faellig", not "fallig") and are listed as words of their own.
     */
    val foldAccents: Boolean,

    // ── dates ([DocumentDates]) ───────────────────────────────────────────────────
    /** Month words no CLDR locale prints, lower case. */
    val monthExtras: Map<String, Int> = emptyMap(),
    /** Tier 1: a label that names the issue date ("Rechnungsdatum", "Invoice date"). */
    val issueDateLabels: List<String>,
    /** Tier 2: a bare date label ("Datum"). */
    val plainDateLabels: List<String>,
    /** Tier 3: an order date label ("Bestelldatum"). */
    val orderDateLabels: List<String>,
    /** A word beside a generic date label that makes it some other date ("Delivery date", "date de livraison"). */
    val dateQualifiers: List<String>,
    /**
     * Where a line starts talking about another kind of date: it is cut there ("Zahlbar bis",
     * "échéance"). ⚠ Including a cited law, decree or article — it is cited by its date ("loi n° … du
     * 6 janvier 1978"), and a short document's title area reaches the sentence citing it (measured).
     */
    val notIssueDate: List<String>,
    /**
     * A slash date after this language's own label is day-first: `03/04/2026` is 3 April. ⚠ `false`
     * for English, whose labels are the same in the US (month-first) and everywhere else.
     */
    val slashDayFirst: Boolean,
    /**
     * The language groups thousands with a space (`1 234,56`) — CLDR's grouping separator for French
     * is a narrow no-break space, which PDFs often flatten to a plain one. ⚠ Only where this is
     * true is a plain-space number on a total line read whole: in English or German `Summe 2 199,00`
     * is as likely a count of 2.
     */
    val spaceGroupsDigits: Boolean = false,

    // ── amounts ([AmountRules]) ───────────────────────────────────────────────────
    /** An ordinary invoice or receipt title; it outranks an offer or order the document mentions. */
    val invoiceTitles: List<String>,
    val finalInvoiceTitles: List<String>,
    val installmentInvoiceTitles: List<String>,
    val quoteTitles: List<String>,
    val orderTitles: List<String>,
    /** A word that may follow a title and introduce its number ("Nr.", "n°"). */
    val numberWords: List<String>,
    /** A line that totals the document starts with one of these, lower case. ⚠ "Subtotal" must not. */
    val totalPrefixes: List<String>,
    /** Whole phrases a total line may carry ("of all deliveries and services"), lower case. */
    val totalPhrases: List<String> = emptyList(),
    /** Single words a total line may carry between its label and its amount, lower case. */
    val totalFiller: Set<String>,
    /** A line about money nobody paid: share capital, a fine, statutory recovery costs. */
    val notPaid: List<String>,
    /** A label that makes a bare column number a time, a rate or a count, never a price. */
    val notAPriceLabels: List<String>,
    /** A word that makes the number after it a unit price ("je", "each", "à"). */
    val eachWords: List<String>,
)

object DocumentLanguages {

    val EN = DocumentLanguage(
        tag = "en",
        foldAccents = false,
        issueDateLabels = listOf("invoice date", "date of issue", "issue date", "receipt date", "issued"),
        plainDateLabels = listOf("date"),
        orderDateLabels = listOf("order date"),
        dateQualifiers = listOf("deliver*", "birth*", "travel*", "start*", "end*", "due*", "payment*", "departure*", "arrival*", "print*", "valid*"),
        notIssueDate = listOf(
            "due*", "valid*", "expir*", "period*", "until*", "date of birth", "departure*", "arrival*", "deliver*",
            "act", "law", "regulation*", "directive*",
        ),
        slashDayFirst = false,
        invoiceTitles = listOf("invoice", "tax invoice", "receipt", "sales receipt"),
        finalInvoiceTitles = listOf("final invoice"),
        installmentInvoiceTitles = listOf("installment invoice", "progress invoice", "down payment invoice"),
        quoteTitles = listOf("quotation", "estimate"),
        orderTitles = listOf("order confirmation"),
        numberWords = listOf("no", "number"),
        totalPrefixes = listOf("grand total", "total", "amount due", "balance due", "amount payable"),
        totalPhrases = listOf("of all deliveries and services"),
        totalFiller = setOf("due", "to", "pay", "payable", "amount", "sum", "incl", "gross"),
        notPaid = listOf("share capital", "capital stock", "recovery costs"),
        notAPriceLabels = listOf("time", "date", "rate", "qty", "quantity", "weight", "pieces"),
        eachWords = listOf("each"),
    )

    val DE = DocumentLanguage(
        tag = "de",
        foldAccents = false,
        monthExtras = mapOf("maerz" to 3),
        issueDateLabels = listOf("rechnungsdatum", "belegdatum", "ausstellungsdatum"),
        plainDateLabels = listOf("datum"),
        orderDateLabels = listOf("bestelldatum", "auftragsdatum"),
        dateQualifiers = listOf("liefer*", "geburt*", "reise*", "beginn*", "termin*", "zahlung*", "abfahrt*", "ankunft*", "druck*"),
        notIssueDate = listOf(
            "fällig*", "faellig*", "zahlbar bis*", "gültig*", "gueltig*", "ablauf*", "liefer*", "leistungs*", "zeitraum*",
            "bis zum*", "geb.", "geboren*", "geburt*", "seit", "termin*", "abfahrt*", "ankunft*",
            "§", "gesetz*", "verordnung*", "richtlinie*",
        ),
        slashDayFirst = true,
        invoiceTitles = listOf("rechnung", "quittung", "kassenbon", "beleg"),
        finalInvoiceTitles = listOf("schlussrechnung", "schlussabrechnung"),
        installmentInvoiceTitles = listOf("abschlagsrechnung", "teilrechnung", "anzahlungsrechnung"),
        quoteTitles = listOf("angebot", "kostenvoranschlag", "schätzung"),
        orderTitles = listOf("auftragsbestätigung", "bestellbestätigung"),
        numberWords = listOf("nr", "nummer"),
        totalPrefixes = listOf(
            "gesamtbetrag", "gesamtpreis", "rechnungsbetrag", "endbetrag", "endpreis", "zahlbetrag", "zu zahlen", "summe", "gesamt",
        ),
        totalPhrases = listOf("aller lieferungen und leistungen"),
        totalFiller = setOf("inkl", "brutto", "betrag", "zu", "zahlen"),
        notPaid = listOf("stammkapital", "grundkapital", "geldbuße", "geldbusse", "bußgeld", "bussgeld", "vertragsstrafe"),
        notAPriceLabels = listOf("uhrzeit", "zeit", "datum", "satz", "menge", "anzahl", "gewicht", "stück"),
        eachWords = listOf("je"),
    )

    /**
     * French — the first language added as a pack, from the conventions of French invoices (the
     * mandatory mentions of the Code de commerce, art. L441-9): "Facture n°", "Total TTC",
     * "Net à payer", "Date d'échéance", and the share capital and the €40 recovery indemnity every
     * business invoice prints in its footer.
     */
    val FR = DocumentLanguage(
        tag = "fr",
        foldAccents = true,
        issueDateLabels = listOf(
            "date de facture", "date de la facture", "date de facturation", "date d'émission", "date d'édition", "émise le", "émis le",
            "facturé le",
        ),
        plainDateLabels = listOf("date"),
        orderDateLabels = listOf("date de commande", "date de la commande"),
        dateQualifiers = listOf(
            "livr*", "naissance", "voyage", "début", "fin", "échéance", "paiement", "règlement", "départ", "arrivée", "impression",
            "validité", "valable", "expiration", "prestation*", "limite", "exécution",
        ),
        notIssueDate = listOf(
            "échéance", "à payer avant", "payable avant", "à régler avant", "payable le", "valable*", "validité", "expir*",
            "livr*", "prestation*", "période", "jusqu'au", "né le", "née le", "naissance", "depuis", "rendez-vous", "départ",
            "arrivée", "limite", "exécution", "loi", "décret", "ordonnance", "arrêté", "article*", "directive", "règlement (ue)",
        ),
        slashDayFirst = true,
        spaceGroupsDigits = true,
        invoiceTitles = listOf("facture", "reçu", "ticket de caisse"),
        finalInvoiceTitles = listOf("facture de solde", "facture finale", "facture de clôture"),
        installmentInvoiceTitles = listOf("facture d'acompte", "facture intermédiaire", "facture de situation"),
        quoteTitles = listOf("devis", "offre de prix"),
        orderTitles = listOf("bon de commande", "confirmation de commande"),
        numberWords = listOf("n°", "no", "numéro"),
        // ⚠ Never "total ht" / "montant ht": that is the sum BEFORE tax. "ht" is not filler, so
        // "Total HT" stays a subtotal while "Total TTC" totals.
        totalPrefixes = listOf("total à payer", "net à payer", "montant à payer", "reste à payer", "montant total", "montant ttc", "total"),
        // ⚠ Filler is shared by every pack: never "net", which makes the English "Total net" — the
        // pre-tax line — a total. The French phrases are whole prefixes instead.
        totalFiller = setOf("ttc", "payer"),
        notPaid = listOf(
            "capital social", "au capital de", "frais de recouvrement", "indemnité forfaitaire", "pénalités de retard",
            "pénalité de retard",
        ),
        notAPriceLabels = listOf("heure", "date", "taux", "quantité", "qté", "poids", "nombre"),
        eachWords = listOf("à"),
    )

    /** Every pack the rules read. ⚠ Adding one changes what the rules find: bump their versions. */
    val ALL: List<DocumentLanguage> = listOf(EN, DE, FR)

    // ── titles ──────────────────────────────────────────────────────────────────────

    /** How far down a title may stand: the first lines of the text. */
    internal const val TITLE_LINES = 15

    /** "A N G E B O T" → "ANGEBOT": a single letter, a space, a single letter. */
    private val SPACED_LETTERS = Regex("""(?<=(?:^|\s)\p{L}) (?=\p{L}(?:\s|$))""")

    /** The title area of [text]: its first [TITLE_LINES] lines, lower case, letters spaced for a heading joined. */
    internal fun titleLines(text: String): List<String> =
        text.lineSequence().take(TITLE_LINES).map { it.replace(SPACED_LETTERS, "").lowercase() }.toList()

    /**
     * A title line: [words] at the start of the line (after an ordinal, "1. "), followed by nothing, a
     * number, or a mark or word that introduces one — "SCHLUSSRECHNUNG - Nr.: …", "Facture n° 12",
     * "Order confirmation 7000…", "ANGEBOT". ⚠ Never a word inside a sentence: "Angebot der Woche" on
     * a receipt, "please quote this number", "your order confirmation was sent" are not titles.
     * Matched against a [titleLines] line.
     */
    internal fun titleRegex(words: List<String>): Regex = Regex(
        """^\s*(?:\d+\.\s*)?(?:${alternation(words)})""" +
            """(?:\s*(?:[-:#.]|(?:${alternation(wordsOf { it.numberWords })})(?![\p{L}])|\d)|\s*$)""",
    )

    /** Every title a pack knows, of any kind. */
    private fun titles(language: DocumentLanguage) = spelled(
        language,
        language.invoiceTitles + language.finalInvoiceTitles + language.installmentInvoiceTitles + language.quoteTitles + language.orderTitles,
    )

    private val TITLE_BY_LANGUAGE: List<Pair<DocumentLanguage, Regex>> by lazy { ALL.map { it to titleRegex(titles(it)) } }

    /**
     * The one language the document's title is in, or `null` when no title is found or titles of
     * several languages are ("Rechnung / Invoice"). ⚠ A word two packs share decides nothing.
     */
    internal fun titleLanguage(titleLines: List<String>): DocumentLanguage? =
        TITLE_BY_LANGUAGE.filter { (_, regex) -> titleLines.any { regex.containsMatchIn(it) } }.map { it.first }.singleOrNull()

    /** Currency codes a total line may name between its label and its amount. */
    internal val CURRENCY_FILLER = setOf("eur", "usd", "gbp", "chf", "aud", "cad", "nzd", "sek", "nok", "dkk", "pln", "czk")

    // ── building patterns ────────────────────────────────────────────────────────────

    /** [words] of [language], with their unaccented forms when the language asks for them. */
    internal fun spelled(language: DocumentLanguage, words: List<String>): List<String> =
        if (language.foldAccents) words.flatMap { listOf(it, fold(it)) }.distinct() else words

    /** Every language's [pick], each with its unaccented forms where asked. */
    internal fun wordsOf(pick: (DocumentLanguage) -> List<String>): List<String> =
        ALL.flatMap { spelled(it, pick(it)) }.distinct()

    /** An alternation of [words] in the word syntax above, without boundaries. */
    internal fun alternation(words: List<String>): String =
        // Longest first, so "date de facture" is tried before "date".
        words.sortedByDescending { it.length }.joinToString("|") { pattern(it) }

    /** `(?<!letter)(?:…)(?!letter)` over [words]: a whole word, or a prefix where it ends in `*`. */
    internal fun wordsRegex(words: List<String>): Regex =
        // ⚠ An option, never an inline `(?i)`: JavaScript's RegExp refuses that group outright.
        Regex("""(?<![\p{L}])(?:${alternation(words)})(?![\p{L}])""", RegexOption.IGNORE_CASE)

    /** One word in the syntax above as a pattern. ⚠ Escapes only JavaScript's syntax characters. */
    internal fun pattern(word: String): String = buildString {
        word.forEachIndexed { index, c ->
            when {
                c == '*' && index == word.lastIndex -> append("""\p{L}*""")
                c == '\'' || c == '’' -> append("['’]")
                c == ' ' -> append("""\s+""")
                c in SYNTAX -> append('\\').append(c)
                else -> append(c)
            }
        }
    }

    private const val SYNTAX = """^$\.*+?()[]{}|/"""

    /** [text] with French accents removed: "échéance" → "echeance". */
    internal fun fold(text: String): String = buildString {
        for (c in text) append(FOLD[c] ?: c.toString())
    }

    private val FOLD: Map<Char, String> = mapOf(
        'à' to "a", 'â' to "a", 'ä' to "a", 'é' to "e", 'è' to "e", 'ê' to "e", 'ë' to "e", 'î' to "i", 'ï' to "i",
        'ô' to "o", 'ö' to "o", 'ù' to "u", 'û' to "u", 'ü' to "u", 'ç' to "c", 'ÿ' to "y", 'œ' to "oe", 'æ' to "ae",
    )
}
