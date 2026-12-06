# Chain DSL — aggregates (`sumOf`, `minOf`, `maxOf`), and the road to "how much did I pay for X"

**Status:** v0.11 — **German spans** (2026-12-03, §4.8): "wie viel habe ich im März für Kaffee
ausgegeben" is summed over March, by a German grammar that translates onto the English one.
**Language packs** (2026-12-03, §4.7): the amount and date rules read their
words from one pack per language (English, German, French), with month names generated from CLDR.
**Dates** (2026-12-02, §4.6): each document's stated date is a synced
`DocumentFacts` row (inference v8), and Mia answers "how much did I spend on X last month" by it.
Rules v2 was measured on real documents (§4.5). A1–A4 built (§4.1–§4.4). A1 wired the aggregates
with no version moved, so the first client that sends one over IPC owes the core fence (§4.1).

**Why:** Mia should answer "how much did I pay for X" from the user's own receipts, on the device,
with no language model (`drive-content-search.md` §15 and the discussion that followed it). That
needs three things the platform does not have: **numbers to add** (the money amounts found in the
user's documents, §5), **a way to add them where they live** (this doc's aggregates), and **an
intent** that ties a search to a sum. ⚠ Nothing here knows what a receipt is (§5.1).
A model that writes chains or extracts fields can come later on top of the same pieces; nothing
here assumes one.

---

## 1. What the chain lacks

The list steps are `traverse`, `filter`, `search`, `select`, `sortBy`/`thenBy`, `take`, `drop`,
`count`, `get`/`getAll`, `find` and `stream`. `count` is the only aggregate. Summing today means
`getAll` across IPC and adding client-side: every element is materialised and shipped to answer
one number, and the arithmetic lives in each caller.

## 2. The interface (A0)

```kotlin
mentions.filter<AmountMention> { amount.currency equalTo "EUR" }.sumOf { amount.minor }  // TInteger, one currency
mentions.maxOf { amount.minor }                                                           // Maybe<TInteger>
files.minOf(File.CreatedAt)                                                               // Maybe of the property's type
```

- Two operations, `tenshu/core/collection/list/sumOf` and `…/extremumOf` (one id for both ends,
  carrying `max` as a flag, as `sortBy` carries `descending`). Each has a selector-lambda and a
  property-handle overload, exactly `sortBy`'s shapes and for its reasons.
- Evaluated proxy-side: only the result crosses IPC.
- `minOf`/`maxOf` return the **value**, typed as the key is (`Maybe<K>`). The element with the
  smallest key is `sortBy(key).take(1)`, already a fused top-N (`core-ordered-window-fusion.md`).
  ⚠ No operation returns a `Maybe` of a value yet; A1 tests that the concrete type survives IPC.
- Property handles are `Property.Value` only: a dynamic property has no stored value to add.
- Every overload narrows the operation's element schema to the reified element type, as
  `sortBy`, `filter` and `traverse` do.

## 3. Decisions to review

1. **`sumOf` is integers only.** Money is summed in minor units. A floating sum of amounts is
   wrong in the last digit often enough to be visible; a decimal type is a larger change than the
   need.
2. **Empty sums to `0`; an absent key is skipped, never `0`.** A caller that must tell "no
   amounts" from "amounts totalling 0" asks `count` too. An amount that was not read is not an
   amount of nothing. ⚠ "Absent" means an unset value behind a property handle, or an unset field
   on the selector's way to the key (`amount.minor` with `amount` unset): the selector itself
   returns a non-null `TInteger`.
3. **Overflow is a typed failure, never a wrap.** Checked by hand in `commonMain`, where
   `Math.addExact` is not available. ⚠ **Changed in A1:** no new wire type. It is the existing
   `InvalidParameter`, reason `OUT_OF_RANGE`, naming `sumOf`'s selector param, which is what that
   reason already means ("a value fell outside the op's declared range"), and a renderer already
   knows it.
4. **It adds what it is given.** Mixed currencies summed together are nonsense the engine cannot
   see; the caller filters to one currency first. A `groupBy` that answers per currency is a later
   step (A5) — until then a caller asks per currency, over a handful of distinct values. ⚠ Once
   `Amount` exists (§5), a `sumOf` whose key IS an `Amount` can refuse mixed currencies itself;
   that is a candidate for A1, decided there.
5. **Comparability for `minOf`/`maxOf` is `sortBy`'s runtime comparator** (`TInteger`, including
   instants, `TString`, `TBoolean`), with its errors.
6. **Read-only, so Mia may use them.** Both join MQ-D10's validator allowlist in A1. ⚠ An aggregate
   reads every element of its receiver: the validator's cost rule (a `traverse` over a whole
   library) applies to it as to `getAll`. ⚠ **Added in A1:** an aggregate key is a read, so it has
   its **own** field use, `FieldUse.AGGREGATE` — not `SORT` (`maxOf` returns the value itself) and
   not `PROJECT`. Allowing the two ops therefore opens no field; A4 grants the ones it needs.

## 4. Phases

| Phase | Scope | Done when |
|---|---|---|
| **A0** ✅ *this PR* | The two operations and the Kotlin API in `:core`, behind the opt-in marker; this doc | The maintainer is happy with §2–§3 |
| **A1** ✅ | Wire them: request objects, engine implementations reusing `SortBy`'s key extraction and comparator, registration, MQ-D10 allowlist, the overflow error; remove the marker. ⚠ **The version fence is deferred** (§4.1): a `TENSHU_STORAGE_FORMAT_VERSION` bump costs a two-way session refusal and a cross-device sync fence, and no client sends these ops yet. The baseline is regenerated for the two new op rows | Sum, min and max proven over a DB-backed list and a materialised one, empty, absent keys, overflow; only the result crosses IPC; a `Maybe` of a value arrives typed |
| **A2** ✅ | **`CurrencyCode`, `Amount` and `AmountMention`** (§5): the money value, and one row per amount found in a document's text. Small, derived, high-value: they sync like labels (IN-D5), with a threat-model amendment saying so. Settles the mention's key (§5.2), who deletes orphaned mentions, and shared realms | The types, their id provider, their version bump; nothing writes them yet |
| **A3** ✅ *built; measured §4.5* | **Finding amounts, by rules**: in the document pass, every amount in a document's text — a currency symbol or code beside a number, both decimal conventions — becomes a mention with the line it sits on, and a `total` role when that line starts with "Total", "Summe", "Gesamt" or the like. Stamped with its extractor version. English and German first | Measured against a corpus of real documents; precision over recall — a wrong amount is worse than none |
| **A4** ✅ | **Mia: "how much did I pay for X"** (§5.3, as built §4.4): ⚠⚠ MQ-D10's bound rule accepts `…take(n).sumOf(…)` — a sum of the first *n* rows that reads like a complete total. A4's lowering must not take that shape, and should make the validator refuse a `take` upstream of an aggregate. a grammar intent lowering to `filesContaining(X)` → content ids → the mentions on lines naming X, per currency, `sumOf`. When no line names X, the matching documents' `total` mentions. The answer cites every line it added. ⚠ A sum needs the whole population, and `filesContaining` returns at most 100 ranked documents: A4 either reads all of them (a search variant without the cap, or paging) or says the total covers the best 100 | Builds on Mia's document search (CS-D9, in progress separately); every refusal is an honest answer, never a 0; a capped search never passes for a complete total |
| **A5** *later* | `groupBy`; OCR so photographed receipts are read (`drive-content-search.md` CS-5); a zero-shot extractor (GLiNER2-class, measured on a phone against A3's rules) writing the same mention rows; `DocumentFacts` if per-document facts turn up (§5.2); and only then any model that writes chains | Each its own decision |

⚠ **A2–A4 overlap work in flight**: the document pass is getting its Models-screen UI (which bumps
the inference service) and Mia is getting document search. A2 starts after both land.

### 4.1 As built — A1 (2026-12-02)

- **Engine** (`:core-common`, `AggregateImplementations.kt`): `SumOfImplementation` and
  `ExtremumOfImplementation`. Both read the key through `extractListKey`, which is `sortBy`'s key
  read moved out of `SortByImplementation` unchanged, so a key that sorts is a key that sums: a
  property handle re-reads a row that came back without its properties (`root.files`), and a
  selector walks the recorded callstack. `minOf`/`maxOf` order with `compareSortKeys`, and compare
  even the first key, so an incomparable key fails on a one-element list instead of coming back as
  the answer. ⚠ A present key that is not a `TInteger` fails `sumOf`; it is never skipped into a
  wrong total.
- **Request objects** (`AggregateRos.kt`), registered beside `count`. `ExtremumOfRo` declares its
  result as a `Maybe` of the **key's** schema: the lambda's returned RO, or `Property.Value.schema`
  (A0's `extremumOfProperty` gained a Kotlin-only `keySchema` parameter for it; the wire still
  carries `SELECTOR` and `MAX` alone).
- **No fusion.** An aggregate over a raw array materialises it as a sort does. `count`'s raw-array
  short-circuit has no aggregate twin; a SQL-side sum is a later optimisation, when a measured
  library needs it.
- ⚠⚠ **No version fence, by decision — A0's plan reversed.** `StorageFormat.kt` allows a core bump
  "as a fence" for a core op that rides in a callstack, but the fence is not cheap: core's
  *announce* floor is the constant itself (the empty core step lowers only the *store* floor), so
  every v1 app is refused by a v2 Control and the reverse, **whether or not a chain uses an
  aggregate**; the realm epoch's core slot is raised on the next write, which fences the pull of
  every not-yet-updated device of the user and every member of a shared realm; and a route-1 iOS
  app finds the replica "above" its build. Against that, the skew it guards cannot happen yet: no
  client app sends an aggregate, and Mia's chains run inside Control's own proxy.
  ⚠ **The bump is owed by the first phase in which a client app sends `sumOf` / `extremumOf` over
  IPC** — with its empty `schemaMigration(CORE_SERVICE_ID, …)` step and
  `PinnedServiceVersions.CORE_FORMAT_VERSION`, in the same PR. Until then an older Control handed
  one fails at decode, as any unregistered op does.
- **Mia's validator:** both ops allowed; `FieldUse.AGGREGATE` (§3.6). ⚠⚠ **A hole closed on the
  way:** a property-handle key (`sortBy(File.Size)`) is a `StaticPropertyRelation`, a composite,
  not a `Reference`, and the walk took it for a literal and never checked it. It is now looked up
  for its use like a field key, which is what makes `sumOf(File.Size)` refusable at all. No current
  lowering used one, so nothing Mia does changed.
- **Tests:** `AggregateOperationTest` (`:core-common`) — sum, min and max over an in-memory list and
  over stored rows in both read shapes, empty, absent keys, overflow in both directions, a
  non-integer and an incomparable key. `AggregateOverTheWireTest` (`:file-service-proxy`) — the
  chain built with the DSL, serialised as `RemoteBinaryTaskExecutor` frames it, run by the proxy's
  gateway: the sum's reply is one integer in under 64 bytes, and `maxOf(File.LastModifiedAt)`,
  `minOf(File.Size)` and `maxOf { name }` arrive as the key's own type. `MiaChainValidatorTest` —
  an aggregate key refused until granted for `AGGREGATE` (a `SORT` grant is not enough), the op
  allowlist, the bound still required, and the property-handle sort key.
- ⚠ **Not done:** (the absent-field-on-the-selector case and `sumOf { … }` through its RO were
  closed in A2, `AmountMentionTest`)
  - The wire test's client and proxy share one schema registry, so a registration missing on one
    side alone would not show.
  - The property arm of `extractListKey` re-reads a row through the database, not the reference
    resolver, so an *observed* `sumOf(File.Size)` may not re-emit when a size changes. `sortBy`
    has the same read. Unverified.
  - A `DynamicPropertyRelation`'s params are now walked as values, but no test builds one.

### 4.2 As built — A2 (2026-12-02)

- **`CurrencyCode`** (`:core`, `org.tenshu.core.money`): a value type over `TString`; `create`
  refuses anything but three uppercase letters, and a DTO built from a stored or synced value does
  not re-check. **`Amount`**: `minor` (integer) and an **optional** `currency`. Both registered in
  `coreCommonModule` with their ROs, so a selector can read `amount.minor` and `amount.currency`.
  ⚠ **No core version moved**: a new type reshapes no row, and `Amount` reaches a peer only inside
  an `AmountMention`, which the inference bump fences. The baseline gained the `Amount` row at core 1.
- ⚠ **`currency` is nullable in Kotlin, so a chain writes `amount.currency!! equalTo "EUR"`.** In a
  chain the field is a request object and never null; a row without a currency does not match.
  No other optional field had ever been read in a chain, so there was no precedent to follow.
- ⚠⚠ **The engine could not step through an optional field at all.** `evaluateCallstack` read every
  composite field with `getField`, which refuses an optional one. It now reads it as an absence,
  like an unset stored property: `AbsentFieldException`, a sibling of `AbsentPropertyException`
  under `AbsentKeyException`. A predicate reads it as no match and `extractListKey` as no key. That
  is §3.2's promise, now true and tested. ⚠ **Behaviour change**: `sortBy { … }` whose lambda key
  meets an absent value no longer fails the read; the row sorts as a missing property-handle key
  already did — **last ascending, first descending** (`compareSortKeys` orders null last and the
  direction flips it).
- **`AmountMention`** (inference service, **v6 → v7**, empty step): `mentionKey` =
  `contentId/producedBy/position`, `contentId`, `amount`, `position`, `line` (cut to 160 characters
  by `create`), optional `role` (`Roles.TOTAL`), `producedBy`. Syncable, eager, last writer wins,
  as `MediaLabel`. Relation `amountMentions`, with a typed client RO so `filter<AmountMention>` works.
- **`FileTextMatch.contentId`** joins a search hit to its mentions without a file-plane read
  (§5.3's step 2 goes away). A return shape, folded into the same bump so A4 owes none for it.
- **Decisions settled** (threat model A48, T-C-24):
  - *Where they live*: the inference service, owner of derived rows.
  - *Shared realms*: mentions are made from **personal-realm documents only**.
  - *Consent*: written only under both `TEXT_IN_DOCUMENTS` switches. An explicit **realm**
    switch-off deletes every mention, with tombstones; a device switch-off alone deletes nothing.
  - *Orphans*: never summed, and forgotten by the pass's complete-walk reconcile.
  - The last three are **A3's to implement and test**; A2 writes nothing.
- ⚠⚠ **Owed by A3/A4, found in review:**
  - **A new extractor version double-counts.** `rules/1` and `rules/2` rows coexist (the key
    includes `producedBy`). So the writer must delete every earlier producer's rows for a content
    when it writes its own, or every reader must filter to one producer. §5.3's sum has no such
    filter.
  - **A withdrawal can be undone** by a device whose own switch is on and which has not yet seen the
    realm switch-off: it may write again after the tombstones. The writer must check the realm
    switch per write, and the deletion must win over a later write from a device behind it.
  - **Fencing order**: the first mention block a device sends must not reach a v6 peer before the
    realm epoch says inference v7, or that peer drops the unknown type and its cursor moves past
    it. A3 confirms the epoch row precedes or rides with the first mention.
  - `:hub` runs the proxy modules, so v7 owes it a redeploy, as every service bump does.
- **Tests:**
  - `MoneyTypesTest`: the code check, and an `Amount` round-tripping the wire with and without a
    currency.
  - `AmountMentionTest`, through the relation with the chain DSL:
    - a sum per currency over lines that name the product, which leaves the unknown-currency row
      out;
    - `maxOf { amount.currency!! }` skipping a row with no currency, the selector-path case A1 could
      not test;
    - a re-extraction folding into the same row, and a new producer adding one;
    - the line cap.
  - This also runs `sumOf { … }` through its real request object, one of A1's open items.

### 4.3 As built — A3 (2026-12-02)

- **`AmountRules`** (`:inference-service-proxy`, producer `amountRules/1`). Precision over recall:
  - **Two decimals.** An amount needs exactly two, in either convention. Digits group by `.`,
    `,`, `'` or a no-break space, never a plain space, which read `Pos 2 199,00` as 2199.
  - **A currency, or a price column.** It needs a currency marker beside it, or must stand in a
    **price column** in a document that marks its money somewhere. A column number is set off by two
    spaces or a tab, has at most **one** tax-class letter after it, and no time / date / rate /
    quantity label before it. Without the column rule, "Version 2.10" in a letter about euros read
    as €2.10.
  - **Not a rate or a unit price.** A unit after the number (`%`, `kg`, `/kg`, `k`, `bn`, `Mio`,
    …) or a multiplier before it (`2 x`, `kg x`, `@`, `à`, `je`, `each`; ⚠ not "per": "per Karte
    4,48 €" is a payment line) means it is not money paid.
  - **The last amount on a line.** A line with several is an invoice row or a tax table, and the
    others would count the line twice in a sum over it.
  - **Currency.** A sign touching the number is its own. A sign set off after the previous amount
    (`5,00 € 12.03.`) is not borrowed by the next number. A bare `$` takes a currency only when the
    document names exactly one dollar, and a `$` glued to letters (`R$`, `HK$`) never does. A bare
    number takes the document's one named currency, else none.
  - **Totals.** The `total` role needs the line to start with a total word (Total / Grand total /
    Amount due / Summe / Gesamt / Gesamtbetrag / Endbetrag / Zu zahlen …) with **only filler**
    between it and the amount (`due`, `EUR`, `brutto`, …). So "Summe MwSt", "Total VAT", "Total
    excl. VAT", a product called "Total Care", "Subtotal" and "Zwischensumme" are not totals.
  - **Sign.** A minus standing alone before the number, or right after it (`1,00-`), is a refund;
    one glued to a word (`Set-9,99`) is not.
- **`AmountMentionWriter`**, one `Session` per pass. It reads the relation once and keeps a
  `contentId → keys` map, never a scan per document.
  - **Replace whole**: writing a content's mentions deletes every other row for it, of any
    producer.
  - **Delete as a tombstone, then locally**, through `renamePerson`'s `TombstoneEmitterHolder`.
    A row the emitter cannot name is **kept**; the caller makes the retry happen (below).
- **In the pass** (`DocumentIndexer`):
  - ⚠⚠ **Mentions before the stamp.** The stamp is the extractor's id plus `+amountRules1`; it is
    what stops a later pass reading the content again. So mentions are written first, and a replace
    that threw, or kept rows it could not tombstone (a locked realm), stores the **bare extractor
    stamp**: the next pass reads the document again and replaces once more. Without this, both the
    old and the new rows would stay, stamped current, and be summed twice for ever (the A3 review's
    blocker).
  - **Only for real text.** A `Failed` or blank extraction writes and deletes **nothing**: the same
    bytes may have been read on another device, whose rows are right.
  - **Orphans**: `TextIndex.unlinkedContentIds()`, the contents the index holds that no link points
    to after the two-proof reconcile. That means an overwrite's old content and a deleted file's;
    never a content this device never indexed, which may be another device's file not synced here.
    Their mentions go **before** the index forgets them, and when any could not be tombstoned the
    contents are kept this pass, so the next complete pass retries.
  - **Withdrawal**: an explicit **realm** switch-off deletes every mention, in the pass and in the
    readiness check, and again on every check while it holds; a device switch-off deletes nothing.
  - A library indexed before A3, or under older rules, is read once more and then is current.
- **Whose documents**: everything the document walk reaches, which starts at the personal tree's
  root. ⚠ That **includes an owner's shared folders**: sharing a folder is additive (D5 in
  `drive-shared-realm-file-model.md`), so its files stay personal `File` rows and the owner's
  mentions of them are the owner's own data. A **member's** shared documents live in the shared
  realm's runtime and are not walked. ⚠ Not test-pinned either way.
- **Fencing**: nothing A3-specific. Every block carries its producer's per-service version stamp
  (`core-schema-evolution.md` §7.6–§7.7), so a v6 peer fences on the block. This is plausible from
  the docs and has not been traced through the code.
- **Wiring**: Control's `ProxyModule` gives the indexer the writer, and `ContentSearchWiringTest`
  fails without it. iOS binds no index and writes nothing.
- **Tests:**
  - `AmountRulesTest` (22 tests): every rule above, and a written corpus where precision is asserted
    as a **multiset** (a false amount equal in value to a true one is still caught) and recall is
    held at ≥ 90%.
  - `DocumentPassMentionsTest` (14 tests), including both retry paths (a replace and an orphan that
    could not tombstone), a failed extraction leaving another device's rows alone, another device's
    mention surviving a reconcile, and realm versus device withdrawal.
  - Mutants killed: a device switch-off deleting, the orphan step forgetting every unlinked mention
    row, the stamp without the rules' version, and the writer removed from Control.
- ⚠ **Not done:**
  - **Measurement on real documents** (A3's "done when"). The corpus is written to pin the rules.
    The maintainer's own receipts, invoices and letters must go through `AmountRules` with every
    finding checked by hand.
  - **An index rebuild or clear forgets** which contents it held, so a document deleted in between
    leaves its mentions until a realm switch-off or reset.
  - **The per-pass map does not see rows that sync brings in during the pass.** A row with another
    key (devices on different extractor versions) stays beside this device's until one of them
    reads the content again.
  - **The readiness check reads the whole relation on every tick while withdrawn.** It is cheap
    once the first delete has gone through.
  - Scanned receipts need OCR (CS-5), and a text layer that collapses spaces loses column prices,
    which costs recall, not precision.

### 4.4 As built — A4 (2026-12-02)

- **Plan** `QueryPlan.SumPaid(text)` under `MiaSource.DOCUMENT_TEXT` (it quotes document lines).
  **Grammar only**, with no `MiaIntent` value, so no model can route to it. It is matched on the
  whole sentence, never on a word:
  - English: "how much did I pay for / spend on X", "how much did X cost", "what did X cost me",
    "what did I pay for X".
  - German: "wie viel habe ich (bisher) für X bezahlt / ausgegeben", "was hat X gekostet",
    "was kostete X".
  - ⚠⚠ **It runs ahead of every other arm, so its shapes are narrow on purpose.** "how much was /
    were X" is not one: it took "how much were the photos from Paris". "gekostet" is **required**:
    optional, it read "was hat anna gesagt" as a sum.
  - It is checked ahead of the contents arm. Leading articles and "so far" / "insgesamt" are
    dropped from the text. An empty object gets a question back, never another arm's guess.
  - ⚠⚠ **A time span is refused** (`NoMatch`, final): a mention carries no date, so "how much did I
    spend on coffee last month" answered over every receipt would be a confident wrong total. The
    window is read **outside** a quoted phrase, and the refusal says so: "summer camp" in quotes is a
    name.
- **Stages**, each a validated read:
  1. `filesContaining(text, 100)` under the user's grants. Its refusals reach the user through the
     existing `ContentSearchUnavailable` sentences.
  2. `lowerLiveFilesWithHashes`, under `CONTENT_HASH_POLICY` (the existence policy plus
     `File.ContentHash` as a projection), finds which hits are live files, and each one's hash.
     **One content per hash** is kept, the best-ranked, so a receipt saved twice counts once and
     the answer says so.
  3. `lowerMentionsOnLines` (content id `oneOf`, line `contains` text, ignoring case), and when that
     finds nothing, `lowerTotalMentions` (the documents' `total` lines). Both run under the fixed
     `MENTIONS_POLICY`, with at most `MENTIONS_LIMIT` (500) rows.
     - **A line must name the thing as a word.** "tea" is not in "steak", and "rent" is not in
       "parent". A word of five letters or more may end a German compound, so "Erdbeermarmelade"
       counts for "Marmelade". This narrows the rows after the read, and saturation is judged on the
       read itself.
     - ⚠⚠ **One `total` per document, the last on it.** A receipt prints "Summe" and then "Zu
       zahlen", and an invoice "Total" and then "Amount due": the same money, which added up would
       be twice the real figure.
  - ⚠ **The grant is checked in `sumPaid` itself.** `MENTIONS_POLICY` names the inference service,
    which `LABELS`, `VISUAL_SEARCH` and `DOCUMENT_TEXT` share, so the policy alone cannot tell the
    document grant apart.
- ⚠⚠ **The sum is Mia's, over the rows it cites, not a `sumOf` chain.** This reverses §5.3's
  sketch.
  - Every added line is shown, so the rows are read anyway. A second read with its own bound could
    add up a different set than the one on screen.
  - A `take` before an aggregate is exactly the truncated total the A1 review warned about.
  - A1's aggregates stay for callers that want one number and no citations; nothing in Mia uses
    them yet, and no Mia field is granted `AGGREGATE`.
- **Never a bare number.** Every shortfall is said in the answer:
  - no document;
  - documents with no amount;
  - documents that mention it but have no amount line naming it, when others do;
  - amounts in an unknown currency (listed, never added);
  - a document saved twice;
  - the search's cap of 100 results ("the real total may be higher"; results are paths, so copies
    take slots);
  - a net refund, said as one;
  - a mention read that filled its bound, which is **refused** rather than summed;
  - an overflow, which is unavailable.
  One sum per currency (`EUR 5.59 and USD 4.00`), with each cited line a hit on its document.
- **Tests:** `QueryPlannerTest`, `AskMiaSumPaidTest` and `QueryPlanLoweringTest`.
  - `QueryPlannerTest`: the English and German phrasings, the time-span refusal and its quoted way
    out, sentences that are not sums, and the sentences that only look like spend questions ("was
    hat anna gesagt", "how much were the photos from paris", a German timeline question).
  - `AskMiaSumPaidTest` covers:
    - lines added per currency and cited;
    - the totals fallback;
    - the unknown currency named;
    - a document saved twice counted once;
    - mentions with no amount, and nothing found;
    - search switched off;
    - the grant revoked;
    - 500 matching lines refused;
    - a total printed twice counted once;
    - a word match (not a substring);
    - a document with no amount line named.
  - `QueryPlanLoweringTest`: each A4 read passes its own policy; each policy refuses the others'
    reads; a planned chain may not read mentions; and revoking the document grant refuses stage one.
  - `QuestionSetTest` only maps the plan (FILES / TEXT / TOTAL); the question set holds no spend
    case yet.
  - Mutants killed: no hash de-duplication, and no saturation refusal.
- ⚠ **Not done:**
  - **Real-document measurement** of A3's rules. Until then a total is as good as rules tested on
    written receipts.
  - **No date filter**, until mentions carry the document's date.
  - **One language per question**: "marmalade" does not find "Marmelade" (ask in the document's
    language).
  - **No `groupBy`**: the per-currency split is Mia's.
  - **Not on iOS**: no text index there, so the search refuses with its own sentence.

### 4.5 Measured — rules v2 and summing across documents (2026-12-02)

**The measurement.** `AmountRulesMeasurement` (`:control-shared-proxy` desktopTest) is an
**opt-in** tool. It runs only when `TENSHU_AMOUNTS_CORPUS` names a folder, reads it with the desktop
extractors, and writes a report and a mark-up sheet into that folder, never the repository. It ran
over 24 of the maintainer's own invoices, offers and receipts: 6 kinds of vendor, German and
English. ⚠ No content of them is recorded here, only counts and kinds of failure.
- **Single amounts (v1):** 152 found, 3 wrong:
  - a minus touching the currency sign read as positive;
  - two legal-footer amounts: share capital, and statutory recovery costs.
- **One wrong role:** "Amount due 0,00", printed after the payment, taken as the total. The totals
  fallback would have answered **0.00**.
- **Misses, by design:**
  - line items in tables of single-space-separated bare numbers, with no `€` beside them and no
    column gap;
  - totals worded "Gesamtpreis", "Total sum", "Total of all deliveries and services";
  - two scans with no text;
  - one PDF whose text layer turns `€` into `?`, which the rules rightly skip.
- ⚠⚠ **The real failure was summing across documents.** The totals fallback added each document's
  total, and real documents overlap:
  - an offer beside the invoices for the same job;
  - installment invoices beside the final invoice that contains them (summed: about 2.9× the real
    price);
  - an order confirmation beside its sales receipt;
  - an invoice beside its own receipt;
  - one ticket printing the same line twice.

**Rules v2** (`AmountRules.VERSION = 2`, so every document is read again once and its mentions
replaced):
- **Minus:** a minus **touching** the currency sign is a refund. One set off by spaces is a
  separator: "Hotel - €120.00" is a payment.
- **Legal boilerplate:** lines naming share capital, a fine or recovery costs name no amount.
  These are bounded phrases, never a bare "capital": "Capital One payment" was paid.
- **More total words:** "Gesamtpreis", "Endpreis", "Total sum", and the whole measured phrase
  "… of all deliveries and services". Never its single words: "Total goods" and "Total delivery"
  are subtotals.
- **A 0.00 is never a total.**
- ⭐ **The kind of document, from a title line** in the first 15. The line must **start** with the
  word (after an ordinal "1."), followed by nothing, a number or a mark that introduces one
  ("SCHLUSSRECHNUNG - Nr.:", "Order confirmation 7…"). Heading-spaced letters are joined. So
  "Angebot der Woche" on a receipt, "please quote this number" and "your order confirmation was
  sent" are not titles.
  - The kinds: offer or estimate, order confirmation, installment invoice, final invoice.
  - An **invoice or receipt title outranks an offer or order** it refers to ("RECHNUNG … Angebot-Nr.").
  - The kind rides on every mention's `role` as `kind` or `kind:total` (`AmountMention.Roles`). It
    is a value, not a schema: no version moved.
  - ⚠ An older Mia proxy filters totals with `equalTo "total"` and so does not see `kind:total`
    rows. It reports those documents as having no amount line, which is an undercount it discloses,
    never a wrong total.

**A4's answer, by the maintainer's decision: sum, flag overlaps:**
- **Repeated lines:** an identical line counts once per document.
- **Offers and estimates are left out and named**; only offers is an honest no-match ("nothing
  that says it was paid").
- ⚠⚠ **Installment invoices beside a final invoice are left out and named**, because the final
  total contains them, and adding both is not a risk, it is wrong. That holds **only when they fit
  within it** (per currency, their sum is at most the final invoice's). Otherwise they belong to
  another job that matched the same words, and are added and flagged.
- **Flagged, never resolved:**
  - an order confirmation beside other documents;
  - the same total in **2–3** documents ("may be one payment"). A line item repeats across receipts
    by nature, and twelve monthly invoices of one amount are a subscription, so neither is flagged.
  - A rule cannot tell from text that a receipt repeats its invoice, and two receipts of equal
    total are a real case.
- **Collapsed lines:** when identical lines in one document were counted once, the answer says
  so. A receipt that really bought the same thing twice looks the same as a page printed twice.
- The totals fallback reads every kind of total (`role oneOf Roles.TOTALS`).

**After v2, on the same 24:** 146 findings, with the 3 wrong ones gone and no new ones. Every
document with text has its total. The offers, installment invoices and final invoice carry their
kind. ⚠ The order confirmation does not: its title line goes on in words, which the stricter
title shape refuses. Its pair is still flagged as the same total in two documents. Line items in borderless tables are still missed, which costs
recall, not precision.

**Tests:**
- `AmountRulesTest` (29): each v2 rule, including the review's counter-cases (a separator dash, a
  word inside a sentence, an invoice referring to an offer, "Total goods", "Capital One").
- `AskMiaSumPaidTest` (21): an offer left out; only offers; installments beside a final invoice,
  without one, and too large for it; the same total in two documents and not across four; a line
  printed twice; an order confirmation.
- Mutants killed: offers added, installments added, no line de-duplication.

⚠ **Still open:**
- **Dates** (no time filter).
- **Borderless line items** (a column model would need the PDF's positions, not its text).
- **Text-layer encoding faults** (`?` for `€`).
- **One language per question.**
- The measurement covered one person's documents, in two languages; another person's mix will
  find other gaps, and the tool is there to run again.

### 4.6 As built — a document's date (2026-12-02)

- **`DocumentFacts`** (inference service, **v7 → v8**, empty step): one row per content, holding
  `contentId` (the key), `epochDay` (optional: days since 1970-01-01, a calendar day with no time
  or zone, as a receipt prints it) and `producedBy`. Relation `documentFacts`. It is synced and
  sealed like the mentions (threat model A48, amended), and not listed for strand apply.
  ⚠ It is a row of its own, never a field on `AmountMention`: a date belongs to the document, and
  a new mention field would reshape every row (HR 9). This is the `DocumentFacts` §5.2 foresaw.
- **`DocumentDates`** (`:inference-service-proxy`), fail safe, no date rather than a wrong one:
  - **Labels, by tier:** an issue label ("Rechnungsdatum", "Invoice date", "Date of issue",
    "Belegdatum"), then a bare "Datum" / "Date", then an order label ("Bestelldatum"). The date
    taken is the first one **after** the label (or on the next line when the label ends its line).
    So "Lieferdatum 03.02. Rechnungsdatum 05.02." finds the invoice date.
  - ⚠ **A qualified label is not one:** "Delivery date", "Date of birth", "Datum der Lieferung",
    "Reisedatum".
  - **Otherwise the first date in the first 15 lines.**
  - ⚠⚠ **A line is cut where it turns to another kind of date**, never dropped whole: a due date, a
    validity, an expiry, a delivery, a birth, a period, "seit", an appointment. The exclusions are
    prefix forms, because German builds compounds ("Fälligkeitsdatum", "Gültigkeit",
    "Lieferdatum"). A birth date synced as a document date would be wrong and personal.
  - **Formats:** dotted dates are day-first, with a two-digit year only when day and month have two
    digits ("Version 1.2.34" is not a date); dashed dates are ISO; English and German month names
    are read. A two-digit year up to 50 is this century's and above it the last, so `99` is 1999.
  - ⚠ **A slash date only when one half is above 12**, because `03/04/2026` is March or April
    depending on the country.
  - **A year outside 1990..2100 is not a document date.**
- **Written by the mention writer**, in the same replace as the mentions, for **every document with
  text**, with or without amounts: a span must be able to place a document whose only matching
  line is its total. ⚠ The row is written even when no date was found, so an earlier reader's date
  cannot outlive the document's text. It is
  deleted with the mentions: orphans, a realm switch-off. The stamp gains `+documentDates1`, so
  every indexed document is read once more to get its date.
- **Mia**: `SumPaid` carries the planner's window instead of refusing it.
  - ⚠⚠ **A span is read only as a run of time words at the END of the thing** ("coffee last month",
    "coffee in 2023").
  - **A time word inside the thing is refused** with the quote hint ("spring water", "sun cream",
    "the may festival", "sat nav"). Quoted, the thing keeps every word, and a span outside the quotes
    still applies.
  - **"since" / "seit" is refused**: the grammar has no open span, and reading "since March" as
    March would answer a smaller question.
  - ⚠⚠ **A German span is refused, never dropped.** The time grammar is English, so "im März" cannot
    be read, and dropping it would answer over all time. German spend questions without a span work
    as before. *(Superseded by §4.8: a German question reads its own spans; an English question
    holding a German span is still refused.)*
  - The documents the search found are kept when their **stated** date falls inside the window,
    read as calendar days in the user's zone.
  - ⚠⚠ **An undated document is left out and counted, never placed by its upload date.** An
    imported folder of years of receipts would all fall on one day.
  - No dated document in the span is an honest no-match that names the span.
  - The facts read runs under `MENTIONS_POLICY`, which gains the relation and the content-id
    filter.
- **Measured** on the same 24 documents (§4.5): 17 of the 22 with text dated. Every date checked
  against its document is right, and it prefers the invoice date over travel and delivery dates
  on the same document. ⚠ Five got none:
  - two flight receipts printing their date alone below the title area;
  - an e-ticket using an airline date format (`05MAR26`-style);
  - two documents without one.
  These are missed dates, never wrong ones.
- **Tests:**
  - `DocumentDatesTest` (15): epoch days, label tiers, the date after its label, a qualified label,
    a line cut rather than dropped, compounds and birth dates, the next-line rule, the title area,
    slash dates, month names, two-digit years, and look-alikes.
  - `DocumentPassMentionsTest`: the facts row written, undated, and gone with its document.
  - `QueryPlannerTest`:
    - the window carried, and the thing without its time words;
    - a German span refused;
    - a time word inside the thing refused, and its quoted way out;
    - "since" refused.
  - `AskMiaSumPaidTest`: a span counting the dated documents and naming the undated, and a span
    with none.
- ⚠ **Not done:**
  - **A date further down the page** goes unread.
  - **Airline date formats** (`05MAR26`) are not read.
  - **German spans** wait for a German time grammar. *(Done in §4.8.)*
  - **No open-ended span** ("since March").
  - **Month-first slash dates of days 1–12** are not read. (Day-first ones are, in a day-first
    document, since §4.7.)
  - **A document listing several purchases on different days** is filed under one date.

### 4.7 As built — language packs (2026-12-03)

Adding a language used to mean editing every regex in two rule files. Now it means one more pack.

- **`DocumentLanguage`** (`inference-service-proxy`) holds one language's document words. Each
  list is named for the rule it feeds:
  - date labels in three tiers;
  - date qualifiers, and the words that cut a line;
  - title words for each document kind, and the words that introduce a title's number;
  - total prefixes, phrases and filler;
  - what nobody paid (share capital, fines, recovery costs);
  - labels that make a number not a price;
  - unit-price words.

  `AmountRules` and `DocumentDates` build every pattern from `DocumentLanguages.ALL` and name no word
  themselves. One small word syntax covers every list: `*` takes a compound's further letters, a
  space takes any run of white space, an apostrophe takes `'` or `’`, and a word never matches inside
  another word.
- ⭐ **Two kinds of word, two sources.**
  - **Calendar words are generated.** `CalendarWords` holds the JDK's CLDR month names for each
    pack's regions (Austrian "Jänner", Swiss and British "Sept", Canadian "juill."). The generator
    is `CalendarWordsTest`. ⚠ The test checks **containment**: a newer JDK that adds words fails and
    names them, and an older one lacking some costs nothing. It also refuses a word that two packs
    assign to different months. A pack's `monthExtras` holds only what no CLDR locale prints
    ("maerz").
  - **Document words are written by hand.** CLDR has none, and the EN 16931 term names are a
    reference for what a field *is*, not for how a shop prints it. A word earns its place by
    appearing on real documents.
- **French**, the first language added as a pack:
  - "Facture n°", "Total TTC" / "Net à payer" as totals (⚠ "Total HT" is before tax, so "ht" is
    not filler);
  - installment, final, quote and order titles;
  - "échéance" / "livraison" / "valable jusqu'au" cut a line;
  - the footer's share capital and the €40 recovery indemnity are never paid;
  - "1er février 2026";
  - every word is also read without its accents, because capitals drop them ("NET A PAYER",
    "ECHEANCE"). ⚠ German lists its unaccented spellings itself ("faellig"), since folding would
    give "fallig".
- ⚠⚠ **Day-first slash dates, only when the document says so.** `03/04/2026` is read as 3 April
  in two cases:
  - after a label that only day-first languages print ("Date de facture", "Datum");
  - after a label shared with English ("Date"), when the document's title is in exactly **one**
    language, a day-first one that **also prints that label** ("Facture" for "Date");
  - for an unlabelled date in the title area, when the title is in one day-first language
    ("Facture", "Rechnung").

  A label is judged as the **whole** label at its place: the "Date" in "Date de facture" is French
  and never an English label read month-first. A title word another pack shares decides nothing,
  so French has no bare "ticket". A bilingual "Rechnung / Invoice" stays ambiguous. In a day-first
  document, `04/23/2026` is no date.
- ⚠ **A plain space groups digits only on a total line of a document titled in a language that
  groups by spaces** (the pack's `spaceGroupsDigits`; French, whose CLDR grouping separator is a
  narrow no-break space PDFs often flatten). "1 234,56 €" used to be read as 234.56: a wrong
  amount. Anywhere else "2 199,00" may be position or count 2 at 199.00 ("Summe 2 199,00": the
  count IS the number's first group, so no digit test can tell), so it is no amount at all.
- **Measured fixes that apply to every language:**
  - ⚠ **A cited law is cut like a due date** ("loi n° … du …", "§ 14 UStG vom …", "Act of …"):
    measured, a short French attestation's title area reached the sentence citing a law, and
    French month names made it readable.
  - **A date qualifier is read only up to the label's own date.** "Invoice date 01.03.2026 Due date …"
    is no longer qualified by the due date that follows it.
  - **"seit" is a whole word**, so "Seite 1 von 2" no longer cuts a line.
  - **"deliver*" cuts an English line**, as "liefer*" and "livr*" already did, so a delivery date
    in the title area is never the document's.
  - ⚠ **Filler is shared by every pack**, so a word is filler only if it is filler in every
    language: French "net" would have made the English "Total net", the pre-tax line, a total.
- `AmountRules` v3 and `DocumentDates` v2. The stamp moves, so every document is read once more.
- **Measured** on 6,057 local documents (every file with a text reader in one Downloads folder),
  master's rules against these:
  - **zero** changed amounts and **zero** changed dates once the legal-citation cut was in. The one
    difference before it was the law date above.
  - ⚠ That folder holds no French invoice, so **French is pinned by synthetic tests only**. Its
    first real documents owe a measurement run (`AmountRulesMeasurement`).
- **Tests:**
  - `DocumentLanguagesTest` (17): the word syntax, folding, the French amounts, kinds and footer,
    day-first dates by label, whole label and title language, cited laws, and the qualifier
    window.
  - `CalendarWordsTest` (3, JVM): containment, every pack located, no word naming two months.
  - `AmountRulesTest`: the plain-space case now asserts nothing is read off a total line.
  - Twenty-two mutants, one per new guard (including the review's fixes), are all killed.
- ⚠ **Not done:**
  - **Mia's questions are still English.** The planner's grammar (and its German span refusal,
    §4.6) is its own track: a French document is summed, but a French question is not read.
  - A pack holds **one** set of words per language. Regional words beyond the month names (Swiss
    "Rechnungsbetrag inkl. MWST" variants, Belgian/Canadian French) are added as measured.
  - **Credit notes** ("Gutschrift", "avoir", "credit note") are read as ordinary documents in every
    language.

### 4.8 As built — German spans on the spend question (2026-12-03)

- ⭐ **`GermanTimeGrammar` (`mia-service`) is a translator, not a second calendar.** It parses a
  German span into the English grammar's own words, and `TimeGrammar` resolves them:
  - "im letzten Monat" becomes `last month`;
  - "vor zwei Wochen" becomes `two weeks ago`;
  - "vorletzten Monat" becomes `two months ago`.

  The week start, "the most recent March that has begun", "last summer" asked in November, and
  winter's year boundary are therefore decided once, in one place. A German question means what
  its English twin means, and `GermanTimeGrammarTest` pins every span to its twin's window.
- **What it reads**, each optionally after "im", "in", "in der" or "am", or after a bare article
  ("den letzten Monat"):
  - heute, gestern, vorgestern, heuer, Vorjahr, Vormonat, Vorwoche;
  - diese / letzte / vorige / vergangene and vorletzte with Woche, Monat or Jahr;
  - a month, with or without a year (Jänner and the abbreviations too, "im Okt.");
  - im Jahr 2025, or a bare year;
  - a season;
  - a weekday;
  - vor N Tagen / Wochen / Monaten / Jahren, with N a digit or a word up to twelve.

  The window labels stay English ("March 2026"), as the answers are.
- ⚠⚠ **Strict: a span is read whole or not at all.** `canonical` returns `null` for anything it
  cannot account for word by word: "gestern Abend", "in den letzten zwei Wochen", "von März bis
  Mai", "letzten Monat oder Jahr". The question is then refused, never summed over all time.
- **Where German puts a span**, all three read:
  - before "für" ("wie viel habe ich **im März** für Kaffee ausgegeben"): the patterns now
    capture up to six words there;
  - at the end of the thing ("für Kaffee **im März**", "was hat der Kaffee **letzten Monat**
    gekostet");
  - after the verb ("… ausgegeben **letzten Monat**").
- **Refused rather than guessed:**
  - an unreadable span in any of the three places;
  - two spans;
  - a German time word left inside the thing ("das Sommer Fest"), with the quote hint. Quoted, the
    thing keeps its words and a span outside the quotes still applies;
  - "seit", as in English;
  - ⚠⚠ **any word before "für" or after the verb that is neither filler nor part of one readable
    span** ("am Wochenende", "neulich", "in KW 12", "mit Karte", "als ich in Rom war"). The refusal
    quotes the words back. Before this, unknown words there were skipped, and a span the grammar
    did not know ("heuer") was a total over all time;
  - a thing left ending in a span's lead-in ("Kaffee im Laufe" from "im Laufe des letzten
    Monats").
- ⚠ **Time words no span holds are still time words**: "Wochenende", "Quartal", "Weihnachten",
  "neulich" and the like are refused where they stand, never searched for as part of the thing.
- ⚠⚠ **German quotes „…“ quote.** `quotedPhrase` read the closing “ as an opener and lost the
  quote, and with it the way out of a time word: "für „Sommerfest im Mai“" was summed over May.
- An **English** question holding a German span is still refused (`GERMAN_TIME_WORDS`). The English
  grammar does not read German, and mixing the two is not a sentence anyone writes on purpose.
- **Tests:**
  - `GermanTimeGrammarTest` (5): every span against its English twin, "vorletzte", the most
    recent month, strictness, and what counts as a time word.
  - `QueryPlannerTest`: the span in each of the three places resolving to last month's window,
    March, the unreadable and two-span refusals, the time word inside the thing and its quoted
    way out.
  - Every review finding has a test. Eighteen mutants, one per guard, are all killed.
- ⚠ **Not done:**
  - Only the spend question reads German spans. Photos, timeline and agenda questions in German
    still go through the English grammar's arms (`mia-query-layer.md` §21.4: German is capped by
    its slots).
  - No rolling spans ("in den letzten zwei Wochen"), no ranges, no "seit", in either language.

## 5. Money in documents, without knowing what a receipt is (A2–A4)

### 5.1 Why not a `Receipt`

A `Receipt` row (merchant, date, total) answers "how much did I pay **at** Rewe", and the wrong
question for "how much did I pay **for** marmalade": marmalade is one line on a grocery receipt,
and its total is the whole basket. It also needs an extractor that understands receipts, which is
the hard and brittle part, and says nothing about invoices, contracts or bank letters.

So the stored fact is simpler and closer to the text: **a money amount that appears in a
document, with the line it appears on.** The question decides which amounts count.

### 5.2 The two types

```kotlin
// An ISO 4217 code — "EUR", "USD", "AUD" — as a value type over TString, as FilePath is.
CurrencyCode : TString                                  // three uppercase letters, checked where it is made

// The reusable money value — a basic type like a date. Integer minor units, never a fraction (§3.1).
Amount { minor: TInteger, currency: CurrencyCode? }     // absent when the document does not say which

// One row per amount found in a document's text.
AmountMention {
    contentId: TString,      // the document's content — a rename or a copy does not orphan it
    amount: Amount,
    line: TString,           // the text line it sits on, capped
    role: TString?,          // a hint the extractor may give: "total", a document kind, or "kind:total" (§4.5)
    producedBy: TString,     // extractor id and version, so a better extractor replaces its rows
}
```

- **The key** is `(contentId, position in the text, producedBy)`. ⚠⚠ The position counts the
  letters and digits before the amount, never characters (rules v4, `drive-content-search.md`
  §20.1 CS2-D6): two readers of one PDF differ in whitespace, and two devices reading it before
  either synced the other's rows would otherwise each keep a set, summed twice. A re-extraction by
  the same extractor version yields the same keys; one that yields fewer rows deletes the rest of its own
  `producedBy`, so nothing stale is summed. ⚠⚠ A **new** producer's rows sit beside the old
  one's, so the writer also deletes every earlier producer's rows for that content (§4.2).
- ⚠ **One document, two contents.** A content id is minted per upload: a copy shares it (so a
  copy does not orphan its mentions), but the same PDF uploaded twice — emailed, then saved again
  — gets two, and its amounts would be added twice. A4 counts a document once per
  `File.ContentHash`, not per content id.
- **Orphans.** An overwrite gives the file new content; the old content's mentions stay until
  someone forgets them. They never reach a sum (A4 starts from live files), and the document pass's
  reconcile — which already forgets index rows for content no live file carries — forgets them too.
- ⚠ **Shared realms**: settled in A2 — mentions are made from personal-realm documents only (A48).

- **The currency is a code in a value type, not a `TConstant`** — `FilePath : TString` is the
  precedent: `path equalTo …` works on it, and it needs its value factory registered in the common
  and client modules. ⚠ The three-letter check runs where a code is made; a synced value arrives
  unchecked, so readers tolerate anything. A constant family is for a small
  set the product defines (`FileCategory`, `SyncPolicy`); currencies are an external, open list of
  some 180 codes that changes (the kuna was retired in 2023). The schema baseline pins every
  constant's existence, so each new currency would be a version bump moving every app in lockstep,
  and a code the family lacks — found in a document or an import we do not control — could not be
  stored at all. The value type still gives a field its meaning, one place for the three-letter
  check, and `equalTo` as today.
- ⚠ **An unknown currency is absent, never guessed.** "$" alone is a US, Australian, Canadian or
  other dollar; the extractor (A3) sets the code only when the document says which ("USD", "A$",
  "US$", a country on the same receipt). A sum per currency leaves absent ones out, and the answer
  says so — "and 2 amounts in $ whose currency I couldn't tell" — rather than adding them to the
  wrong total.
- **One total across currencies** (a holiday) needs the exchange rate on each date. That is a
  separate feature with an egress through Control for the rates, not something `sumOf` does.
- **`Amount` is a value composite** so every place that handles money — commerce, an invoice,
  later a subscription — says the same thing about it, and a future `sumOf` over an `Amount` key
  can refuse mixed currencies itself (§3.4).
- **Mentions are flat rows, not a list inside a `Document`.** The chain has no `flatMap` (only
  `traverse`, for the folder tree), so amounts nested in a document row could not be filtered by
  their line; a re-extraction would rewrite the whole row; and a positional composite holding a
  list makes every later field a reshape (HR 9). Small independent rows sync and tombstone one by
  one, as `MediaLabel` does. ⚠ And "Document" already means "a file the text index reads"
  throughout content search; a schema type of that name would read as a second `File`.
- If per-document facts turn up later (a document's date, its language), a small `DocumentFacts`
  row keyed by content id sits beside the mentions; nothing about mentions changes.
- Where they live: the inference service, settled in A2 (§4.2, threat model A48).

### 5.3 The request, for "how much did I pay for marmalade?"

```kotlin
// 1 — which documents mention it. An operation, not a chain: ranked search is not a predicate (IN-D12).
val matches = client.inferenceService
    .filesContaining(text = "marmalade", limit = FilesContaining.MAX_RESULTS)

//     Their content ids ride on the matches themselves (`FileTextMatch.contentId`, A2), already
//     checked by the search against the content each path carries now.
val ids = matches.map { it.contentId.get() }.distinct()

// 2 — the amounts on lines that name it, cited, then summed where they live — one per currency.
//     (`getAll` answers a TResult, as above; unwrapped here for reading.)
val cited = client.inferenceService.amountMentions
    .filter<AmountMention> { contentId oneOf ids }
    .filter<AmountMention> { line.contains("marmalade", ignoreCase = true) }
    .getAll()
val totals = cited.mapNotNull { it.amount.currency?.get() }.distinct().associateWith { currency ->
    client.inferenceService.amountMentions
        .filter<AmountMention> { contentId oneOf ids }
        .filter<AmountMention> { line.contains("marmalade", ignoreCase = true) }
        .filter<AmountMention> { amount.currency!! equalTo currency }
        .sumOf { amount.minor }                                        // A1
}
```

And "how much did I pay at Rewe": the same first two steps for "Rewe", then the matching
documents' totals — `filter { role!! oneOf AmountMention.Roles.TOTALS }` in place of the line filter, every kind of
document's total, which the answer then weighs by kind (§4.5).

- **Two requests, not one** (three before A2 put the content id on the match), because a chain cannot use an operation's result inside a
  predicate: Mia's lowering joins in stages, as it already does for photo labels. `groupBy` (A5)
  folds the per-currency loop into one request.
- **Every refusal is an answer**: search switched off or not indexed yet becomes Mia saying so;
  matching documents with no amount on a matching line becomes "I found 3 documents about
  marmalade but no amount next to it" — never "0 €".
- ⚠ **What rules miss**: an amount on the line below its product, a line that names the product
  without its price, and a German "Marmelade" against an English "marmalade" (`contains` is a
  substring test; Mia can ask both words). A zero-shot extractor (A5) writes better rows into the
  same table.

## 6. Pointers

- [`core-chain-sort.md`](core-chain-sort.md) — the selector and property-handle shapes reused here.
- [`core-ordered-window-fusion.md`](core-ordered-window-fusion.md) — why `minOf` returns a value.
- [`mia-query-layer.md`](mia-query-layer.md) — MQ-D10's validator, §16.1 on what a model may decide.
- [`drive-content-search.md`](drive-content-search.md) — the index and `filesContaining` A4 starts from.
