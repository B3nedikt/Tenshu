# Mia Query Layer — Turning an Utterance into Grounded Realm Data

**Status:** v0.24 — §29 (2026-11-29): **Android and desktop Mia show the fence strip** before anyone asks. v0.23 — §28 (2026-11-28): **the iPhone runs master and a simulator pass covered the rest of §19.4**; iOS's curly apostrophe and a bare "never mind" no longer reach the file search, and Mia's own sentences lose their em dashes. v0.22 — §27 (2026-11-27): **a cited photo shows its thumbnail** through a scoped `previewMiaHit` op (`MiaService` → v3), on Android, desktop and iPhone. v0.21 — §26 (2026-11-26): **the first questions asked on a real iPhone**; reads answer, and a fenced device now says it is behind instead of "nothing matched". v0.20 — §25.15 (2026-11-20): **a run verb opening the request names a routine**, so "run evening lights" runs the routine instead of asking "on or off?"; CL-Q3 closed as built. v0.19 — §25.14 (2026-11-19): **which one, dimming and routines pass on an emulator through a real hub**; a device named outside the noun list is now a device, and a missed answer asks again instead of searching files. v0.18 — §25.13 (2026-11-19): **the first phone pass of the clarify turn** (OnePlus, Android): the flow works end to end, and ten defects fell out, all fixed and re-checked on the phone. The calendar write switch is gone (MQ-D6, second amendment). v0.17 — §25.12 (2026-11-18): **CL-4 is built, so the clarify turn is complete**: a bare hour's card offers the other half of the day. v0.16 — §25.11 (2026-11-18): **CL-3 is built**: two devices or two routines matching a name are asked about, not refused. v0.15 — §25.10 (2026-11-18): **CL-2 is built**: the question is a cell with chips, and "Other…" focuses the composer. v0.14 — §25.9 (2026-11-17): **CL-1 is built**, so Mia asks for a missing or past event start and hears the answer. `MiaService` → v2. v0.13 — §25 (2026-11-17) designs the clarify turn: Mia asks for a slot it is missing and receives the answer. v0.12 — §24 (2026-11-17) lays out the pipeline as interfaces, built and proposed. v0.11 — §23 (2026-11-16, **proposed, not decided**) puts a composable `Query` between the plan and the chain, rather than a model writing chains; it now waits on [`core-semantic-permissions.md`](core-semantic-permissions.md). v0.10 — §22 (2026-11-16) narrows the catch-all: leftover text is a file name only when the sentence reads as a lookup. v0.9 — ⭐ §21 (2026-11-09) measures the photo-search text tower as `ClassifyIntent`'s backend. v0.8 — **Mia on the web runs the same planner in the tab, read-only** (§20). v0.7 — **Mia on iPhone is real and read-only** (§19): a route-1 runtime in place of the mock, and a proxy that offers no action there. ⚠⚠ No question has been asked on a real device yet (§19.4).
**v0.6** — **§15.1's 200-series cap is closed** (§17). `queryOccurrences` moves the scan inside `:calendar-service` and bounds **occurrences in the window** instead of **series scanned** — the one quantity there was no safe order to truncate. ⚠⚠ Saturation is now a fact rather than a guess. ⚠ `CalendarService` → v5.
**v0.5 — MQ-1 … MQ-4 SHIPPED** 2026-08-11/14 (as-built: §7–§11, §13), plus Track A
slice A1 (§12), **`QueryCalendar` (§15)** — which completes MQ-D4a and every named read intent —
and **MQ-5a (§16)**, the model-as-planner *seam*.
⚠⚠ **Read §14 first: the track was click-through-verified on 2026-08-15 and six defects fell out,
five of which no test could see.** Remaining: the rest of **MQ-5** — answer phrasing and
model→chain — all of it gated on a model existing at all (§16.8).
Amended 2026-08-05 (v0.2, the calendar intents). Fills the gap under
[`home-and-mia-apps.md`](home-and-mia-apps.md) §4: the M-series shipped Mia's *information
architecture* (Chat / History / Settings + widget) and nothing beneath it.
`ConversationRepository` is one interface with a keyword-routed `MockConversationRepository`
behind it, its KDoc pointing at "the real backend is the Voice App Service" — which is
itself undesigned. Mia's modules do not depend on `core-client` at all, so today the app
cannot read a single byte of realm data.

⭐ **v0.2 (2026-08-05) adds the calendar intents**, from [`calendar-app.md`](calendar-app.md) §6:
a `QueryCalendar` read and — more interestingly — a `CreateEvent` **write**, since recording an
event by utterance turns out to be a primary calendar use case. New **MQ-D4a** carries it, and
it amends three existing decisions rather than sitting beside them: **MQ-D6** grows a *write*
tier (a grant needs a verb, not just a noun), **MQ-D1**'s "Mia cannot hallucinate" is recorded as
a *read* property that a write intent leaves, and **MQ-D7**'s cell must confirm the **resolved**
row rather than the utterance. ⚠ Both intents are gated on `:calendar-service` CA-1; neither
track blocks the other.

**Scope:** how a typed sentence becomes an answer grounded in the user's own data; the
service that does it; the permission model; and the path to an optional generative layer.
**Not** in scope: audio capture and STT ([`audio-and-voice.md`](audio-and-voice.md)), the
inference runtime and model distribution
([`inference-service.md`](inference-service.md)), the routines *engine* (its own doc, not
yet written), and Skills (post-Rei, D3).

---

## 1. The shape in one paragraph

An utterance becomes a **typed, inspectable `QueryPlan`** — an intent and its slots — which
**lowers to an ordinary chain-DSL callstack**, passes a validator, and returns a typed
`Answer` rendered by the rich cells M3 already built (`PhotoGrid`, `PlaceCard`,
`DeviceAck`). ⭐ Mia does not get a query language of its own: it emits the same
`List<Data>` callstack every app's read path already uses, so it inherits the read-path
optimisations and is constrained by one validator that a future model would meet unchanged. **v1 has no LLM**: the planner is a deterministic intent grammar, because the
data Mia answers over (Drive files, Timeline places and moments, Fit workouts, Home
devices) is *already structured* and the hard part is retrieval, not generation. The layer
lives **proxy-side**, in a `:mia-service` module set, because only the proxy can read
across every service. Mia's access is **capability-scoped and revocable per service**
from day one — ⚠ **per (service, `read` | `read + write`)** since MQ-D4a, with `read` the
default — mutating plans require **explicit confirmation**, and conversation history is
**device-local by default**.

---

## 2. Decisions

### MQ-D1 — Retrieval, not generation: v1 has no LLM

The instinct is that an assistant needs a language model. For this product it does not, and
starting there would be the expensive mistake.

Everything Mia is supposed to answer is *already structured realm data*: Drive's file index
(name, type, dates, and soon place and content labels), Timeline's `Moment`/`Place` spine,
Fit's workouts and rollups, Home's device inventory and state. The two examples D1 uses to
justify Mia's existence — *"find the photo I saved last summer"*, *"where was that café
from my Timeline?"* — are **queries**, not conversations. What they need is slot extraction
and a good projection, not a transformer.

- ⭐ **Corollary worth stating as a product principle: Mia's answers are citations, never
  prose.** An assistant that can only *show you your own data* cannot hallucinate. Every
  answer is a set of real rows the user can tap through to the owning app. That is a
  sharper claim than "we run the model locally", and it holds without any model at all.
  - ⚠⚠ **Amended 2026-08-05: this is a *read* property, and `CreateEvent` (MQ-D4a) is the
    first intent outside it.** A misheard slot in a read intent produces a wrong *answer*,
    which the user sees and ignores. A misheard slot in a write intent produces a wrong
    *row* — which persists, syncs to every device, and fires a reminder at 07:00 three weeks
    later, long after the utterance is forgotten. **MQ-D7's confirmation cell is therefore
    not a courtesy for write intents, it is the whole control**, and it may not be skipped
    for "obvious" ones. ⭐ Mitigating, and the reason this is a good *first* write intent
    rather than an alarming one: an event is **reversible**. A wrong one is annoying, not
    destructive — unlike deleting a file or unlocking a door — which is exactly why creating
    events, and not deleting them, is where the write path should be exercised first.
- Generation, if it ever lands, is a **layer over the same retrieval** (MQ-5), not a
  replacement for it — and it is optional, on-device, and behind `InferenceService`.

### MQ-D2 — The query layer is proxy-side: `:mia-service`

A module set `:mia-service` + `-common`/`-client`/`-proxy`, symmetric with the others.

> ⚠ **Amended 2026-11-27 (§27):** Mia's client still calls only Mia's ops. The thumbnail of a
> cited photo comes through one of them, `previewMiaHit`, served here, never through a file-service
> read from the app.

- **Why the proxy:** the planner must read across *every* service. App-side, it would need
  each app's client stack assembled inside Mia, plus IPC fan-out per query. Proxy-side it
  is ordinary in-process reads against services that are already registered there.
- **Why one service rather than logic in the app:** three surfaces converge on it — Mia's
  own chat, Home's embedded "Ask Mia" (which already shares the same `ChatScreen` via
  `Destination.MiaChat`), and later a speaker's voice turn arriving at the hub. Authoring
  the planner once is the same argument that made the conversation surface shared in M3.
- ⚠ This is the slice that gives **Mia its first Tenshu client stack** — it has none today.
  The shape is Home's: a minimal `miaClientModule` (core client + `:mia-service-client`
  only) in commonMain, plus per-platform halves (Binder on Android, UDS on desktop,
  in-process on iOS route-1). Home's `homeClientModule` / `homePlatformClientModule` pair
  is the template, including the Koin module-order override rule.
- ⚠ Mia's shells must join the Android smoke gate when they gain a client stack, as Home
  did in HD-3 — a client that cannot bind Control fails silently and looks like an empty
  result.

### MQ-D3 — The plan is a typed, inspectable artifact that **lowers to a chain**

```
Utterance --planner--> QueryPlan --lowering--> callstack --validator--> execute --> Answer --> [rich cells]
```

`QueryPlan` = intent + resolved slots. It is deliberately **not** a query language: it
*compiles* to the chain DSL every app already reads through, and the chain is what runs.

⭐⭐ **The fact that makes this work: a chain is already data, not code.**
`RequestChain.getCallstack(): List<Data>` — each step an `OperationDto(params, schema)`,
with nested predicates riding as a `TList<Data>` (`FilterRo.addNestedArray`). So building a
query means constructing a **typed composite tree**, which can be walked, validated, costed
and rendered *before* anything executes. That is a categorically better position than a
system that would have to evaluate generated code, and it is why MQ-D10's validator is
cheap rather than heroic.

⚠ The earlier framing of this doc had `QueryPlan` naming operations directly, which
amounted to inventing a second, weaker query language beside one that already exists —
and would have forfeited the read-path investment (ordered-window fusion, deferred
properties, projection pushdown) that any *real* chain gets for free. Corrected here: the
plan is an **intent layer above** the DSL, not an alternative to it.

⭐ Inspectability is load-bearing in three separate ways, which is why it is a decision and
not an implementation detail:

1. **Testability.** The planner is pure: utterance in, plan out. Hundreds of cases can be
   asserted with zero ML, zero IO, and zero flakiness — the same reason `MovementSegmenter`
   and `classifyMode` were made pure in the movement-capture track.
2. **Explainability.** The user sees *why* Mia answered that: "searched Drive for images,
   June–August 2025". When retrieval is wrong, a wrong plan is legible; a wrong embedding
   is not.
3. **Swappability.** It is exactly the seam where a language model can later be dropped in
   **as the planner** (utterance → plan) without touching execution, permissions, or
   rendering — and where its output is still constrained to operations the user has granted.
   ⭐ A model that can only emit a `QueryPlan` cannot invent data and cannot exceed its
   permissions, which is a far better containment story than prompting a model that holds
   the data.

⭐ **What lowering buys, concretely:** a generated chain inherits every read-path
optimisation automatically — `sortBy(key).take(n)` fuses through
`core-ordered-window-fusion.md` F1 regardless of who authored it, deferred properties obey
`@defer`, and projections narrow the walk. None of that would apply to a bespoke executor.

### MQ-D4 — The v1 planner is a deterministic intent grammar

⚖️ **Target and mapper are orthogonal, and it is worth separating them explicitly** — the
two questions get conflated constantly. *What the planner emits* is settled by MQ-D3: a
chain, always. *What maps an utterance onto it* is a separate choice, and v1's answer is a
grammar **because v1 has no model** (MQ-D1), not because a closed intent set is desirable.
Choosing the DSL as the target does not remove the mapping problem; it fixes the output
format so the mapper can be replaced later without disturbing execution, permissions, or
rendering.

A small closed intent set, sized to what the realm can actually answer:

| Intent | Example | Sources |
|---|---|---|
| `FindFiles` | "photos from last summer", "the PDF I got in March" | file-service |
| `FindPlaces` | "where was that café", "places I went in Lisbon" | timeline, place |
| `RecallMoment` | "what did I do last Saturday" | timeline |
| `QueryFitness` | "how far did I run this week" | health |
| `DeviceState` | "is the kitchen light on" | home-device |
| `DeviceAction` | "turn off the kitchen light" | home-device (see MQ-D7) |
| `QueryCalendar` | "what's on tomorrow", "when am I seeing Anna" | calendar (MQ-D4a) |
| `CreateEvent` | "add lunch with Anna next Tuesday at one" | calendar — ⚠⚠ **writes**, see MQ-D4a + MQ-D7 |
| `RunRoutine` | "run my good morning routine" | routines — ⚠⚠ **writes**, `routines-engine.md` RE-5a; resolves a name to one routine and fires `RunRoutineNow` behind MQ-D7's cell |

Slots: entity kind, time range, place, person/label, device + room, free text; **event title,
start, duration, recurrence rule** (MQ-D4a).

- ⚠ **Time expressions are the fiddly part and are pure code, not ML.** "last summer", "at
  the weekend", "in March" carry hemisphere, week-start, and calendar assumptions. They are
  also **localisation-bearing** (ADR 0016) in a way that string resources are not — an
  intent grammar is per-language, and that is a real cost to size before promising Mia in a
  second locale.
  ⚠⚠ **`CreateEvent` is where this bill comes due in full** — see MQ-D4a, which is
  *almost entirely* this bullet.
- ⚠⚠ **Never guess.** The characteristic failure of a keyword router is answering a
  *different* question confidently. When no intent matches with adequate confidence, Mia
  says so and lists what it *can* do. The mock's keyword routing is a demo, not a
  foundation; the real planner needs an explicit no-match verdict from the start.
- Disambiguation is a first-class answer type: "two places called *Blue Bottle* — which?"
  rendered as selectable cells, not as a follow-up sentence to parse.

> **Where the intent sits (2026-11-17).** The intent is the *first half of the planner
> arrow*, not a pipeline stage: `utterance → pick intent (grammar rules, or ClassifyIntent
> §16) → fill its slots (grammar, planForIntent) → QueryPlan`. Lowering, the validator,
> execution and the answer never see it. As built, each `MiaIntent` names exactly one read
> variant of `QueryPlan`, and the enum exists only as the closed menu the model picks from;
> the table above is the v1 design list, not the shipped enum (§24.2). ⚠ MQ-D11 (§23)
> supersedes this decision **in part**: the *closed set a model picks from* stays, because it
> is what makes picking classification rather than generation (§21's 80% top-1). *One fixed
> chain per intent* goes, because intents multiply per slot combination
> (`FIND_PHOTOS_AT_PLACE` exists only for that). Under `Query`, the intent shrinks to the
> pickable part, `QuerySource` + `AnswerShape`, and the slots become combinable filters.

### MQ-D4a — The calendar intents, and why `CreateEvent` is the interesting one

Added 2026-08-05 from [`calendar-app.md`](calendar-app.md) §6, which found that recording an
event by utterance is a primary Calendar use case rather than an afterthought. ⚠ Both intents
are gated on `:calendar-service` existing (its **CA-1**); nothing here is buildable before that.

⭐ **The integration needs no new primitive.** MQ-D2 already puts this layer proxy-side "because
only the proxy can read across every service", so Mia reaches `:calendar-service` exactly as it
reaches file-service. The app-to-app invocation gap that `contacts-app.md` Q1 traced to
`tenshu-rei.md` Q12/Q16 — the same one `cross-app-file-access.md` D-A/D-B wants — is **not on
this path**. What Calendar owes in return is that its store be **native and chain-queryable**
(its §3 D1: an `Event` composite, not opaque iCal blobs), because MQ-D3 lowers every plan to a
chain. A blob store would be unreadable to the planner, which is why that decision is now
load-bearing on *both* sides.

**⚠⚠ `CreateEvent` is the first intent that authors a row.** `DeviceAction` commands a device;
it does not write user data. Three consequences, each of which lands somewhere else in this
doc:

1. **It pays MQ-D4's localisation bill in full.** *"tomorrow at 3"*, *"next Tuesday"*, *"in an
   hour"*, *"every second Monday"*, *"the 15th"*, *"this weekend"* — a recording intent is
   almost nothing **but** time expressions, so the per-language grammar cost that bullet warns
   about arrives here first and largest. ⭐ The offsetting news: Calendar's own schema work
   (its §3 D2/D3) forces a rigorous `(LocalDateTime, tzid)` + recurrence-rule model with an
   expander into `:calendar-service-common`, so **the grammar has a typed target that already
   exists** — it resolves an utterance to *types*, not strings, which is exactly what stops
   "next Tuesday" being reinterpreted differently in three places. And *"every Tuesday at 9"*
   is the recurrence use case, so that expander earns its keep twice.
   ⚖️ **Seam: the grammar lives in `:mia-service`** (per-language, Mia's); **the types it
   produces live in `:calendar-service-common`** (the calendar's). Neither module learns the
   other's job, and a second locale costs grammar only.
2. **It needs a write grant** — MQ-D6, amended below.
3. **It breaks MQ-D1's read-only safety property** — recorded below.

**⚠ Mia fills only the slots it heard.** Everything else — which calendar, how long, whether to
remind — comes from defaults the *service* owns, because an op invoked from here has no editor
screen to resolve them (`calendar-app.md` §6.4 makes these `:preference-service` rows designed
in at CA-1). The MQ-D7 confirmation cell then shows the **resolved** event — the actual
calendar, the actual end time, the actual reminder — never the partial utterance. The user
confirms what will exist, not what was understood.

**⚠ `DeleteEvent` is deliberately not an intent.** Deletion by utterance carries all of the
misheard-slot risk and none of the "I would have typed it anyway" payoff. Editing an existing
event is likewise out of v1: it requires resolving *which* event first, which is a
disambiguation turn on top of a write.

### MQ-D5 — Fuzzy retrieval is the shared embedding index

Where exact terms fail — "beach photos", "that picture with the red door" — retrieval falls
back to the semantic index from [`inference-service.md`](inference-service.md) (IN-3).

- ⭐ **One index serves both apps.** Drive's semantic search and Mia's retrieval are the
  same substrate; building either separately would build it twice.
- ⚠ **Graceful degradation is required, not optional.** The index is opt-in (IN-D3) and may
  be absent, disabled, or still building. Mia must fall back to exact matching and say what
  it could not do — never return empty as if the answer were "nothing".
- Character and label queries ("photos of Miku", "photos of Anna") route through the same
  index and the same per-photo labels (IN-D5), so they work identically whether the label
  came from a tagger or from the user typing a name.

### MQ-D6 — Capability-scoped read access from day one

`milestones.md` §Mia promises "semantic permissions governing exactly what data they can
see" — and frames it as a *Skills* concern. It should apply to **Mia itself** first.

- Mia declares which services it may read. The user sees the list and can revoke per
  service ("Mia may read Timeline: off"), in Mia's Settings and in Control's app surface.
- A revoked source drops out of planning entirely — the intent becomes unanswerable and
  Mia says why, rather than silently returning less.
- ⭐ **This is what makes Skills a widening rather than a new mechanism.** When third-party
  skills arrive post-Rei (D3), they slot into a permission model that already exists and
  has been exercised by the first-party assistant — instead of Rei having to invent one for
  code we do not control. It also means the first consumer of the mechanism is one we can
  fix.
- ⚠ Deliberately *not* per-file or per-row: that is the granular capability track flagged
  in the iOS route-1 migration §4 and CD-D8, and it is not blocked on here. Mia's grant is
  per service, and the UI should say so plainly rather than implying finer control.

⚠⚠ **Amended again 2026-11-19 — the write line is gone; the card is the gate.** The amendment
below shipped as a second "Let Mia add events" switch, and on its first desktop run the maintainer
found it asked twice: every write already waits for the user to tap MQ-D7's card, which shows the
resolved row, so the switch gated nothing the tap did not. A grant is back to **one switch per
source**, and turning a source off stops both reading and acting on it — the reply-time re-read of
the Calendar grant (§25) still refuses a write the user revoked mid-clarification. A stored
`mia.grant.calendar.write` row is ignored (pinned by `theCalendarGrantAloneOffersTheCard_evenOverAnOldWriteRow`).
What follows is the reasoning as it was; ⚠ do not rebuild the second line from it.

⚠⚠ **Amended 2026-08-05 — the grant needs a verb, not just a noun.** This decision was written
read-only ("capability-scoped **read** access", revoke copy *"Mia may read Timeline: off"*), and
that was right while every intent was a read. `CreateEvent` (MQ-D4a) breaks it: **"Mia may read
Calendar" and "Mia may add events to Calendar" are two different grants**, and a user will
reasonably want the first without the second.

- A grant is therefore **(service, access)** where access is `read` or `read + write`, rendered
  as two lines rather than one switch. ⚠ Write without read is not offered — every write intent
  must first resolve slots against existing data, and a grant that cannot be satisfied is worse
  than one that is absent.
- ⚠ **`read` stays the default for every service, including Calendar.** Write is opt-in, and the
  first `CreateEvent` utterance is the natural place to ask for it — the `SCHEDULE_EXACT_ALARM`
  posture from `routines-engine.md` RE-D5, one layer up: ask at the moment the capability is
  genuinely load-bearing, with copy that says why.
- ⭐ **This is MQ-D6's own argument applied one level further.** The decision exists so that
  Skills arrive post-Rei into a permission model that already works and has been exercised by
  code we control. A first-party write intent is the cheapest possible place to discover that
  the model needed a verb — far cheaper than discovering it when the first third-party skill
  wants to write.
- ⚠ `DeviceAction` is **not** retro-fitted into the write tier: it commands a device through the
  shipped `DeviceControlSource` ops and authors no realm row. Its control is MQ-D7's
  confirmation, unchanged. Widening the tier to cover it would conflate "changes the world" with
  "writes your data", which are different user fears with different remedies.

### MQ-D7 — Reads run; actions confirm

Answering a question is free and reversible. Turning off a light, deleting a file, or
creating a routine is not.

- Any `QueryPlan` containing a **mutating** operation renders as a confirmation cell
  showing exactly what will happen, and runs only on tap.
- ⚠ This matters far more once voice lands: a spoken interface has no undo and no hover
  state, and a misheard slot ("turn off *everything*") is a bad night. The confirmation
  rule is cheap now and expensive to retrofit into a voice turn.
- Device actions reuse the shipped `DeviceControlSource` ops from the HD-3 follow-up —
  including its correlation semantics: **`setPower`, not `toggle`** (absolute intent
  against a possibly-stale reading), and outcomes resolved on the echoed `lastCommandId`.
  Mia inherits `Pending`/`Failed`/`Unconfirmed` unchanged rather than inventing a second
  vocabulary for the same thing.
- **⚠ Data-authoring actions (MQ-D4a's `CreateEvent`) confirm the *resolved* artifact.** A
  device action can render its intent — "turn off the kitchen light" is the whole truth. A
  write cannot: the row that will exist is the utterance *plus* the service's defaults, so
  the cell must show the calendar, the end time and the reminder that will actually be
  written. ⚠⚠ Confirming a partial utterance and letting defaults land unseen is the
  failure mode this bullet exists to prevent — the user would be agreeing to something they
  were never shown.

### MQ-D8 — Conversation history is device-local by default

⚠ Transcripts are the most sensitive artifact Mia produces. What someone *asks* is
routinely more revealing than what they are shown — a symptom search, a person's name, a
place they are checking on. Treating them as ordinary synced rows because they are small
would be a mistake.

- v1: local storage, device-scoped. Syncing history across devices is a **separate opt-in**
  with its own copy, not a consequence of using the app.
- ⚠ The M-series History tab currently renders mock conversations; when it becomes real it
  needs a delete affordance (per-conversation and clear-all) in the same slice. A history
  you cannot delete is a worse feature than no history.
- ⚠ Forward-looking: a Skill must never see history it did not produce. Recording it now so
  the Rei-era permission model does not have to discover it.

### MQ-D9 — Any future model runs behind `InferenceService`

If a generative layer lands (MQ-5), it is a consumer of IN-D1 — so *where* it runs (phone,
hub, co-computer) is a binding, and Mia's code does not change when the user buys a hub. It
is also strictly optional: every intent in MQ-D4 must keep working with it off.

### MQ-D10 — One chain validator, built in v1, before anything can generate chains

Every chain that reaches execution on Mia's behalf passes a validator, **whether the
planner's grammar built it or (later) a model did**.

> ⚠ **Amended 2026-11-27 (§27):** one read runs outside it on purpose: `previewMiaHit`'s preview
> chain. No plan can produce it; it is built only for a path an answer cited, under a `FILES` grant
> checked at call time. "Content bytes no" still holds for every chain the planner emits. It is a pure function over the
`List<Data>` callstack — walkable because each step carries its `OperationSchema`.

⭐⭐ **Build it in v1, while the only generator is our own grammar.** A validator written
when you control the generator is one you can prove; a validator retrofitted around a model
is how a hole ships. In v1 it should never reject anything the planner emits — that is the
point. It is a standing invariant, not a v5 feature, and it costs almost nothing now.

Four checks, in order of how much they carry:

1. **Op allowlist — reads only.** ⚠⚠ The read-only property is **not** inherent to the
   chain mechanism: the same `OperationDto` callstack carries mutating operations, which is
   how every write in the platform travels. Read-only is therefore something the validator
   *enforces*, never something the DSL grants. Mutations reach the realm only through
   MQ-D7's confirmation path, never by being present in a query chain.
2. **Service allowlist** — from the MQ-D6 grants. A chain touching a revoked service is
   rejected before execution, not filtered afterwards.
3. ⭐ **Projection allowlist — the stand-in for permissions we do not have.** This is the
   check that earns the decision. ⚠ Tenshu has **no row-, field-, or property-level
   capability system**; grants are per *service* (finer granularity is the future
   capability track — `camera-service.md` CD-D8, `ios-first-party-route-1-migration.md`
   §4). An intent grammar never asks for content bytes *implicitly*; a free-form chain can
   project `File.Data` or `File.Preview` explicitly. So the validator pins the projection:
   metadata and labels yes, content bytes no, unless the intent genuinely requires them.
   ⚠ Note the direction of the argument — **more expressive querying increases the need for
   fine-grained permissions rather than being covered by the ones that exist.**
4. **Cost bounds.** A hand-written intent has a known cost; a generated chain does not.
   Require a terminal `take`, bound chain depth and nesting, and impose a wall-clock
   timeout. ⚠ Include the projection: `RecursiveListWalk` **loses the projection**
   (`ios-drive-parity.md` §24.5), so a generated chain that walks a large tree materialises
   every stored value property including `File.Thumbnail` per row and dies on heap long
   before it saturates CPU. This is `inference-service.md` IN-D6's scaling trap arriving
   early, and it is the most likely way a "clever" generated query takes the proxy down.

⚠ **Honest cost, and why the intent layer survives.** A callstack is *inspectable* but not
*legible* — MQ-D3's explainability argument ("searched Drive for images, June–August 2025")
needs prose, and rendering an arbitrary chain back into a sentence is real work that can
itself be wrong. Keeping `QueryPlan` above the chain is what preserves it: the **intent is
what the user is shown, the chain is what runs**. A chain-only design would trade a legible
explanation for a technically-accurate dump.

⚠ **Subject identity is weaker than it looks.** The validator authenticates a *chain*, not
a *caller*. App registration is proxy-side and allowlist-gated, but on desktop
`UnixSocketServer` still hardcodes `clientId = "drive-desktop-client"` — every desktop app
registers as Drive (tracked separately). Per-service grants therefore cannot yet be
enforced against a reliably-identified subject on that platform. Recorded so MQ-D6 is not
read as stronger than it is; closing it is app-registration work, not query-layer work.

---

## 3. Why this un-parks Mia

`milestones.md` gates Mia behind App Console & Tenshu Store because the *Skills* tab needs
Rei. D3 already dropped Skills from v1. What remained was that Mia had no backend at all —
and the assumed backend ("Voice App Service", "ML-services contract", "model distribution
that does not bottleneck on a single provider") is three unbuilt tracks.

This doc's claim is that **none of them are on the critical path**. A deterministic planner
over shipped services makes Mia genuinely useful — it answers real questions about real
data — with no ML, no voice, and no third-party code. Voice (`audio-and-voice.md`),
inference (`inference-service.md`), and Skills (post-Rei) then each *widen* a working app
instead of being preconditions for a first one.

## 4. Threat model duties

Per House Rule #2, per slice:

- **A new cross-service reader.** Mia is the first component that reads across every
  service on the user's behalf; MQ-D6's capability grants are the control, and the
  amendment should name the surface (assets touched: whatever the granted services hold).
- **⚠⚠ Generated chains as a confused-deputy surface (MQ-D10).** Mia executes chains it
  composed, with the user's own authority — so the validator, not the caller, is the
  boundary. The RE-1-style amendment must state the four checks as invariants, and must
  record two limits plainly: **read-only is enforced, not inherent** (the callstack carries
  writes), and **grants are per service, not per property**, with the projection allowlist
  standing in until the fine-grained capability track lands. A model-generated chain
  (MQ-5) changes the *generator*, not the boundary — which is the whole point of building
  the validator in MQ-1.
- **⚠⚠ Mia as a *writer* of realm data (MQ-D4a, lands with MQ-3).** Every duty above assumes
  Mia reads; `CreateEvent` makes it the first component to author a first-party row on the
  user's behalf. The amendment must name **two** controls, because they answer different
  questions: MQ-D6's **write grant** ("may Mia do this at all") and MQ-D7's **resolved-artifact
  confirmation** ("is *this* the row you meant"). ⚠ It must also record plainly that a written
  row is *not* contained the way an answer is — it syncs to every device and can trigger a
  reminder long after the utterance — so the blast radius of a misheard slot is durable, not
  transient. ⭐ Bounded by the fact that the only write intent is creating a reversible event;
  `DeleteEvent` and event editing are deliberately out (MQ-D4a).
- **Conversation history as a new sensitive local artifact** (MQ-D8) — device-scoped
  plaintext, deletable, not synced without opt-in.
- **Voice, when it arrives** — audio capture and the in-use plaintext of a transcript, per
  `hub-hardware-and-management-service.md` §9 and AV-D6.
- **A generative layer** — prompts as in-use plaintext; see `inference-service.md` §4.

## 5. Phasing

Every slice is provable with unit tests plus a system test against an in-process proxy; ⚠
the client-stack slices additionally need the Android smoke gate (MQ-D2).

- **MQ-1 — the spine, one source. ✅ SHIPPED 2026-08-11 — as-built in §7.** `:mia-service` module set; Mia's first client stack;
  `QueryPlan`/`Answer` types; the deterministic planner over **Drive files only** (name,
  type, date — `searchFiles` and the file index are shipped);
  `MockConversationRepository` replaced by the real implementation behind the unchanged
  `ConversationRepository` seam. ⭐ First real answer in the chat surface, on both Mia and
  Home's embedded chat, for free.
  ⭐⭐ **Ships the MQ-D10 validator**, even though the grammar cannot violate it — that is
  precisely when to build it (see MQ-D10). Lowering to a real callstack from day one is
  also what keeps MQ-D3 honest: a `QueryPlan` that never compiled to a chain would quietly
  become the second query language this decision exists to avoid.
- **MQ-2a — widen the sources. ✅ SHIPPED 2026-08-11 — as-built in §8.**
- **MQ-2b — the grants. ✅ SHIPPED 2026-08-11 — as-built in §9.** MQ-2 is complete.
- **MQ-2 — widen the sources.** Timeline places/moments, Fit workouts, Home device state.
  The rich cells built in M3 (`PlaceCard`, `PhotoGrid`) light up with real rows.
  MQ-D6 capability grants + their Settings UI land here, with more than one source to
  revoke.
  ⭐ **`QueryCalendar` (MQ-D4a) slots in here** *if* `:calendar-service` CA-1 has landed —
  it is an ordinary read source and costs a source adapter, nothing structural. ⚠ If CA-1 is
  not ready, this slice ships without it and the intent follows; the two tracks meet at a
  service boundary and neither blocks the other.
- **MQ-3a — device actions. ✅ SHIPPED 2026-08-11 — as-built in §10.** (`CreateEvent` is MQ-3b.)
- **MQ-3b — `CreateEvent`. ✅ SHIPPED 2026-08-12 — as-built in §11.** MQ-3 is complete.
- **MQ-3 — actions.** Mutating plans + the confirmation cell (MQ-D7) over the shipped
  `DeviceControlSource` ops. Routine invocation follows once the routines engine exists.
  ⚠⚠ **`CreateEvent` (MQ-D4a) also lands here, and it is the harder half** — it is the first
  *data-authoring* action, so this slice additionally owes MQ-D6's **write tier** (the grant
  UI grows a second line), MQ-D7's **resolved-artifact** confirmation cell, and the temporal
  grammar that MQ-D4 warns is per-language. ⚖️ Sequence the device half first: it exercises
  the confirmation machinery against an action whose intent and effect are the same thing,
  which is the cheaper place to get that machinery right.
- **MQ-4 — semantic retrieval.** Consumes `inference-service.md` — now its **IN-4**, after the
  C0 decisions re-shaped that phase map (`inference-service.md` §7.6). "find the beach photo".
  Degrades to MQ-1 behaviour when the capability is off.
  ⚠⚠ **C0 found that this cannot slot in behind the existing chain, which is what MQ-D5
  assumed.** The DSL has `equalTo`, `contains` and `inRange`; nearest-neighbour over a vector is
  none of them, and no predicate would make a *ranked* similarity query into a filter. Semantic
  retrieval needs a **dedicated op** — the `photosCapturedBetween` precedent — which the plan
  lowers to exactly as `FindPhotos` already does (`inference-service.md` IN-D12).
  ⭐ Label search, by contrast, *is* an ordinary MQ-2-shaped source adapter: "photos of cats"
  lowers to a `contains` over label rows and needs nothing new.
  ⚠ MQ-4 is therefore gated on IN-1…IN-3, none of which is built.
- **MQ-5 — optional generative layer.** A model as *planner* (utterance → `QueryPlan`) and
  optionally as answer phrasing, behind `InferenceService`. Strictly optional, strictly
  on-device or hub. ⚠ Keep MQ-D1's citation property: generated prose must accompany real
  rows, never replace them.
  - ⭐ **Optionally, and only here: model → chain directly** for the long tail of questions
    no intent covers. This is the payoff for MQ-D3's lowering and MQ-D10's validator — the
    generated chain meets exactly the same four checks the grammar's chains have been
    meeting since MQ-1, so the incremental risk is the *legibility* gap (MQ-D10's honest
    cost), not a new security boundary. ⚠ Constrained decoding into the callstack composite
    shape, never free-text parsed into one.
- **Later:** voice input flips `MiaCapabilities.voiceInput` (D4) with no query-layer change
  — a transcript is just an utterance; Skills widen MQ-D6 post-Rei.

## 6. Pointers

- [`home-and-mia-apps.md`](home-and-mia-apps.md) — §4 Mia IA, D3 (Skills deferred), D4
  (text-first / `MiaCapabilities.voiceInput`), D7 (OS integration).
- [`inference-service.md`](inference-service.md) — IN-D1 (the seam MQ-D9 rides), IN-3 (the
  index MQ-D5 consumes), IN-D5 (labels vs templates).
- [`home-device-service.md`](home-device-service.md) — the HD-3 follow-up
  `DeviceControlSource` ops and the `Pending`/`Failed`/`Unconfirmed` vocabulary MQ-D7
  inherits.
- [`audio-and-voice.md`](audio-and-voice.md) — AV-D6, where STT runs; the voice turn that
  later feeds this layer.
- [`core-chain-entity-typing.md`](core-chain-entity-typing.md) — the entity-aware
  `search`/`select` surface MQ-D3 lowers onto; `RequestChain.getCallstack(): List<Data>` is
  the reification the whole decision rests on.
- [`core-ordered-window-fusion.md`](core-ordered-window-fusion.md) — F1, which a generated
  `sortBy(key).take(n)` fuses through for free.
- [`core-deferred-properties.md`](core-deferred-properties.md) — `@defer`, which generated
  projections obey unchanged.
- [`control-ia.md`](control-ia.md) §6.2 — the one-line `AIService` sketch this and
  `inference-service.md` jointly replace.
- `milestones.md` §Mia — the original five-surface framing and the dependency list this
  doc argues is not on the critical path.
- [`timeline-services.md`](timeline-services.md) / [`place-geocoding.md`](place-geocoding.md)
  — the `Moment`/`Place` spine MQ-2 reads.
- [`calendar-app.md`](calendar-app.md) — §6 is the source of MQ-D4a; its §3 D1 (native
  schema, not iCal blobs) is what makes the calendar readable to the planner at all, §3 D2/D3
  is the temporal model the grammar resolves onto, and §6.4 owns the headless defaults the
  MQ-D7 cell renders. ⚠ Its **CA-1** gates both calendar intents.

---

## 7. As built — MQ-1 (2026-08-11)

The pipeline shipped as designed: `utterance → QueryPlan → callstack → validator → execute
→ MiaAnswer`. What follows is what the design did not say, in the order it was learned.

### 7.1 The grammar is two intents, and the boundary is a property of the chain DSL

MQ-1's scope reads "Drive files only — name, type, date". **Only two of those three are
expressible against the shipped file plane**, and the third is not a matter of effort:

- a **name** fragment pushes down as `contains` — the chain Drive's own search already runs;
- an image **time window** is exactly what the shipped `photosCapturedBetween` op answers;
- a **date filter over arbitrary files**, or a category filter beyond images, needs a
  *comparison* predicate, and the DSL has only `equalTo` and `contains`. There is nothing
  to lower onto.

⭐ **Closed for MQ-2 (2026-08-11): `inRange` landed in `:core`.** MQ-2 needed the same window
over Timeline, Fit and Calendar, which turned T-P2's one-caller arithmetic into a
four-caller one — so the comparison predicate this section says the DSL lacks now exists
(`core-operation-dispatch.md` §5), and the file-date gap below closes with MQ-2a's grammar
rather than needing a fourth bespoke op. The text that follows describes MQ-1 as shipped.

So `QueryPlanner` emits `FindPhotos` or `FindFilesNamed`, and **"files from last week" is an
explicit `NoMatch` that names what Mia *can* do** rather than quietly answering about
photos. ⚠ Widening the grammar ahead of a `:core` comparison predicate would only produce
plans that cannot be lowered — the honest place for that work is MQ-2, with its sources.

⚠ `FileCategory` cannot narrow a chain either: `File.Category` is a *constant* relation
registered without a value factory, so a file's category exists only as a derivation from
its name (`fileCategoryForName`). That is why the photo intent routes to an op rather than
to a predicate.

### 7.2 ⚠⚠ `CallstackMaterializer` cannot lower a chain that contains a predicate

The first lowering used `ExecutionContext.materializer` — the same seam a dynamic-property
relation uses. It produced a callstack that failed at execution with
`Could not handle protocol: tenshu/core/list`.

**Cause: `SimpleRequestChain` mutates its callstack in place, and `FilterRo` requires
copy-on-write semantics.** `FilterRo` builds the predicate on a *derived* chain, reads the
nested `TList` off it, and then appends its own `OperationDto` to the **original** — which
is correct against `RequestChainBuilder` (a `data class`, `copy()` per step) and wrong
against `SimpleRequestChain` (a shared `MutableList`). Under the mutating chain the
original has *already* grown the predicate list, so the callstack carries a stray top-level
`TList` that nothing can dispatch.

Dynamic-property relations never noticed because their chains are **linear** — no nested
arrays, so mutation is unobservable. ⚠ **This is latent for any future dynamic-property
chain that uses a predicate**, and it is not fixed here (a `:core` change with wide blast
radius, for a case nothing hits today). Recorded so the next person does not spend the same
hour: `QueryPlanLowering` builds over `RequestChainBuilder` directly, and
`QueryPlanLoweringTest.noPredicateListIsStrandedAtTheTopLevelOfTheChain` pins the shape.

### 7.3 The chain must start at `FileService`, not at `FileSystem`

`FileSystemRo.root` appends only its relation reference, while `FileServiceRo
.defaultFileSystem` appends the `ServiceTypeReference`. Rooting at `FileSystem.ID` yields a
callstack whose first step is an entity reference and dies with *"Entity reference … needs
to be called on a service"*. ⚠ Consequently the validator's service allowlist holds
`FileService.Relations.DEFAULT_FILE_SYSTEM` — **a chain names a service through the
reference that reaches it**, which is the id the walk actually sees.

### 7.4 The clock and the zone come from the caller

`askMia(utterance, nowEpochMs, timeZoneId)`. "Tomorrow" and "last summer" are answered
against the clock and calendar of the device the person is *holding* — the proxy may be a
hub in another timezone, or a desktop left running abroad. This is `routines-engine.md`
RE-D3's rule one layer up, and it is also what keeps the planner **pure**: 18 grammar tests
run with no IO and no clock.

⚠ **Seasons are northern-hemisphere meteorological.** Nothing in a realm says where the
user lives, so "summer" cannot be right for everyone. The mitigation is MQ-D3's
explainability doing real work: the answer quotes the resolved range back ("photos from
summer 2025"), so a user in Sydney sees the wrong months *named* rather than receiving a
confidently wrong set of photos. Naming the months by hand works everywhere.

⚠ There is deliberately **no `languageTag` param** — nothing would read it, and a second
locale is a new op id under the `RenewTaskLease` rule rather than an unused field.

### 7.5 What the validator ended up checking

`MiaChainValidator` takes a `Policy` (not a hardcoded set) precisely because MQ-2 replaces
`allowedServiceIds` with the user's revocable grants. Cost bounds needed one shape the
design did not anticipate: a chain is bounded either by a `take` **or** by a terminal op
that caps its own result, so the policy carries `boundingOperations`
(`photosCapturedBetween` → its `limit`) rather than searching for one operation id.

⚠ The projection check is an **allowlist**, not a denylist: `File.Data` / `File.Preview` /
`File.Thumbnail` are absent by construction, so the next content-bearing property somebody
adds is refused without anyone remembering to add it.

⚠⚠ `MiaChainValidatorTest` removes exactly one thing from the policy per case and asserts
the refusal names it — **a validator tested only on the positive side is indistinguishable
from `return Allowed`**, and in v1 it legitimately never fires.

### 7.6 The mock is not a fallback

`TenshuConversationRepository` answers *"I can't reach Control right now"* when the proxy is
unreachable. ⚠⚠ It deliberately does **not** fall back to `MockConversationRepository`:
invented photos and places rendered as real is precisely the shape
`NotConnectedTimelineRepository` had to be written to undo
(`ios-fit-timeline-maps-parity.md` P1). Three verdicts stay three sentences — *I did not
understand you* / *I understood and there is nothing* / *I could not look*.

⚠ **History is in-memory for the process.** MQ-D8 requires a delete affordance in the same
slice that makes transcripts durable; keeping this session-scoped honours "device-local by
default" now and leaves durability + deletion as one coherent later slice, rather than
shipping a history nobody can clear.

### 7.7 Wiring, and what it cost elsewhere

- `:mia-service{,-common,-client,-proxy}`, registered in `ProxyModule` (both halves — see
  `miaServiceCommonModule`'s KDoc for why the client registration alone is not enough) and
  in the Android + desktop `PlatformProxyModule` op factories, and in the iOS one since
  2026-10-02. ⚠ iOS has no model backend, so there the grammar plans every question and
  `photosLike` answers `NO_BACKEND`. ⚠⚠ The iOS factory passes `MiaActionOffer.WITHHELD`, so
  no action is offered there at all (§19) — which is what keeps a routine's typed refusal
  (`routines-engine.md` RE-D13) from ever being reached through a confirmation.
- `miaClientModule` + `miaPlatformClientModule` (Binder / UDS), included **after**
  `miaModules()` so the real repository overrides the mock. Home includes the two schema
  configs and the binding instead of a second client stack, so its embedded *Ask Mia*
  answers for real too.
- ⚠⚠ **`mia-android`'s manifest was missing `<queries>` for Control and the
  `ClientCallbackService`** — both silent failures. Added.
- Mia joined `BundledAppCatalogue`: the "no Mia entry" note there was waiting for exactly
  this (`wireSchemaAnnounce` is what gives the registration trigger a handshake to fire on).
  ⚠ Its declared permission is **`askMia` on `tenshu/mia/service`**, not the services it
  reads — naming file-service would describe a call Mia never makes.
- Mia **joined the Android smoke gate** (MQ-D2), and passes it. ⚠ That costs its canary role:
  the un-built set is now Fit and Contacts, still non-empty but thinner.
  ⚠ **Mia is expected to WARN on step 4.6 (schema announce), structurally and permanently.**
  The announce is a *session preflight* that rides ahead of the first op, and Mia issues no
  op until the user types — which a smoke run does not do. Its step-4.5 schema-version
  beacon still carries the lockstep signal, and the script now says so; nobody should chase
  this twice.

### 7.8 Format and threat model

No existing composite changed shape. `SchemaShapeBaseline` gains three entries
(`MiaAnswer`, `MiaFileHit`, `askMia`'s params), all at `tenshu/mia/service` **version 1** —
so HR #9 is satisfied with **no `TENSHU_STORAGE_FORMAT_VERSION` bump and no migration**: a
brand-new service at v1 reshapes nothing. No relay redeploy (the 426 gate reads
`RELAY_PROTOCOL_VERSION`, untouched).

Threat model: **A39 + T-MQ-01/02** (§8.22) — Mia as the first cross-service reader, and generated
chains as a confused-deputy surface whose boundary is the validator rather than the caller.

### 7.9 Left for MQ-2 and beyond

- MQ-D6's per-service grants: the `Policy` seam exists, the Settings UI does not.
- Nothing reads Timeline, Fit, Home or Calendar yet — the sources are MQ-2's slice.
- A tapped citation does not open Drive; the answer names paths but has no navigation.
- The proxy-side name search is still a full tree walk (`RecursiveListWalk` loses the
  projection), so it inherits Drive's search cost profile exactly.


---

## 8. As built — MQ-2a (2026-08-11)

Four sources — Timeline moments, Fit workouts, Places, Home devices — and the answer shape
that stops a fifth from costing anything.

### 8.1 One hit type, discriminated, replacing `MiaFileHit`

MQ-1's file-specific hit would have meant **a new list field on `MiaAnswer` per source** —
five positional fields on a wire composite that grows every time Mia learns to read
something. `MiaHit { kind, reference, title, subtitle, at }` makes adding a source cost
**zero wire shape**.

The collapse is honest rather than lossy because of what a citation is *for*: the cells
render a title, a subtitle and a glyph, and the tap-through needs an address. `PlaceCard`
wants a name and a detail line, exactly like a file row does. ⚠ `reference` carries the
**owning service's own** identifier (a path, a `placeId`, a `momentId`) — Mia never mints a
routing vocabulary of its own.

⚠ This reshaped a wire type, so `MiaService` went to **v2 with an empty migration step**.
Nothing is stored — but the floor is *derived from the registered chain*, and a bumped
service with no chain sits below its own floor, which is a store **wipe**. The `SyncService`
v2 precedent.

### 8.2 ⚠⚠ The service allowlist takes two different id shapes

The validator refused all four new sources with `service not granted` on the first run.
`ServiceRo.serviceRelation` prepends the **service's own id**, so a chain reaching
`service.moments` emits a `ServiceTypeReference` for `tenshu/timeline/service`. The file
plane is the odd one out: `defaultFileSystem` is a *service-to-service* relation, so what
lands in the callstack is that **relation's** id and no bare service id at all — which is
what MQ-1's single entry recorded, and why it read as a general rule when it was a special
case. Listing the wrong one of the two refuses every chain from that source.

### 8.3 ⚠⚠ A type needs an `roFactory` to be a *predicate receiver* — 15 did not have one

`filter<Moment> { … }` died on `class CompositeRo cannot be cast to class Moment`, thrown
from inside `FilterRo`, naming neither the module nor the registration responsible.

**`dtoFactory` builds the row when it is READ; `roFactory` builds the RECEIVER the predicate
lambda runs against.** A type registered with only the first reads perfectly — rows
materialise, projections work — and is silently **unfilterable**. Worse, a *client* module
registering a bare `CompositeRo` **shadows** its own common module's typed one, because the
later config wins at lookup.

⚠ The distinction was entirely undocumented and had been got right by accident: `Workout`,
`HomeDevice` and `FileModification` carried `object : CompositeRo(…), X {}` while `Moment`,
`Place` and a dozen others carried `CompositeRo(…)`. That is not a difference anyone can
hold in their head.

**`TypedPredicateReceiverTest` now judges the whole service graph** and found **12 more**
beyond the three MQ-2a needed — across health, identity, notification and map-region, every
one a latent landmine for the first person to filter that type. All fixed; the guard prints
the exact replacement. ⚠ Zero shapes changed (the baseline diff proves it): these are
RO-construction only, with no wire impact.

⚠ Coverage is the service graph `:system-test-utils` wires — `fit`, `timeline`, `logging`,
`ingest`, `storage` are absent from it and remain unjudged.

### 8.4 ⚠ Calendar is NOT an ordinary source adapter — MQ-D4a is wrong about this

MQ-D4a says `QueryCalendar` "is an ordinary read source and costs a source adapter, nothing
structural". It is not, for two independent reasons:

1. **`Event.startLocal` is a `string`**, not an instant — a `(LocalDateTime, tzid)` pair per
   `calendar-app.md` §3 D2/D3. `inRange` is numeric, so it would return `false` for every
   row and answer *"nothing on tomorrow"* for a full calendar. Silently.
2. **A recurring event has no occurrence rows at all.** Occurrences come from the CA-1
   expander, so "what's on tomorrow" is not a row filter under any predicate.

Deferred out of MQ-2a with that reason recorded rather than shipped half-working. It needs
its own slice built on the expander.

### 8.5 What the grammar routes, and in what order

Specific-noun-first — device and fitness nouns name exactly one source and are almost never
incidental; a photo word or a bare leftover is the vaguest signal, so they resolve last.
⭐ A **bare time window with no noun** is the "what did I do then" question, which reads as a
fallback and is in fact the most natural phrasing there is. Weekday support landed so the
doc's own "last Saturday" example resolves — ⚠ and *today* deliberately does not count as
"Saturday" when it is Saturday.

⚠ A workout is filed by when it **started**: an activity spanning midnight belongs to the day
you set out on, and filtering on either end would put it in both windows.

⚠ Devices read the inventory only. Live state is a separate `DeviceState` row keyed by the
same `deviceId` — the DSL has no join, and inventing one for a two-list lookup would be a
query language, which MQ-D3 exists to avoid. Commanding a device is MQ-3, behind MQ-D7.

### 8.6 Still open after MQ-2a

- **MQ-2b**: MQ-D6's per-service grants + Settings UI. The `Policy` seam exists and its
  `allowedServiceIds` is still a constant.
- `QueryCalendar` (§8.4) and MQ-1's file-date gap — `File.CreatedAt` is a stored *property*,
  not a schema field, so no chain predicate reaches it; it needs a chain accessor like
  `File.name` has.
- A tapped citation still does not open the owning app.


---

## 9. As built — MQ-2b (2026-08-11)

MQ-D6's grants, which is what MQ-2 had left.

### 9.1 A grant is an ordinary realm preference

One `Preference<Boolean>` per source (`MiaSource`), **realm-scoped** — revoking on the phone
revokes everywhere, which is the user's evident intent — over the existing `RealmSetting`
rows. No new storage, no new wire type, no format movement.

⚠⚠ **Granted by default.** Mia shipped able to read all five in MQ-1/MQ-2a, so defaulting to
revoked would silently break a working assistant on upgrade and hand the user a broken thing
to fix rather than a working thing to restrict. MQ-D6's own wording is that `read` is the
default.

⚠⚠ **And "absent means granted" is the one place that must not fail closed.** The row exists
only once the switch has been touched, so a never-configured realm grants everything. The
fail-closed posture lives one layer down, in the validator, which refuses anything not on the
allowlist the grants produce.

### 9.2 The refusal happens in *planning*, and names the source

MQ-D6 says a revoked source "drops out of planning entirely — the intent becomes unanswerable
and Mia says why, rather than silently returning less". So `QueryPlanner.plan` takes the
granted set, and a plan whose source is revoked becomes a `NoMatch` reading *"I understood
that, but I'm not allowed to read your timeline — you can turn that back on in Mia's
settings."*

⚠⚠ **Not an empty answer.** Answering `answered` with zero hits would assert an absence we
never established — telling the user their timeline is bare when it is full. That is the
distinction MQ-D4's no-match verdict exists to protect, applied to permissions.

⚠ To keep the check in one place, `QueryPlan` gained a `source` rather than the lowering
deriving it: by lowering time the only thing left to say is a generic refusal.

⚠ The message names the source in the **user's** word ("timeline", "workouts"), never the
service id — E2g's fence banner already established that printing an internal
`tenshu/…/service` path at a user is worse than saying nothing.

### 9.3 Two checks, and only one is the boundary

`MiaChainValidator.Policy.allowedServiceIds` is now **derived from the same grants**
(`policyFor(granted)`) — which is why the validator took a policy rather than a constant from
the start. The planner's check answers *"should Mia have tried"*; the validator's answers
*"may this callstack run"*. Belt and braces, and only the second is a security boundary.

⚠ Grants are read **per question, never cached**: a revocation must take effect on the next
question, which is what flipping a switch plainly implies. It is a handful of point lookups
against rows that are almost always resident.

### 9.4 The switches

Mia's Settings gains a *What Mia can read* card — one switch per **service**, because that is
the only granularity the platform has. ⚠ The copy says so plainly rather than implying
per-file control the system cannot enforce, and it states the consequence: Mia stops using
the source and *says so* rather than pretending there is nothing there.

⚠ With no proxy the switches render **on and disabled** — truthful, because with nothing to
read there is nothing to grant or revoke; showing them off would suggest Mia had been
restricted when it has not. Home's embedded chat gets the same binding, so one set of grants
governs both surfaces.

### 9.5 Deliberately not done

- **The write tier.** MQ-D6 was amended to `(service, read | read + write)` for `CreateEvent`,
  but no write intent exists yet, so the second line would be a switch nothing consults. It
  lands with MQ-3.
- **Control's app surface.** MQ-D6 wants the grants visible there too; Mia's own Settings is
  where a user looks first, and the Control surface is a second consumer of the same rows.
- ⚠ **Desktop subject identity is still weak** (MQ-D10): `UnixSocketServer` hardcodes the
  `clientId`, so per-service grants cannot be enforced against a reliably identified subject
  there. That is app-registration work, unchanged by this slice.


---

## 10. As built — MQ-3a (2026-08-11)

The device half of MQ-3, sequenced first exactly as the phase note says: it exercises the
confirmation machinery against an action whose intent and effect are the same thing.

### 10.1 ⚠⚠ The action does not lower into the chain — it cannot

MQ-D10's op allowlist is reads-only, and that is *enforced, not inherent*: the same callstack
shape carries every write in the platform. So a `ControlDevice` plan lowers to the **ordinary
device search** — the same read `FindDevices` uses, validated identically — and the write is
not in that chain at all.

⭐ That fell out better than expected. Resolving *which device the user meant* is genuinely a
read, so it belongs in the validated path; only the resolved action needs holding. The turn
splits cleanly:

```
askMia          → read, resolve to exactly one device, return a MiaAction   (nothing happens)
confirmMiaAction→ issue the command                                          (the tap)
```

### 10.2 The token is a narrow capability, by construction

`ConfirmMiaAction` takes **only a token**. It cannot name a device, a verb or a value — the
proxy resolved those before showing them — so the op cannot command an arbitrary device even
though it is an ordinary op anyone can call.

⚠ The alternative (client passes the resolved fields back) was rejected: it would have made
Mia's op a second, worse `IssueDeviceCommand`, and "confirm what will actually happen" would
have been a UI convention rather than a structural property.

⚠ **Single-use and expiring.** A spent token is refused ("that's no longer waiting to be
confirmed"), and a pending action lives 5 minutes. That is a *second* bound on top of
`DeviceCommand.STALE_WINDOW_MS`: the 2-minute window stops a backlog-replayed command
actuating late, this stops a stale *intent* being issued at all. ⚠ The registry is in-memory
and dies with the proxy, which is correct — a pending intent is not durable state, and the
honest answer to a tap whose action has gone is "ask me again".

### 10.3 What the grammar refuses, and why

- ⚠⚠ **"is the kitchen light on" is a question.** It contains "on"; reading that as a command
  and switching the light on would be the worst possible misreading. The **verb** is what makes
  an utterance an instruction, so a bare on/off word without one stays a read.
- ⚠⚠ **Two matching devices are never guessed between.** "turn off the lamp" with a Kitchen
  lamp and a Bedroom lamp lists both and asks. This is exactly where a keyword router picks
  one and is confidently wrong, and here the cost is physical.
- ⚠ **"toggle" is refused with its reason.** `home-device-service` ships `setPower` rather than
  `toggle` because a flip is relative to a possibly-stale reading; an utterance is even worse
  placed to know the current state than a UI control is. Mia only ever expresses absolute
  intent.
- MQ-D6 composes for free: a revoked *Devices* grant stops the action before resolution, so
  there is nothing to tap.

### 10.4 Execution reuses the shipped op

`ConfirmMiaAction` dispatches to `IssueDeviceCommand`'s own implementation rather than writing
a `DeviceCommand` row itself — that op stamps `issuedAtEpochMs` and `issuedByDeviceId`, which
the hub's staleness window and consumed journal key off. Re-writing the row here would
duplicate those rules somewhere they could drift, and MQ-D7's "reuse `DeviceControlSource`"
is precisely about inheriting the correlation semantics.

⚠ **A direct call has to know the op's kind.** `IssueDeviceCommand` is a *sync* implementation;
assuming async cast-failed at runtime, a long way from the assumption. The dispatcher normally
hides this and a direct call does not.

⚠ All it can honestly claim is that the command was **issued**. Whether the bulb moved arrives
later on the device's state row, correlated by `commandId` — the `DeviceControlSource`
contract, unchanged.

### 10.5 ⚠ MQ-D6's "authors no realm row" is not quite right

MQ-D6 justifies keeping `DeviceAction` out of the write tier by saying it "commands a device
through the shipped `DeviceControlSource` ops and authors no realm row". It **does** author a
row — `IssueDeviceCommand` writes a `DeviceCommand`, which syncs.

The *distinction* still holds, and it is the one MQ-D6 actually argues: a command row is
machinery, not the user's data, and "changes the world" is a different fear from "writes your
data" with a different remedy. So `DeviceAction` stays out of the write tier and MQ-3b's
`CreateEvent` is still the first thing that needs it. Only the wording is wrong.

### 10.6 Format

`MiaService` → **v3** with an empty migration. ⚠ Even the *optional* `action` field is a
positional reshape — composites carry no field tags, so an old reader mis-parses everything
after the insertion point rather than ignoring it. Baseline: Mia's four types plus the new op;
nothing else moved.

### 10.7 Left for MQ-3b

`CreateEvent` — the harder half, and it owes all three of the things MQ-D4a names: MQ-D6's
**write tier** (the grant UI grows its second line), MQ-D7's **resolved-artifact** cell over
service-owned defaults, and the per-language temporal grammar. ⚠ And §8.4's finding stands in
its way: `Event.startLocal` is a string and a recurring event has no occurrence rows, so
`QueryCalendar` needs the CA-1 expander before either calendar intent is buildable.


---

## 11. As built — MQ-3b (2026-08-12)

`CreateEvent`: the first intent that **authors user data**.

### 11.1 ⚠ §8.4 does NOT gate this, contrary to what MQ-3a's §10.7 said

§8.4 found that `Event.startLocal` is a **string** and that a recurring event has no occurrence
rows. Both block `QueryCalendar` — the *read*. **Neither blocks the write**, and the reason is
worth stating because the note said otherwise:

- A scheduling grammar's natural output is a **`LocalDateTime`**, which is exactly what
  `startLocal` *is*. The string typing that makes the field unfilterable makes it trivially
  writable.
- Recurrence expansion is a read-side concern. Writing a single event never touches it.

So MQ-3b shipped without CA-1 movement, and `QueryCalendar` remains the thing that needs the
expander.

### 11.2 A scheduling grammar looks FORWARD; the search grammar looks BACK

`EventTimeGrammar` is a separate object from `TimeGrammar`, and it has to be. `TimeGrammar`
resolves "saturday" to the most recent one *that has passed*, because you ask about what you
did. Here it is the *next* one, because you schedule what you will do. ⚠ Sharing one resolver
would have made one of the two silently wrong — and the wrong one would have been the write,
putting every event in the past.

⚠⚠ **A bare hour is ambiguous and the convention is only defensible because of the cell.**
"at 3" reads as 15:00 (1–7 → afternoon, 8–12 → morning), which is what every calendar app
converged on — but the cost of being wrong is a reminder at 03:00 three weeks later. It is
acceptable *only* because MQ-D7's confirmation shows the resolved time before the row exists.
Never adopt that rule anywhere the user does not see the result.

⚠ **A missing time is asked for, never guessed.** A read with a missing slot returns a wrong
answer the user ignores; a write with a missing slot creates a wrong row that persists and
fires. "When?" is the answer.

### 11.3 The resolved-artifact confirmation, and one thing it cannot say

MQ-D4a: the cell must show the row that will exist — the actual calendar and end time, not the
partial utterance. So Mia reads the **same preference rows `SaveEvent` reads**
(`DefaultCalendarId`, `DefaultEventDurationMinutes`), displays them, and passes them back
**explicitly** at execution.

⭐ Passing them explicitly is what makes the confirmation *binding* rather than a good-faith
prediction: if the default calendar changes between the cell and the tap, the event still lands
where it said it would.

⚠⚠ **No reminder is named, and MQ-D4a expects one.** `SaveEventImplementation` attaches none —
reminders are separate `Reminder` rows written elsewhere — so claiming one would be exactly the
failure the resolved-artifact rule exists to prevent. The cell says nothing about reminders
until something actually creates them.

⚠ **No default calendar → refuse before offering.** `SaveEvent` throws in that case, and a
confirmation whose button is guaranteed to fail is worse than an honest no.

### 11.4 The write tier

⚠⚠ **Removed 2026-11-19** (MQ-D6's second amendment): MQ-D7's card is the only gate for a write,
and the Calendar read grant is the only switch. The section below is the as-built of what was removed.

`MiaSource` gains `CALENDAR` and an optional `writePreference`. ⚠ **Only sources that can
actually be written carry one** — a switch nothing consults implies a capability the system
does not have, so the second line appears for Calendar alone.

⚠⚠ **The write grant defaults to FALSE, the opposite of the read grant, and both defaults are
right.** Reading was the shipped behaviour, so defaulting it off would break a working
assistant; writing has never happened, so silence means no. ⚠ Write also implies read — a write
intent resolves its slots against existing data first, so a write grant without the read one is
unsatisfiable and is treated as absent (test-pinned).

⚠ The refusal names *which* permission is missing: "I'm not allowed to add things to your
calendar" is actionable where a generic no is not.

### 11.5 ⚠⚠ A direct call to another op must know its KIND — twice now

MQ-3a assumed `IssueDeviceCommand` was async; it is sync. MQ-3b assumed `SaveEvent` was async;
it is sync too. Both compiled and both cast-failed at runtime, a long way from the assumption,
because `evaluateCallstack` normally picks the right arm and a direct call does not.

Two for two, so the guess is no longer worth making: `dispatchOperation(...)` handles either
arm and returns `false` when the op is genuinely absent — so a caller says "I can't reach that"
rather than reporting a success nothing performed.

### 11.6 ⚠ A title is not a query

`eventTitle` deliberately does **not** strip the stop-words a search query strips. "add lunch
with anna" must produce *"lunch with anna"*, not *"lunch anna"* — a query wants filler removed,
a title is free text the user reads back. The two look like the same operation and are not.

### 11.7 Format

No schema movement at all: `CreateEvent` reuses MQ-3a's `MiaAction`/`ConfirmMiaAction`, and the
grants are preference rows. `MiaService` stays at **v3**.

### 11.8 Still open

- ✅ **`QueryCalendar` — SHIPPED, §15.** ⚠⚠ §8.4's "blocked on the string-typed `startLocal`" was
  wrong about the blocker: the occurrence a question asks about **is not stored at all**, so no
  predicate over any typing of that field could have answered it (§15.1).
- **`DeleteEvent` and editing** are deliberately out (MQ-D4a): deletion by utterance carries all
  the misheard-slot risk and none of the payoff, and editing needs a disambiguation turn on top
  of a write.
- **Recurrence** ("every Tuesday at 9") — `SaveEvent` takes a `recurrenceRule`, but the grammar
  does not produce one yet.
- ⚠ The confirmation's date/time is **unlocalised** (`2026-07-16 13:00`), which is the same
  ADR-0016 debt MQ-D4 flags for the grammar itself.

---

## 12. As built — Track A, slice A1: photos by place (2026-08-12)

✅ **Merged.** **Scope:** `:file-service` + `:file-service-proxy` + `:file-service-client`
+ `:mia-service` + `:mia-service-proxy`. No wire reshape, no version bump, no relay change.

> "Show me my pictures taken in Munich" — the question that opened this track, answered with **no
> model, no geocoder and no network call**.

### 12.1 ⭐ Two reads, and the join is Mia's

The obvious implementation is a `photosAtPlace(name)` op in `:file-service`. It is the wrong one:
`:file-service` would have to know what a `Place` is, which makes the file service depend on the
place service and hard-codes one product's idea of "at" into the storage layer.

What shipped instead is two ordinary reads with the join in the planner, which is exactly the
division MQ-D2 asks for — the proxy owns the join, each service owns only its own rows:

1. **Stage one** resolves the *name* against the places the user has actually been
   (`Place.label` contains "munich") — the same `FindPlaces` chain MQ-2a already ships, reused
   verbatim via a shared `lowerPlaceSearch`.
2. **Stage two** asks `:file-service` for photos near each resolved **coordinate**.

`PhotosNear` therefore takes `(latE7, lngE7, radiusM, limit)` and no name at all. The file service
never learns that places exist.

⚠ **This is why the radius query had to be an op rather than a chain.** A radius is not expressible
with `equalTo`, `contains` or `inRange` — the three predicates the DSL has — and it is not a
predicate at all but a *ranked* distance. The same wall MQ-4 hits with nearest-neighbour search
(IN-D12), met early and in its cheapest form.

### 12.2 ⚠⚠ The honest limit, stated in the answer itself

Mia finds photos near **places you have been**. A photo taken in a city the user never dwelt in has
a coordinate but no `Place` to match it against, so it is not found.

That is a real limitation and it is not hidden: an unknown name is answered *"I don't know a place
called 'Lisbon'"*, never as an empty result. Those are different answers, and conflating them is
what makes an assistant feel like it is lying — the photo **is** there.

⚠ Rejected: falling back to the plain photo search when no place resolves. It would return every
photo the user owns in answer to a question about Lisbon, which is the confidently-wrong failure
this whole layer is built to avoid.

The explanation names what was searched around — *"Searched your photos taken around 'munich' (near
München Marienplatz, München Hauptbahnhof)"* — so the user can check the question Mia answered
against the one they asked (MQ-D1).

### 12.3 Every matching place, one fixed radius

Stage two runs against **every** place stage one matched, not the best one: "Munich" legitimately
matches a venue, a station and a district, and picking one would silently answer about a corner of
the city. Results merge and de-duplicate by path, then cap at the plan's limit.

⚠ The radius is a constant 500 m and deliberately **not** scaled by `Place.accuracyM`: that field
describes how precisely the *dwell* was located, not how large the venue is, so scaling by it would
make a poor indoor fix sweep a wider area than a clean one — exactly backwards.

⚠ Distance is `PlaceProximity.distanceMeters` (haversine), reused rather than re-derived. A bounding
box would have been cheaper and wrong: a degree of longitude shrinks with latitude, so the box is
wider than it looks and quietly admits photos that are not in the place asked for.

### 12.4 The grammar: an anchor word is required

`placeAnchor` fires only after an explicit **"in" / "at" / "near" / "around" / "from"**. A bare
leftover stays a *name* search — "photos beach" means files called beach, not photos taken at a
place called beach — and guessing between the two is the failure MQ-D4 exists to prevent.

⚠ **"from" is in that set even though it also introduces a time** ("photos from yesterday"), because
"my pictures from Munich" is how people actually ask. It is safe by construction: the residue after
the anchor has time words stripped, so a temporal "from" leaves nothing behind and the plan falls
through to the ordinary windowed photo search. Pinned by a test.

### 12.5 ⚠ The second chain is validated too

Stage two builds its own callstack and passes it through `MiaChainValidator` with the same policy.
A chain Mia assembled itself is not more trusted than the first one — the validator is the boundary,
and a boundary with an exception in it is not one. `PhotosNear.ID` joins the allowlist and the
bounded-operation list (its bound parameter is `LIMIT`).

### 12.6 What is proven

- **6 op tests** (`PhotosNearOperationTest`, over the wire): a real JPEG's EXIF parsed at upload →
  coordinate on the row → found again by radius; outside-the-radius; nearest-first ordering; the
  limit; not-an-image; and ⚠⚠ a coordinate-less photo, which must not read as `(0,0)` and match a
  query near the Atlantic.
- **6 end-to-end tests** (`AskMiaPhotosAtPlaceTest`): utterance → plan → two chains → citations,
  including the unknown-place answer, the multi-place sweep and the "a bare photo request is still
  every photo" regression guard.
- A new `exifJpegAt(lat, lng)` fixture in `:file-service-test-utils` seeds photos through the real
  upload path, so the tests exercise `readExifLocation` rather than planting the coordinate.

⚠ **Not proven:** anything on a device. Whether real photos in a real realm carry coordinates at all
is T-P4's open question (`timeline-photos.md` §11.7), and this feature inherits it exactly — a realm
whose photos have no EXIF location will answer "no photos there" forever, correctly and uselessly.

### 12.7 Format

No composite changed shape. `PhotosNear` is a **new** operation schema, so the baseline gains a line
and no version moves (HR #9's reshape rule is not triggered; `SchemaShapeBaselineEnforcementTest`
confirms "1 new type" rather than a changed one).

### 12.8 File map

| File | Change |
|---|---|
| `services/file/file-service/.../system/PhotosNear.kt` | new — the op, coordinate-only by design |
| `services/file/file-service-proxy/.../PhotosNearImplementation.kt` | new — tree walk + haversine + nearest-first |
| `services/file/file-service-proxy/build.gradle.kts` | `:place-service` (the schema module, for `PlaceProximity`) |
| `services/file/file-service-client/.../PhotosNearRo.kt` + module | the client Ro |
| `services/file/file-service-test-utils/.../ExifPhotoFixture.kt` | new — `exifJpegAt(lat, lng)` |
| `services/mia/mia-service/.../QueryPlan.kt` | `FindPhotosAtPlace` |
| `services/mia/mia-service/.../QueryPlanner.kt` | anchor words + routing |
| `services/mia/mia-service-proxy/.../QueryPlanLowering.kt` | shared `lowerPlaceSearch`, new `lowerPhotosNear`, policy |
| `services/mia/mia-service-proxy/.../AskMiaImplementation.kt` | the two-stage execution |

### 12.8b Track B built on this

B4 (`takeout-import-and-recall.md` §6) generalised the two-stage join to moments — "what did I do
in Paris", "when was I last at the gym" — and `AskMiaImplementation.placeJoin` is now shared by
both. ⭐⭐ Its stage two is the **first nested-field predicate** in the codebase
(`filter<Moment> { subject.id equalTo … }`), which works.

### 12.9 Still open in Track A

- **Photos from places you have never been** — needs a geocoder, i.e. `place-geocoding.md`'s
  reverse path run *forward* (name → coordinate). ⚖️ That is an egress decision, not a code one.
- **iOS and desktop capture location.** `readExifLocation` is JPEG-only (`ExifGps.kt`), so an iPhone
  HEIC carries its coordinate in an ISO-BMFF box this parser does not read. Desktop uploads work
  today whenever the file still has its EXIF intact.
- **Nothing renders this yet** — the answer is citations in Mia's own surface; a "photos near here"
  entry point in Drive is a separate slice.

---

## 13. As built — MQ-4: "photos like a sunset over water" (2026-08-14)

✅ **Merged.** **Scope:** `:mia-service` (a source, a plan, the grammar),
`:mia-service-proxy` (lowering, policy, the answer mapper), `mia-shared-ui` (one Settings row).
**Still no model** — `FakeInferenceBackend` all the way down.

MQ-4 has been blocked since MQ-1 on an op that did not exist. IN-4b built it; this is the
utterance-to-citation half.

### 13.1 ⚠⚠ A third grant, and it is what forced the validator to change

`MiaSource.VISUAL_SEARCH` is separate from `LABELS`: a label is something a model already wrote
down, while this runs a model *on demand* against the user's question and ranks their whole
library. Different enough that folding them would have made enabling the cheap one enable the
expensive one.

⚠⚠ **It is also the first time two sources share a service**, and that broke an assumption nothing
had written down: `policyFor` derived the validator's allowlist from *granted services*, so with
both sources on `InferenceService` a chain passes the service check on **either** grant. Revoking
visual search while keeping labels would have changed nothing the validator could see — the switch
would have been decorative at that layer.

**So `policyFor` now narrows the *operation* allowlist per grant too**, and `photosLike` drops out
when `VISUAL_SEARCH` is revoked. ⚠ Defence in depth, not the primary control: the planner already
refuses an ungranted source *by name*, which is the answer the user should get. This is what
catches a planner bug.

⚠ The general rule this leaves behind: **one grant per service was load-bearing and nobody knew
it.** The next source added over an existing service owes the same check.

### 13.2 "Like" and "of" are different questions, and there is no fallback

| Utterance | Intent | Reads |
|---|---|---|
| "photos **of** a cat" | a tag a model wrote | `MediaLabel` rows (IN-4a) |
| "photos **like** a sunset over water" | rank the library against a description | `photosLike` (IN-4b) |

⚠⚠ **Falling back from label search to visual search when the first finds nothing was deliberately
not built.** It is defensible UX and it breaks MQ-D3: the plan is what the user is *shown*, so a
silent second search would make the explanation describe something other than what ran — and it
would cross a grant boundary without saying so.

⚠ The explanation says **"Photos that look like …"**, never "of". The user is about to be shown
ranked guesses rather than rows carrying the word they typed, and the sentence is the only thing
setting that expectation before results land.

### 13.3 ⚠⚠ The refusal survives the trip

`photosLike` throws rather than returning an empty list (IN-4b §16.2), and `AskMiaImplementation`
now maps `SemanticSearchUnavailable`'s four reasons to four different sentences. Flattening them
into the generic *"I could not search your files just now"* would have undone one layer above
exactly what IN-4b won one layer below.

Each line names something the user can do — turn it on, wait for a pass, install a model. ⚠ Never
the reason token itself: `notIndexed` is our word, and an unknown reason falls back to the generic
line rather than guessing a specific one (MQ-D4).

### 13.4 ⚠ The score is computed and never shown

A hit carries no similarity. *"82% similar"* reads as a measured confidence, and it is a raw cosine
in one model's space — a number whose scale is meaningless to a user, and which `models.md` §3.7.2
shows never even reaches p = 0.5 on a real library. **The ordering is what the score is for.**

### 13.5 What is proven

- **8 end-to-end tests**, utterance → plan → validated chain → op → citations. Half are about the
  op *refusing*, because that is the half a careless mapping would have lost.
- ⚠⚠ **The validator refused the first run** — "chain is unbounded: no take and no bounding
  operation". Registering an op in `allowedOperationIds` is not enough; an op returning a list must
  declare *which param caps it*. Third op to need that, first to forget it.
- ⚠⚠ **A test seeded the wrong string and produced a confident wrong winner rather than an error.**
  The fake embeds bytes, so `"photos like a sunset over water"` reaches the op as
  `"sunset over water"` — the grammar eats the anchor *and the article*. The corrected tests now pin
  the planner's residue end-to-end as a side effect.
- ⚠ Both exhaustive `when`s over `MiaSource` failed to compile the moment the source was added —
  the planner's user-facing label and Mia's Settings row. That is the design working, exactly as
  IN-4a recorded.
- Full gate green (1900 tasks); `iosKotlinCheck` green.

### 13.6 Still open

- ✅ **Wired 2026-08-14** (`inference-service.md` §17). This line used to say production DI did not
  register the factory; it does now, against a deliberately empty backend registry.
- ✅ **Visually verified 2026-08-15 — §14.** It found six defects, five of them invisible to the
  suite.
- The grammar is three anchor words. "Photos like X" is not how everyone would ask, and the
  alternative — inferring visual intent when a description is not in any vocabulary — needs the
  vocabulary to exist first (`models.md` §3.7.4).
- Content ∧ place ("photos like a sunset, in Munich") remains unexpressible (§13.2's table is the
  reason: "like" and "in" are separate arms and only one can win).

---

## 14. Verified on a device — the first click-through of the whole track (2026-08-15)

**Scope:** an emulator pass over `master` (all nine apps installed, MQ-4 in), typing ~20 utterances
into Mia's chat and reading what came back — **and the six fixes it produced**, which shipped in the
same PR and were re-verified on the same device (§14.9).

⚠⚠ **Every slice MQ-1…MQ-4 shipped saying "not visually verified", and this is what that was
hiding.** The pipeline is sound — routing, grants, refusals and the validator all behaved as the
as-built sections describe. What broke is everything *between* the layers: two sentences that
compose into a lie, a refusal that points at the wrong switch, and a chat you cannot read while the
keyboard is open. None of it is reachable from a unit test, because every layer is individually
correct.

### 14.1 ⚠⚠ The refusal is rendered as an empty result — §12.2 undone one layer up

> *"I don't know a place called "paris", so I can't tell you when you were there. **— nothing
> matched.**"*

Both halves of the sentence are shipped code doing what it was told:

| Layer | What it does |
|---|---|
| `AskMiaImplementation.placeJoin` | returns `VERDICT_ANSWERED` + the `unknownPlace` text + **zero hits** |
| `TenshuConversationRepository.bodyOf` | appends `" — nothing matched."` to any `ANSWERED` with no hits |

§12.2 is explicit that *"I don't know that place"* and *"there is nothing there"* are different
answers and that conflating them "is what makes an assistant feel like it is lying — the photo
**is** there". The proxy kept them apart and the repository glued them back together.

⚠ It fires on **every** unknown-place path — `RecallAtPlace`, `FindPhotosAtPlace`, and (via §14.4)
any utterance that falls into the place arm by accident, which is where it does real damage.

**Fix:** the unknown-place branch owes `VERDICT_NO_MATCH`, which `bodyOf` already renders bare.
`MiaAnswer`'s own KDoc calls that verdict "a first-class outcome, not an error" — this is the case
it was for. ⚠ The general shape: **a verdict is not a synonym for "the op succeeded"**, and any
future refusal returned as `ANSWERED` inherits this bug.

### 14.2 ⚠⚠ The visual-search refusal names a switch that is already on

Asking *"photos like a sunset over water"* answers:

> *"Searching photos by what they look like is switched off — you can turn it on in Settings."*

Mia's Settings, two taps away, shows **Photo search by appearance — on**. So does every other
grant; they are all on by default (MQ-2b).

The sentence is the `NO_CONSENT` arm of `semanticUnavailableText`, and `NO_CONSENT` is **IN-D3's
inference consent** (realm *and* device, absence = NO) — a different switch, in a different app,
from `MiaSource.VISUAL_SEARCH`. §13.3's standard for these four sentences is that each "names
something the user can do"; this one names something the user has already done.

⚠ The other three arms are fine — a missing model and an unrun index are unambiguous. It is
specifically the switch-shaped reason that collides with Mia's own switch-shaped grant, because
**two independent consent mechanisms now guard one feature** and the user is shown only one of them.

### 14.3 ⚠⚠ You cannot read the answer while the keyboard is open

Send a question, and the reply lands **off the top of the screen**: the message column is panned up
by the IME, so it sits under the status bar with an empty gap where the conversation should be. The
answer only appears after dismissing the keyboard — which is not the state anyone is in immediately
after typing.

⚠ `ChatScreen` already scrolls to the newest message (`animateScrollToItem`), which is why this
looks like it should work. Scrolling is not the problem: the list is *shorter than its viewport*, so
there is nothing to scroll, and the whole column is being displaced by an inset nothing consumes.

⚠⚠ **`imePadding` does not appear anywhere in this repository**, and no app declares
`windowSoftInputMode`. Mia's chat is the platform's **first bottom-anchored text input**, so it is
the first screen where this could ever have shown up — every other surface types into a dialog or a
field the IME does not reach.

### 14.4 ⚠⚠ "my runs last week" is answered as a question about a place called "runs"

> *"I don't know a place called "runs", so I can't tell you when you were there. — nothing
> matched."*

This is MQ-D4's *"answering a different question confidently"* — the exact failure the no-match
verdict exists to prevent — and it takes **two** shipped decisions colliding to produce it:

1. `FITNESS_WORDS` holds `run` but not **`runs`**. (Also missing: `walks`, `rides`, `swims`,
   `hikes`, `swimming`, `hiking`. `workout`/`workouts` is the only pair with both forms.) So the
   fitness arm never fires and the utterance falls through.
2. The recall arm takes a **bare** residue as a place name — deliberately, because "when did I last
   visit the gym" anchors on the verb, so §12.4's mandatory-anchor rule was *not* applied here.

Measured, on the same device, one word apart:

| Utterance | Routed to |
|---|---|
| "my **run** last week" | ✅ workouts |
| "my **runs** last week" | ⚠⚠ a place called "runs" |
| "runs last week" | ⚠⚠ a place called "runs" |
| "show me my runs" | ⚠ file names containing "runs" |

⚠ The vocabulary gap is a one-line fix; the routing is the real finding. **A vocabulary miss does
not degrade to "I didn't understand" — it degrades to a confident answer about something else**,
because two arms below fitness accept any leftover text. Widening `FITNESS_WORDS` closes these four
cases and none of the next four.

### 14.5 ⚠ The calendar read gap is not a no-match, it is a file search

*"what is on my calendar tomorrow"* → **"Searched your files for names containing "calendar
tomorrow"".** `QueryCalendar` was never built (§11.8), so the utterance falls to the file-name arm,
which is the catch-all for any text the grammar cannot place.

⚠⚠ Mia's Settings advertises **Calendar** as something it reads, granted by default. The read grant
is not decorative — `CreateEvent` consults it — but there is no question Mia can answer from the
calendar, and the user cannot tell those apart from the switch. §14.4 and this are the same
structural point: **the file-name arm converts every gap in the grammar into a wrong answer instead
of an honest one.**

### 14.6 What behaved exactly as designed

- **The write tier.** *"add lunch with anna tomorrow at 1"* → *"I'm not allowed to add things to
  your calendar — you can turn that on in Mia's settings."* Default-false, refused by name, and it
  points at the switch that actually exists — the counter-example that shows §14.2 is a bug and not
  a house style.
- **Grants, all eight, rendered and switched.** "Photo contents" and "Photo search by appearance"
  are visibly separate rows (§13.1), and "Let Mia add events" is the only one off.
- **Time resolution.** "last summer" → *summer 2025*, named in the answer; "last week" likewise.
- **The device arms.** *"is the kitchen light on"* stayed a question (§10.3); *"turn on the kitchen
  light"* resolved nothing and said so, rather than inventing a device.
- **Every answer named what it searched**, which is what let this pass find the routing bugs at all
  — MQ-D1's citation principle paying for itself in diagnosis.

### 14.7 ⚠ What this pass could NOT verify

⚠ **Partly closed 2026-08-21** (`control-cross-app-open.md` §5e.6): a calendar citation cell has now
been rendered and tapped through on a device, with the realm seeded through Mia's own `CreateEvent`.
`PhotoGrid`, `PlaceCard` and the MQ-3a confirmation cell remain unverified — those still need a realm
with real content.

⚠⚠ **As written on 2026-08-15: the emulator's realm is empty, so every single answer was a refusal or
"nothing matched" — no citation cell has still ever been rendered.** `PhotoGrid`, `PlaceCard` and the tap-through to
the owning app remain unverified, as does the MQ-3a confirmation cell (it needs a resolvable Home
device) and the token round-trip behind it. Those need a realm with data, i.e. the maintainer's own
phone.

⚠ Also unverified: the History tab keeps **one row per session**, titled by the first utterance
(by design — `TenshuConversationRepository` holds one conversation per session), so MQ-D8's
deletion affordance was not exercised. Its date is unlocalised (`2026-08-15`), the same ADR-0016
debt §11.8 records for the confirmation cell.

### 14.8 ⚠ Mia's onboarding renders dark-themed with light-theme text

The three onboarding pages paint a dark surface while using the light palette's content colours, so
the headline ("Meet Mia", "Make Mia your assistant", "All set") is **near-black on dark grey** and
the body copy is barely legible. The chat screen one tap later is correctly light-themed, which is
what makes it a theming bug in the pager rather than a palette problem.

⚠ Cosmetic, and it is the first thing a new user sees.

### 14.9 The fixes, and what each one is pinned by

| # | Fix | Guard |
|---|---|---|
| §14.1 | `placeJoin` returns `VERDICT_NO_MATCH` — the sibling refusals' verdict, not `ANSWERED` | the two `aPlaceTheUserHasNeverBeenIsSaidSoRatherThanAnsweredEmpty` tests, **rewritten**: they asserted `ANSWERED` and are how this shipped |
| §14.2 | the `NO_CONSENT` line names a *separate permission* and promises no screen | `theConsentRefusalDoesNotSendTheUserToMiasSettings` |
| §14.3 | `Modifier.imePadding()` on `ChatScreen`'s root column | none — layout; re-verified on the device |
| §14.4 | plurals + gerunds in `FITNESS_WORDS`, and `isLatestSignal` stops a consumed "last" from also firing the recall arm | 6 planner tests, incl. `aBareNounWithATimeWindow_isNotAPlaceQuestion` for the class rather than the five words |
| §14.5 | `CALENDAR_READ_WORDS` → an explicit no-match ahead of the file-name arm | `aCalendarQuestion_saysTheReadIsUnbuiltRatherThanSearchingFilenames` + a guard that the *write* intent still wins |
| §14.8 | onboarding wraps in a `Surface(color = background)` | none — theming; re-verified on the device |

⚠⚠ **Each new guard was run against the unfixed code and watched to fail** — 5 planner tests, 3
proxy tests. A guard that has never been red is a guess about what it covers.

⭐ **The two rewritten tests are the interesting ones.** Both pinned the *explanation* and let the
*verdict* say anything, so both passed while the surface rendered the sentence §12.2 forbids. The
assertion was on the half that does not decide what the user reads.

⚠ Re-verified on the device, all six: the suffix is gone, the answer is visible with the keyboard
open, "my runs last week" reaches workouts, the calendar question refuses honestly, the visual-search
line no longer points at an on switch, and onboarding is legible. Full gate green (1907 tasks),
`iosKotlinCheck` green, Android smoke **PASSED** with schema lockstep v20 across all nine apps.

⚠ **Still unfixed, because they are features rather than defects**: `QueryCalendar` itself (§14.5
now says "not yet" instead of searching filenames — built in §15), and the missing inference-consent
UI that §14.2 now describes honestly (IN-3b owns it).

---

## 15. As built — `QueryCalendar`: the last named read (2026-08-15)

**Scope:** `:mia-service` (a grammar, a plan, the routing), `:mia-service-proxy` (two chains and the
fold), `mia-shared-ui` (a glyph per source). No schema or wire change; `MiaService` stays at **v3**.

> "What is on my calendar tomorrow" — MQ-D4a's read half, designed 2026-08-05 and blocked ever
> since on a finding that turns out to have been about the wrong thing.

### 15.1 ⚠⚠ §8.4 was right about the field and wrong about the blocker

§8.4 recorded that `Event.startLocal` is a **string**, so `inRange` over it answers "nothing on
tomorrow" silently — and concluded that `QueryCalendar` was blocked until the field was typed. The
finding is true and the conclusion does not follow, because **the row it would filter does not
exist**:

> A weekly stand-up created in January 2024 has exactly one stored row, dated 2024. Asked what is on
> tomorrow, no predicate over any typing of any field of that row can match — and yet the honest
> answer is "Team standup, 10:00". **The rule is stored; the occurrence is computed.**

So the typing was never the load-bearing part. What the read needs is an **expansion**, which
`:calendar-service-common` has had since CA-1: `OccurrenceResolver.resolve(series, overrides, from,
to)`, pure, already the thing the Calendar app folds with. Mia depends on that module directly, so
the plan lowers to two unfiltered bounded reads and the window is applied in the proxy — the same
division as Track A's place join (§12.1), and the reason an agenda in Mia and an agenda in Calendar
cannot disagree about what recurs.

⚠⚠ **The scan is capped at 200 series, because `MiaChainValidator` refuses a larger bound**
(`maxRows`), and **no ordering makes truncation safe**: a series stores its *first* occurrence, so
"newest 200" would drop precisely the old weekly meeting that still happens tomorrow. The answer
therefore *says* when it saturates — "only your first 200 events — there may be more" — rather than
serving a short agenda in the voice of a complete one. ⚠ The real fix is §12.1's: a dedicated op
that bounds by *window* on the calendar's side, or a per-source row ceiling in the policy.

✅ **CLOSED 2026-08-24 (§17)**, by the first of the two options this paragraph names.
`queryOccurrences` runs the scan inside `:calendar-service`, where no chain bound applies, and caps
**occurrences in the window** — a quantity that *is* safely orderable. The reasoning above is kept
because it is what produced the fix, but the cap it describes no longer exists.

⚠ Inherited from the resolver, and worth knowing: an occurrence an override moves *into* the window
is missed (the expansion runs before the override applies). `OccurrenceResolver` documents it; Mia
does not make it better or worse.

### 15.2 ⚠⚠ A noun is not an instruction — "do I have a meeting tomorrow" was a write

`CREATE_EVENT_WORDS` held **`meeting` and `appointment`**. They are nouns, and a noun appears in the
question as readily as in the command, so *"do I have a meeting tomorrow"* routed to `CreateEvent`
— which, having no clock time to work with, asked the user **what time to put the new event at**.

That is §10.3's rule one source over: *"is the kitchen light on" must stay a question — the **verb**
is what makes an utterance an instruction*. It matters more here than it did there, because a device
command is confirmed and reversible while a misheard event persists, syncs, and fires a reminder
weeks later (MQ-D1's amendment).

⚠ The nouns moved to the *read* vocabulary and the write keeps only verbs. Accepted cost: a verbless
"meeting with anna tomorrow at 3" no longer creates anything.

### 15.3 The third time grammar, and why it could not be either of the first two

§11.2 established that a scheduling grammar looks FORWARD and a search grammar looks BACK. A
calendar *read* is a third thing:

| Grammar | Question | Resolves to |
|---|---|---|
| `TimeGrammar` | "what did I do **last** Saturday" | a past instant window |
| `EventTimeGrammar` | "lunch **Saturday at 1**" | one future `LocalDateTime`, **null without a clock time** |
| `AgendaTimeGrammar` | "what's on **Saturday**" | a future range of whole **days** |

Reusing the scheduling grammar would have refused every agenda question that named no hour — which
is nearly all of them. Reusing the search grammar would have answered about the Saturday that has
gone.

⚠ Three deliberate calls inside it: **"this week" starts today**, not Monday, because an agenda is
what is left to happen; **a weekday includes today** (unlike scheduling, where "see you Tuesday"
said on a Tuesday cannot mean five minutes ago); and **"yesterday" resolves**, because the calendar
keeps its past — it is the *default* that leans forward, not the vocabulary.

⚠ **The default is named, never silent**: an utterance with no time word answers for *today* and the
explanation says "Looked at your calendar for today". A default the user cannot see is
indistinguishable from a wrong answer.

### 15.4 ⭐ The first citation cell this track has ever rendered — and it drew a file icon

Every earlier slice shipped against an empty realm (§14.7), so `CitationsCell` had never displayed a
row. It turns out to have drawn **`InsertDriveFile` for every kind** — a place, a workout and a
device all cited as documents — while `Hit.kind`'s own KDoc says it exists "so the cell can pick a
glyph". Six glyphs now, one per source; an unknown kind falls back to the document icon rather than
an error, because a newer proxy citing a source this build does not know is not a broken row.

### 15.5 What is proven

- **8 end-to-end tests** through a real proxy (`AskMiaCalendarTest`), the load-bearing one being
  `aRecurringSeriesOccursTomorrowEvenThoughNoRowSaysSo` — a 2024 row answering a question about
  tomorrow. ⚠ A suite that only seeded one-off events would pass against an implementation that
  cannot answer the question at all.
- **8 planner tests** over the new grammar, including the forward weekday, the today-anchored week,
  "yesterday", and both halves of §15.2 (a question reads, a verb still writes).
- ⚠⚠ **Every guard was watched to fail first**, including a deliberate probe that removed the
  override chain and confirmed only `anOverrideMovesTheOccurrenceItNames` went red.
- ⭐ **Device-verified**, which for this track now means before the PR rather than after: two events
  created through Mia's own confirmation cell (itself rendered for the first time), then read back —
  "tomorrow" cites both in time order with their times, "today" answers empty, and *"do I have a
  meeting tomorrow"* is a read.

### 15.6 Still open

- **Recurrence in the write** ("every Tuesday at 9") — `SaveEvent` takes a rule, the grammar still
  produces none (§11.8).
- **The 200-series cap** (§15.1), and the dedicated op that would remove it.
- ✅ **The tap-through — DONE 2026-08-21** (`control-cross-app-open.md` TT-1c). `MiaHit.reference`
  and `kind` are gone; a hit carries a `DataId`, the calendar one addressing the **occurrence**
  rather than the series, and tapping it opens Calendar's editor on it. `MiaService` → v4.
  ⚠⚠ Only the occurrence type is routed — a file, place, moment, workout or device citation is
  tappable and answers `NO_HANDLER` honestly until TT-2.
- ⚠ Times are unlocalised (`09:00–10:00`), the same ADR-0016 debt as MQ-3b's confirmation cell.
- **Hidden and sensitive calendars are both included.** Visibility is per-device *display* state
  that the schema deliberately does not carry (`Calendar`'s "what a calendar *is* syncs; how *this
  device* displays it does not"), and `sensitive` is a **lock-screen** control — its subject is who
  can see the phone without unlocking, not who is asking a direct question inside an unlocked app.
  ⚠⚠ A voice or lock-screen surface would have to revisit exactly this, and that is where the flag
  starts to mean something for Mia.

---

## 16. As built — MQ-5a: a model may choose the question (2026-08-15)

**Scope:** `:inference-service` (a capability, an op, two composites), `:inference-service-proxy`
(the implementation and the fake's classifier), `:mia-service` (`MiaIntent`, a slot/route split),
`:mia-service-proxy` (the seam). **No model anywhere**, and no schema version moves — three new
types, none reshaped (§16.7).

⚠⚠ **This is MQ-5's *seam*, not its payoff.** The phase as written wants "a model as planner
(utterance → `QueryPlan`) and optionally answer phrasing", plus the optional *model → chain*
long tail. What is built is the first of those, narrowed to the one decision a model can make
without being able to say anything Mia does not already implement: **which question was asked.**
Answer phrasing is not built, chain generation is not built, and the production backend registry is
still empty — so on a real device nothing about this is visible, which §16.6 treats as the result
rather than as an excuse.

### 16.1 ⭐⭐ The model picks the question; the grammar still fills in the slots

The division that makes the rest of the design fall out:

| | Decided by | Why |
|---|---|---|
| *Which* question this is | a model, when consented and confident | judgement, and the thing a vocabulary is worst at — §14.4's "kayaking" is in no word list and never will be |
| *What* the question contains | the deterministic grammar, always | a time expression is code and localisation-bearing (MQ-D4), a place needs its anchor (§12.4), an agenda window leans forward (§15.3) |

⚠⚠ **Slot extraction was never a candidate for generation and the reason is not conservatism.** A
misread intent is visible — the answer's explanation says what was searched, and the user reads it
(MQ-D1). A misread *slot* is invisible: "last week" quietly resolved to the wrong week produces a
confident, plausible, wrong answer with a perfectly good explanation attached. The failure modes are
not comparable, so the two halves get different machinery.

⭐ It also means the model's output is one token from a closed set, which is what makes §5's
"constrained decoding into the composite shape, never free-text parsed into one" cheap enough to
be *true* rather than aspirational.

### 16.2 ⚠⚠ Writes are not on the menu

`MiaIntent` has eleven entries and they are all reads. `CreateEvent` and `ControlDevice` exist, work,
and stay exactly where §15.2 and §10.3 put them: behind a **verb**, in the grammar, auditable to the
word.

- A model is never *shown* a write (the candidate list is built from `MiaIntent.selectable`), and
  `ClassifyIntentImplementation` refuses any id outside the list it was handed — so "pick a write"
  is not a thing that can be expressed, rather than a thing that is checked afterwards.
- ⚠ The asymmetry is deliberate and worth restating: a misread read produces a wrong *answer*, seen
  and ignored; a misread write produces a row that syncs, or a light that changes in a room the user
  is not in. MQ-D7's confirmation cell would still stand in front of it — but a cell that appears
  because a model guessed is a different product decision from one that appears because the user
  said "add".

### 16.3 ⚠⚠ Only two plans may be overruled, and the catch-all is the interesting one

The model is consulted when the grammar returns `NoMatch` — and when it returns the **last-resort
file-name search**, which is the same admission wearing a different hat.

That arm is where this track's two measured wrong answers came from: *"my runs last week"* (§14.4)
and *"what is on my calendar tomorrow"* (§14.5) both ended in "Searched your files for names
containing …", because any leftover text becomes a filename query. `QueryPlan.FindFilesNamed` now
carries `viaCatchAll` so the two cases are distinguishable, and a name search reached through a
positive signal — a quoted phrase, an explicit "file" or "document" — is never second-guessed.

⚠ Every other plan stands whatever a model would have said. A photo word, a device noun, an anchored
place or a resolved time window is evidence; overturning it with a guess would make MQ-5 a
*regression risk* for the questions that already work, which is exactly what MQ-D9 forbids.

### 16.4 The fallback is the answer, so a refusal has nothing to say

`ClassifyIntent` returns an **empty list** for every failure — no consent, no backend, no opinion, an
unrecognised id — where `PhotosLike` throws a typed `SemanticSearchUnavailable` with four
actionable reasons (§13.3).

⭐ The rule that separates them, worth having: **throw when the user loses a capability, return empty
when only the implementation changes.** Semantic search has no fallback, so its refusal *is* the
answer and must name something to do. Intent classification has a perfect fallback — the planner
that has answered every question on this track since MQ-1 — so a sentence about models would be
about us, not about the user's question.

⚠ A wrong choice costs nothing either: `planForIntent` returns `null` when the utterance cannot fill
the chosen intent ("photos at a place", in a sentence naming no place), and the grammar's own answer
stands rather than being replaced by a `NoMatch`.

### 16.5 The boundary did not move

MQ-D10 promised that a model-generated plan would meet the same four checks as a grammar-generated
one. It does, and the wiring is unchanged: `planForIntent` applies the **same grant check** in the
same shape, so a model-chosen source the user revoked is refused **by name**; the plan then lowers to
the same callstack and meets the same validator. Nothing about the model path touches
`MiaChainValidator`.

⚠ **Consent is IN-D3's two switches, not a new Mia grant.** `MiaSource` grants govern *sources*;
this is a *capability* (`InferenceCapability.QUERY_PLANNING`), realm **and** device, absent = no.
Adding a twelfth Mia switch would have implied the planner was a source of data, which it is not.

⚠ **The call is a direct dispatch, not a chain** — and it has to be, because a chain is what a plan
*compiles to* and this call is what produces the plan. It goes through `dispatchOperationForResult`,
the result-keeping sibling of the helper MQ-3a/3b's direct calls already use for the reason §11.5
records twice over.

### 16.6 What is proven, and what a device shows

- **8 end-to-end tests** with a scripted backend: consent gates the call, either switch alone stops
  it, a working parse is never sent, the candidate set contains no write, an invented id is
  discarded, an unfillable choice falls back rather than refusing, and a revoked grant refuses by
  name.
- ⚠⚠ **Three guards were broken on purpose to confirm they are load-bearing.** Two went red
  (`aWorkingParseIsNeverSecondGuessed`, `theCandidateSetContainsNoWriteIntent`). The third —
  deleting Mia's *own* re-check of the returned id — left every test green, because the op-side
  allowlist catches it first. **That line is recorded in the code as untestable-while-redundant**
  rather than quietly kept as if it were covered.
- ⚠⚠ **On a device, nothing changed, and that is the requirement.** The production backend registry
  is empty (IN-3b), so "kayaking last week" still reaches the file-name search and the calendar read
  still works — MQ-D9's "every intent keeps working with it off", verified rather than assumed.
  Wiring a fake into production DI to make a demo would have broken the standing rule that fakes are
  opt-in and never a default.
- ⚠ **Every quality claim would be the fake's**, and the fake is a bag-of-words tie-break over the
  candidates' own descriptions. It proves plumbing. Whether a real model chooses well is
  unanswerable here, exactly as `models.md` §3.7 says of retrieval.

### 16.7 Format, and one trap on the way

Three new types (`IntentCandidate`, `IntentChoice`, the `ClassifyIntent` op), nothing reshaped, so
**no version moves** — the same call §12.7 made for `PhotosNear`. The baseline gains three lines.

⚠⚠ **`IntentCandidate` is a *parameter* type, and forgetting to register it failed 14 tests with
`Schema not found`.** A composite that only ever travels *into* an op is as much a wire shape as one
that comes back, and it is the easier one to miss precisely because no return type mentions it. The
module now registers both halves with a note saying so.

### 16.8 Still open — most of MQ-5, deliberately

- **A model.** The registry is empty; IN-3b owns it. Until then this path cannot run outside a test.
  ⭐ §21 measured the photo-search text tower as this backend: with per-intent exemplars its top-1
  pick is right for 80% of in-scope questions (int8); end to end, right answers among the 54
  in-scope questions the grammar hands over go 8 → 27 (§21.3). It cannot reject off-topic ones by score.
- **Answer phrasing** (§5's "optionally as answer phrasing") — not built. ⚠ It is the half that
  touches MQ-D1's citation property directly: generated prose must accompany real rows and never
  replace them, and there is no reason to take that risk before there is a model whose prose could
  be judged.
- **Model → chain directly** (§5's optional payoff for MQ-D3 and MQ-D10) — not built, and it should
  stay last. The intent seam gives a model *one token* of expressiveness; a generated chain gives it
  a tree, and the validator's honest cost (a callstack is inspectable but not legible) is a
  different proposition when a human is no longer the one who wrote it.
  ⚠ §23 proposes the middle ground: a composable `Query` that a grammar or a model fills and code
  lowers, so a model never writes the chain at all.
- **Slot extraction by model** — deliberately never, on §16.1's reasoning, unless someone
  demonstrates the invisible-failure problem is solved.
- ⚖️ **The threat-model amendment §4 names** — prompts as an in-use plaintext class. ⚠ Nothing here
  creates a new stored artifact: the only content crossing the call is the utterance, which is
  already device-local conversation history under MQ-D8, and the backend is in-process. A **remote**
  binding (IN-D1 allows one) would change that and owes the A5-family amendment before it ships.

---

## 17. As built — the series cap is gone: `queryOccurrences` (2026-08-24)

§15.1 shipped the calendar read with a ceiling it called *"the honest limit of this slice rather
than a considered number"*: the scan stopped at **200 event series**, because the chain validator
caps rows and the rows here were series. This closes it, along the line §15.1 itself pointed at —
*"a dedicated op, which can bound by window on the calendar's own side"*.

### 17.1 ⚠⚠ The bound moved from the input to the output, and that is the whole fix

The old shape had no safe truncation available to it. **A series stores its *first* occurrence**, so
every ordering a scan could pick drops the wrong thing: newest-first drops the 2024 weekly stand-up
that still happens tomorrow, store order drops whatever happened to be written last. The cap was on
a quantity that has nothing to do with the question.

`queryOccurrences(fromDate, toDate, limit)` runs the scan **inside `:calendar-service`**, where no
chain bound applies, and caps **occurrences in the window** instead. Those are naturally few, and
the resolver already sorts them by effective start — so truncation keeps the soonest and drops the
furthest away, which is what a window question means.

⚠ The expansion did not move house, it moved *down*: `OccurrenceResolver` still does it, still in
`:calendar-service-common`, still the same code the Calendar app and CA-5's reminder scheduler fold
with. An agenda in Mia and an agenda in Calendar still cannot disagree about what recurs. What went
away is Mia's copy of the plumbing around it — including the second chain for overrides, and the
"an override read that fails degrades to the un-overridden series" branch that existed only because
that chain could fail on its own.

### 17.2 ⭐ The regression test had to be built to fail, and it was

`anOldWeeklyMeetingSurvivesACalendarOfHundredsOfSeries` seeds a 2024 weekly stand-up and asks about
tomorrow — behind **250 decoy series, seeded first**.

⚠⚠ **The seeding order is load-bearing.** The old chain read `events.take(200)` in *store* order, so
a stand-up seeded first would have survived the cap by luck and the test would have passed against
the very code it exists to condemn. Verified the honest way: with a `take(200)` reinstated inside
the op it fails with `expected:<[Team standup]> but was:<[]>` — the defect's exact signature, an
event silently vanishing — and nothing else in the file moves.

### 17.3 ⭐ Saturation became a fact instead of a guess

The old answer compared `series >= cap` and therefore said *"there may be more"* at **exactly** the
cap, when there were not. The chain now asks for **one more than it will show**, so `size > limit`
is a real observation. Two tests separate the cases, and each was watched to fail against the
other's implementation.

⚠ It is also a much rarer sentence now: the cap counts occurrences *in the window*, not series in
the realm, so a normal agenda cannot reach it.

### 17.4 ⚠⚠ `resolvedEventOccurrence`, not `eventOccurrence` — the id was already taken

`OccurrenceId.TYPE` **is** `tenshu/calendar/eventOccurrence`: the `DataId` **type** a Mia citation
addresses and `HandlerTable` routes on (`control-cross-app-open.md` CO-D5). Registering a composite
schema under the same string would have put two unrelated things in one namespace, where a lookup
can resolve to the wrong one. The wire twin of `ResolvedOccurrence` is therefore
`ResolvedEventOccurrence` / `tenshu/calendar/resolvedEventOccurrence`.

⚠ It mirrors `ResolvedOccurrence` **field for field** rather than carrying only what Mia reads. This
is a *wire* shape, so narrowing now and widening later is a positional reshape under House Rule #9 —
a version bump and a migration to add a field the second consumer could have had for free. Extra
fields cost bytes per call and nothing else. ⚠ DTO only, no `Ro`: it is never stored and never
projected, the `CapturedPhoto` precedent.

### 17.5 ⚠ `CalendarService` → v5, following the module's own rule

`:calendar-service-common` already records the reasoning twice (CA-5's added types, CA-6's added
*operation*): nothing is reshaped, so there is nothing to migrate, but the bump turns *"an old
Control does not know `queryOccurrences`"* from a cryptic `Operation not found` on the user's first
agenda question into the announce gate's typed **update Control**. ⚠⚠ The empty
`schemaMigration(…, fromVersion = 4) {}` is still mandatory — a bumped service with no registered
chain sits below its own derived floor and the store-open gate **wipes** rather than migrates.

`SchemaShapeBaseline` was regenerated: two **new** types, and no field of any existing composite
moved.

### 17.6 What is proven, and what is not

Proven: the op (7 tests — expansion, the 250-series case, earliest-first truncation, overrides,
window exclusion, an inverted/unparseable window returning nothing rather than everything, a
non-positive limit doing the same) and Mia's read through it (11 tests, the 8 that predate this
change unmodified and passing). Full gate green — 108 test tasks, 1408 classes.

⚠⚠ **Not proven: nobody has asked a real calendar this question on a device.** §14.7's list is
unchanged. The number that would actually exercise this — a realm with hundreds of event series —
is exactly the realm nobody has tested against, which is how the cap survived §15 in the first
place.

⚠ Still open from §15.6, untouched: recurrence in the write, unlocalised times, and the
`OccurrenceResolver` limit this op inherits — an occurrence an override moves *into* the window is
missed, because the expansion runs before the override applies. That one is Calendar's, not Mia's.

## 18. As built — P0g: a cited photograph must still exist (2026-10-02)

`media-processing-pipeline-sweep.md` F12 / P0g, Mia's half. A `MediaLabel` row and a `photosLike`
vector are keyed by path and **outlive their file**: nothing deletes a label on delete, labels sync,
and trashing a photo *moves* it to `/Trash/<id>-<name>`. So "photos of a cat", and "photos of Anna"
over a name the user typed, cited deleted and trashed photographs on every device, and the tap
opened a dead target.

### 18.1 ⚠⚠ A filter on the read, never a delete

`AskMiaImplementation.liveCitations` runs for `FindPhotosOfLabel` and `FindPhotosLike` only. It
drops a hit unless a `File` row exists at its path **and** the path is not under `/Trash`
(`isTrashedPath`). Nothing is written and no row is removed, so Mia stays read-only (MQ-D10). A
restored photo is cited again on the next question, with no re-index. Deleting the rows themselves
belongs to P0f-b and P10 (D13), not here.

The existence read is one chain per 200 candidate paths (`QueryPlanLowering.lowerLiveFiles`:
`traverse · path oneOf chunk · take(chunk) · select { path }`). Its reply is bounded by the chunk,
not by the realm. ⚠ The walk is still O(realm), like Drive's own name search; `oneOf` narrows what
crosses the wire, not what is walked. Trashed paths are settled without a read.

⚠⚠ **It runs under its own fixed `EXISTENCE_POLICY`, not under the user's FILES grant.** The read
answers a yes/no about paths the label or visual-search grant already disclosed. Gating it on FILES
would make every label hit unverifiable for a user who revoked file names, and
`theLabelGrantIsSeparateFromTheFilesGrant` pins that those two grants are independent. The policy is
separate from `POLICY` so that `oneOf` is not added to what a *planned* chain may say.

### 18.2 ⚠⚠ "Could not look" is UNAVAILABLE

A failed or refused existence read, or a failed widening round (§18.3), answers
`VERDICT_UNAVAILABLE` with the generic "could not search" line, the same as a failed main chain.
Citing the unverified rows would put the dead targets back. An empty `ANSWERED` renders as "nothing
matched" (§14.1). ⚠ A partial list from an earlier round is **not** returned either: a short list in
the voice of a complete one is the failure §15.1 named.

### 18.3 ⚠⚠ A stale row must not hide a live one: the chain widens

The label chain is `filter { contains } · take(limit)`, and `photosLike` takes `limit`. Both count
**rows**, so 20 deleted cats ranked first used to fill every slot, and the live cat behind them was
never read. When the verified answer is short of `limit` **and** the chain came back full (so more
rows may exist), the chain re-runs with `take × 4`, capped at `MAX_ROWS` (20 → 80 → 200). Each round
verifies only paths it has not already settled, and the first `limit` live hits are kept. In the
common case the first chain comes back short of its `take`, so it already holds every match and no
extra round runs. ⚠ The `__indexed` marker's slot cost (§14.3) is recovered by the same loop, as a
side effect. ⚠ Past 200 rows of stale matches the answer can still come back short. That is the
validator's row ceiling, and the real fix is P0f-b / P10 deleting the rows.

### 18.4 What is proven

`AskMiaLiveCitationTest` (8): a deleted photo's label is not cited and its live neighbour still is;
a trashed photo's label is not cited until it is restored; a label keyed on a `/Trash/…` path is
not cited; a typed name on a deleted photo is not cited; the same deleted and trashed-then-restored
cases for `photosLike`; 20 stale rows ranked first do not hide the live one; a failed existence read
is UNAVAILABLE, never an empty ANSWERED. The fixtures are the real upload, move and delete ops, a
real `MediaIndexer` pass and the harness's real `EmbeddingStore`. `AskMiaLabelSearchTest` and
`AskMiaVisualSearchTest` now upload the photographs they label; before this change they labelled
paths that had no file.

⚠ Not proven on a device. `photosLike`'s own filter (People and the Photos *like this* surface)
is P0f-b's, through Control's DI, and is smoke-gated.

## 19. As built — Mia on iPhone: a route-1 runtime, read-only (2026-10-02)

MQ-D2 named the route (*"in-process on iOS route-1"*) and nothing built it: `mia-ios` ran over
`MockConversationRepository`, whose canned photo grid, place card and *"Turning on the sofa
lamp"* read as the user's own. The iOS proxy has served `:mia-service` since the same day
(§7.7), so what was missing was the app's half.

### 19.1 What runs

- `MiaLocalRuntime` (`tenshu-sdk-ios`) — the Calendar shape over `FirstPartyLocalRuntime`:
  client id `app.tenshu.mia.ios`, its own Keychain bucket, `install` / `rehydrateSharedReplica`
  / `deprovision`. ⚠ *(2026-11-05: `rehydrateSharedReplica` is deleted with the iOS file store,
  `ios-shared-store-sqlite.md` B.22.9.)* `askMia` is answered in Mia's process: planner, lowering, validator, reads.
- `MiaSurface` defaults to `NotConnectedConversationRepository` (commonMain, tested) and is
  swapped to `TenshuConversationRepository` on install. ⚠ No mock is reachable from it.
- `mia-ios`: `MiaShippingRoot` puts `ControlSetUpGate` at the root, **ahead of onboarding**
  (ADR 0022 §Decision 6). ⚠ The app had no entitlements at all while it was mock-backed; with
  none there is no Keychain and the gate could never have seen provisioning. The device file
  carries the shared App Group too: S0 makes a device build without it refuse to open a store.
- ⚠ Control needed no change. Route-1 provisioning is the one shared `RealmKeyMaterial` blob,
  not a per-app registration, and `BundledAppCatalogue` carries no iOS binding on purpose.
- ⚠ The SwiftUI chat had no citations cell — it rendered the mock's three shapes only — so
  every real answer would have drawn an empty bubble. Added, inert (no opener is wired).

### 19.2 ⚠⚠ No action is offered, and that is decided in planning

Maintainer decision: the first slice answers and does not act. The reason is not taste — an
iPhone never executes a routine (RE-D13), so *"Run Good morning"* was a cell whose tap is
guaranteed to fail, and `TenshuConversationRepository.confirm` rendered that failure as *"I
can't reach Control right now"*, which is false twice over. Device control and event creation
are withheld with it until each is decided for the platform.

`miaServiceProxyImplementationFactory` takes a **required** `actionOffer: MiaActionOffer`.
Android, desktop and `:system-test-utils` pass `OFFERED`; the iOS `PlatformProxyModule` passes
`WITHHELD`, and `MiaActionOfferWiringTest` pins all three by source text (the root build skips
the iOS test compile for `-proxy` modules, so nothing else can see that line).

Under `WITHHELD`, `QueryPlanner.plan` returns `QueryPlan.ActionWithheld` for the three action
intents, at the intent and before any slot is read:

- **Nothing is resolved, so no token exists.** The refusal is not a hidden button over a live
  confirmation; `MiaActionRegistry` stays empty. That is the difference from hiding the cell
  in Swift.
- **It does not depend on whether the thing exists.** *"turn off the kitchen light"* gets the
  same sentence with or without such a lamp — otherwise a typo would answer *"I couldn't find
  a device called …"* and invite another spelling of a request that cannot succeed.
- **The grammar's teaching refusals are withheld too**: *"I can add that once you tell me
  when"*, *"Which routine should I run?"*, *"I can turn something on or off, but not toggle
  it"*. Each is the offer in another form.
- **`ActionWithheld` is its own plan, not a `NoMatch`**, because a `NoMatch` may be overruled
  by a model (§16.3) and *"turn off the kitchen light"* answered with the light's state is
  the confidently-different answer this layer exists to prevent.
- **The verdict is `NO_MATCH`, never `ANSWERED`** — an empty `ANSWERED` renders as *"… —
  nothing matched."* (§14.1), which would say the lamp does not exist.
- ⚠ **Reads over the same nouns are untouched**: *"is the kitchen light on"* and *"what's on my
  calendar tomorrow"* plan exactly as they do on Android.

What a user is told, e.g.: *"I can't switch anything on or off from this device yet — here I
can only look things up. I can tell you what state something is in: “is the kitchen light
on”."* ⚠ *This device*, not *iPhone*: the planner is common code and the runtime is an iPad's too.

⚠ `mia.grant.*` is unchanged and still read per question. It is a preference Mia honours, not
containment of the Mia process — on iOS route 1 that process holds the realm keys (threat model
A39 / A4).

### 19.3 ⚠⚠ "I can't reach Control" is false in-process

`TenshuConversationRepository` said it for any turn that could not be asked. Over Binder or a
socket that names the cause the user can act on; in-process there is no Control channel to
lose. The sentence is now a constructor parameter (`couldNotLook`), defaulting to the Control
wording, and `MiaLocalRuntime` passes its own: *"Something went wrong on this device, so I
couldn't look that up. Nothing was searched."*

⚠ Mia has **no reachability engine and no banner** on iOS, unlike its siblings. The shared
banner's sentence has the same problem, and Mia has no screen that goes on showing cached rows
for a banner to sit above.

### 19.4 What is proven, and what is not

`QueryPlannerTest` (+3) and `AskMiaActionOfferTest` (4): each action utterance is refused on a
withholding runtime **and** confirmed on an offering one, over one fixture in which all three
actions resolve — so the refusal is the runtime's and not the fixture's; the registry holds no
token; the refusal does not depend on the device existing; the read over the same lamp still
answers. `NotConnectedConversationRepositoryTest` (4). `MiaActionOfferWiringTest`.
`MiaLocalRuntimeTest` (5, iOS simulator) runs the **real** iOS proxy graph: a read is answered
in-process, and the three action utterances are refused with nothing to tap.

On a device (iPhone, Control paired, 2026-10-02): the gate passed, onboarding showed, and the
chat shell mounted over the installed runtime without a crash. ⚠ That build predates the App
Group entitlement, so it ran on an app-local replica; a build carrying the group has not been
installed, because S0 forbids it until its four prerequisites exist. The set-up screen was seen on a simulator, where nothing is provisioned.

⚠⚠ **No question has been asked on a real device** — nothing here can type into one. Still
owed there: a read answers with citations; an action utterance gets the sentence above and no
button; backgrounding, adding a photo in Drive and returning shows it; and the set-up screen
itself on a phone whose Control is not set up.

### 19.5 Out of scope, deliberately

- The grants UI on iOS — `MiaSettingsView` is still "Coming soon", so on an iPhone the grants
  are whatever another device set.
- Citation taps — `MiaSurface` passes no opener; the rows are inert rather than failing.
- Durable history (MQ-D8), visual search (no model backend on iOS), any action.

## 20. As built — Mia on the web: the planner in a tab, read-only (2026-10-28)

`web-app-suite.md` Wave 4, Mia run A (§4.A there): the SDK boundary and the bridge. No app yet.
Decided by the maintainer (`web-app-suite.md` §8 item 8): **the deterministic planner only**, as
natively.

### 20.1 The iOS route-1 shape, again

The web runtime is in-process like iOS route 1, so it mirrors `MiaLocalRuntime`: `MiaPlugin`
(`tenshu-sdk-js`) maps the **native** `askMia` from `miaServiceProxyImplementationFactory`. So the
grammar, lowering, validator and reads all run in the tab. Every read goes through a plugin the web
already had (F7): files, timeline, health, place, calendar's `queryOccurrences`, and the synced
device and label rows that the one `RelationMaintainer` keeps.

- ⚠⚠ **`MiaActionOffer.WITHHELD`**, as on iOS (§19.2): an action utterance answers `noMatch` and
  resolves nothing. ⚠ In addition, `confirmMiaAction` is **not mapped**. It is the only path from
  Mia to `IssueDeviceCommand`, `SaveEvent` and `RunRoutineNow`. ⚠⚠ A test of this must assert
  the WITHHELD *sentence* over a seeded device and routine (`MiaWithheldFixture`): with no rows,
  "no such device" / "no such routine" is also `noMatch`, so a verdict-only check stays green with
  WITHHELD dropped.
- ⚠ **No model.** No inference op is registered in a tab, so `classifyIntent` finds no
  implementation and the grammar's plan stands (§16.4's "no opinion"). `photosLike` is absent too,
  so a visual-search question answers `unavailable`, never an empty `answered`.
- ⚠ The could-not-ask sentence is iOS's (§19.3), not "I can't reach Control": the proxy is the page.

### 20.2 The conversation is re-implemented, not compiled

`:mia-shared-logic` has no JS target (House Rule 5), so `MiaBook.kt` is a second keeper of what
`TenshuConversationRepository` keeps:

- in memory, one conversation per session, titled by its first question (MQ-D8, §7.6);
- signing out or locking clears it, the twin of `deprovision`. ⚠ The apex's lock keeps the
  runtime, so the clear also voids every ask made before it, queued or in flight
  (`error_mia_session_cleared`). Otherwise the pre-lock question would reappear after unlock.

A turn pairs the question with the answer, so a page never splits them. Turns page newest first over
a keyset cursor. The verdicts are native's three, unchanged. ⚠⚠ A refusal (a revoked grant, a
withheld action) is `noMatch`, the same as "not understood". The explanation tells them apart, and
the web adds no verdict of its own (decided for run B, `web-app-suite.md` §8 item 11). The grants are
computed exactly as `readMiaGrants` / `canWrite` compute them.

### 20.3 Run B: the app, and the switches (2026-10-28)

`web/mia` (`web-app-suite.md` §4.B). ⚠ The grants became **switchable** (§8 item 10):
`Mia.setGranted` (and `setWritable`, removed with the write tier 2026-11-19) write native Settings' `mia.grant.*` rows through the same
`PreferenceService.set`, answering with the set read back. A revocation in a browser is a revocation
everywhere, and the next question needing the source is `noMatch` naming it — `MiaWebContractTest`
pins that, and that the grant row is the only write. The app renders `noMatch` as the explanation
alone, never as a result list (§14.1). Threat model: A39's web amendment.

Pinned by `MiaWebContractTest`; `NoBackgroundWorkInATabTest.askingMiaInstallsNothing`.

## 21. Measured — the photo-search text tower as the intent picker (2026-11-09)

The question: can `ClassifyIntent` (§16) be backed by the SigLIP text tower that `photosLike`
already ships (`inference-service.md` §21), instead of a new model? Measured on a Mac, nothing
built; the corpus, exemplars and harness script are not in the tree. The text tower is `siglip-base-patch16-256-multilingual`: fp32 PyTorch, and the int8 ONNX
tower the catalog publishes. Tokens are lowercased and padded with `</s>` as `SiglipTextTokenizer`
does.

**Corpus.** 146 hand-written questions: 121 in scope across the 11 `MiaIntent`s (93 English,
23 German, plus the §14 failures) and 25 off-topic ("what's the weather tomorrow", "tell me a
joke"). A separate set of **4 English exemplars per intent** never appears among the test
questions. The real `QueryPlanner` ran over every question (fixed clock, UTC, `OFFERED`) and
recorded both its plan and which intents `planForIntent` can fill. ⚠ One author wrote both
sets in one sitting, so the phrasing is correlated and the numbers are optimistic. Each figure
over ~120 questions is good to about ±4 points (1σ); the German-only figures (23 questions) to
about ±7. An off-topic question counts as right only when it ends in `NoMatch`.

### 21.1 The grammar is the bigger problem

**57 of 146 are planned correctly by the grammar alone: 53/118 English, 4/28 German.**
78 questions reach the model under §16.3's rule: 73 end in the catch-all name search, 5 in
`NoMatch`. ⚠⚠ Of those 78, 24 are off-topic, and **22 of the 24 also end in a file search**.
So "not understood" almost never reaches the user today. A file search for "weather tomorrow"
is the usual answer. ⚠ Of the 89 questions the grammar plans wrong, 68 reach the model; the other
21 end in a committed wrong plan that §16.3 never lets a model overrule, so no picker reaches them.

### 21.2 Descriptions do not work; exemplars do

Top-1 accuracy over the 121 in-scope questions:

| Scored against | fp32 | int8 (shipped) | int8, German only |
|---|---|---|---|
| `MiaIntent.description` | 0.44 | 0.43 | 0.57 |
| "a question about …" + description | 0.46 | 0.44 | 0.44 |
| **max cosine over 4 exemplars** | **0.84** | **0.80** | **0.87** |

⭐ English exemplars carry over to German. ⚠ The one-clause descriptions in `MiaIntent` are no
use to this backend: it needs exemplars, so a SigLIP binding would add an exemplar list beside
each intent.

### 21.3 ⚠⚠ It cannot tell an off-topic question from an on-topic one by score

Off-topic top scores (int8, exemplars) have a median of 0.79 and reach 0.88. In-scope top scores
have a median of 0.85. A cut that admits no off-topic question admits almost nothing else. The
margin between first and second place works better. End to end, picks applied only where §16.3
consults the model and only where `planForIntent` fills the slots:

| int8, exemplars | consulted in-scope right (of 54) | swapped to another wrong intent | off-topic given an intent (of 24) | total right (of 146) |
|---|---|---|---|---|
| grammar alone | 8 | — | — | 57 |
| no cut | 34 | 8 | 13 | 82 ¹ |
| **margin ≥ 0.02** | **27** | **1** | **3** | **76** |
| margin ≥ 0.04 | 18 | 0 | 0 | 67 |

¹ One of the 13 is an off-topic question the grammar had already answered with `NoMatch`, so the
total loses it: 57 + (34 − 8) − 1.

fp32 does better at margin 0.02 (31 vs 27 right, 1 vs 3 off-topic given an intent, though 2 vs 1
swaps). ⚠ int8
quantisation costs this use more than it costs search, so a threshold has to be measured on the
artifact that ships.

⚠ An off-topic question given an intent replaces one wrong answer (a file search) with another
("weather tomorrow" → tomorrow's calendar). The second is harder for a user to read as "not
understood". Neither path says "I don't know". That sentence needs an off-topic class of its own
(exemplars for "not a question Mia answers"), which was not tried.

### 21.4 ⚠⚠ The slots, not the intent, cap German

In 10 consulted questions the model (int8, exemplars, no cut) picked the right intent and
`planForIntent` returned `null`, so the grammar's catch-all stood. 8 of the 10 are German ("fotos aus berlin", "wo war ich am
dienstag"): `TimeGrammar` and the place/like/of anchors are English. The other two are English
phrasings the anchors miss ("a shot of a snowy village at dusk", "my day on the 3rd"). So a
better picker does nothing for German until MQ-D4's per-language slot grammar exists.

### 21.5 What follows

- ⭐ The shipped text tower, with per-intent exemplars and a margin cut, roughly triples the
  right answers among the 54 in-scope questions §16.3 hands to the model (8 → 27 here), at the
  cost of 1 swapped intent and 3 off-topic questions given an intent. No new download and no new native dependency, so this is a candidate backend for
  `ClassifyIntent`, ahead of any generative model.
- ⚠ It reaches only users who downloaded the photo-search model and turned on
  `QUERY_PLANNING`. That is a second consent, absent = no (§16).
- ⚠ Owed before building: real user utterances (from history on a device, with consent, or a
  second author) to replace this corpus; the margin re-measured on the on-device int8 path
  (the Kotlin `SiglipTextTokenizer` and the runtime, not PyTorch/ONNX on a Mac) and on the Core ML
  export; an off-topic class.
- Independent of any model: 22 of the 24 off-topic questions that reach the model becoming file searches is §16.3's
  catch-all doing its job too broadly. That is a grammar question. ✅ Narrowed in §22.

## 22. As built — the catch-all searches file names only for a lookup (2026-11-16)

§21.1's grammar finding, fixed without a model. The last-resort arm used to turn any leftover text
into a file-name search, so "what's the weather tomorrow" answered *"Searched your files for names
containing …"*. That explanation reads as though Mia understood.

### 22.1 The rule

A **file word** (`file`, `document`, …) settles it first: "which files are named invoice" opens as a
question and is still a name search. ⚠ That search is `viaCatchAll = false`, so a model may not
overrule it. §16.3 and `FindFilesNamed`'s KDoc always said so, but until §22 the code set `true`
for every leftover-text search, file word or not.

Without a file word, leftover text becomes `FindFilesNamed(viaCatchAll = true)` only when
`readsAsALookup` holds:

- **a lookup word anywhere** (`find`, `search`, `look`, `locate`, `open`, `show`, `get`, `fetch`,
  `where`) — "can you find the lease agreement" still searches; or
- **a bare phrase**: the first word is not a question word, an auxiliary, a non-lookup request
  verb (`tell`, `play`, `translate`, …) or a greeting. "invoice" and "kayaking last week" still
  search, because typing a name on its own is how people search.

Otherwise the plan is the ordinary `NoMatch`, which lists what Mia can be asked.

⚠⚠ **The refusal is decided ahead of the window arm, not by falling through to it.** Skipping the
file search for "what's the weather tomorrow" would otherwise reach `recallMoments(tomorrow)`,
"Looked at what you did tomorrow", which is a worse wrong answer than the one removed.

⚠ **The opener is checked on the first word only.** Words matched anywhere would catch the "with"
inside "notes from the workshop with anna". And the list is of *openers*, a closed class, not of
off-topic *subjects*, which are open-ended. `call`, `text` and `set` are left out because each
starts file names as often as requests.

⚠ `can`, `could` and `you` joined `STOP_WORDS`: before this, "can you find the lease agreement"
searched for `"can you lease agreement"`.

### 22.2 What it does not change

- **The model seam (§16.3).** `NoMatch` is second-guessable exactly as the catch-all is, so every
  sentence the model saw before, it still sees. Only the fallback when it has no opinion changes:
  "I can find …" in place of a file search.
- Every arm above the catch-all, and a quoted phrase, which never reached it.
- ⚠ `planForIntent(FIND_FILES_NAMED)` still accepts any leftover text: a model that picks the file
  search for "tell me a joke" gets one. §21.3's margin cut is the guard there.
- ⚠ The no-match still never says "I don't know that". §21.3's off-topic class is still owed, and
  `CAPABILITIES` does not mention the calendar.

### 22.3 What is proven

`QueryPlannerTest`: `anOffTopicQuestionIsANoMatch_neverAFileSearch` (12 off-topic questions),
`aLookupStillSearchesFileNames` (7 lookups, each still `viaCatchAll`) and
`aFileWordIsAPositiveSignal_evenInAQuestion` (3 questions, none `viaCatchAll`; a Codex review
found the gap). Replacing the guard with `true` fails two tests; removing the file-word arm fails
the third. `anUnrecognisedUtteranceSaysSo…` had asserted `FindFilesNamed("weather
like")` under a comment saying it must not; it now asserts `NoMatch`. ⚠ §21's corpus is not in the
tree, so the 22-of-24 figure was not re-measured. The test set is a new one by the same author.

## 23. Proposed — a composable query between the plan and the chain (2026-11-16)

**Status: proposal. Nothing here is built, and MQ-D11 below is not decided.** ⚠ It waits on
[`core-semantic-permissions.md`](core-semantic-permissions.md): a `Query` that combines filters
needs a grant that says which fields may be filtered on, and none exists (§24.5). It answers one
question: should a model, eventually, write chain-DSL callstacks directly? §16.8 already said
"stay last". This section says why, and what to build instead so the grammar improves now and
any later model has a small, checkable target.

### 23.1 What the grammar answers today

44 questions run through `QueryPlanner.plan` on master `c3f209a26`, clock 2026-11-16 12:00 UTC,
`OFFERED`. The probe was a throwaway test and is not in the tree.

| Class | Examples | Result |
|---|---|---|
| ✅ Works | "photos from last summer", "when was I last in paris", "what did I do last saturday", "how far did I run this week", "what is on my calendar tomorrow", "is the kitchen light on", "find the invoice" | the intended plan |
| ❌ A slot is dropped | "which pictures show a dog" → **all photos**; "photos from paris last summer" → place only; "the invoice from march" → name only | a plan that reads as an answer and ignores part of the question |
| ❌ A slot is misread | "show me photos from christmas" → a place called "christmas"; "which restaurants did I go to in lisbon" → a place named "lisbon"; "photos of my dog at the beach" → one label "dog beach" | the wrong filter |
| ❌ The wrong question | "when was the last time I made a picture of a dog" → a label search, not "when" | a list, not the date asked for |
| ⚠ No answer shape for it | "how often was I at the gym this month", "what's my fastest 5k", "how long did I stay in paris" | `NoMatch`, or a list of visits for the duration |
| ⚠ No data for it | "who was I with in paris" | `NoMatch` |
| ❌ German | "fotos aus berlin", "wann war ich zuletzt in paris", "finde die rechnung" | a file search for the whole sentence; "was habe ich letzten samstag gemacht" gets `NoMatch` only because "was" is an English opener |

⚠⚠ **Every "photos of X" answer is empty in production**, whatever the grammar does:
labels are inert at three layers (`inference-service.md` §37.1). Only "photos like X" can return
rows, and only with the model downloaded and `SEMANTIC_IMAGE_SEARCH` granted.

Most of the ❌ rows are not language problems. They come from the plan's shape: one intent, at
most one time window, one place or one content phrase, and a list as the only answer. A better
mapper (grammar or model) cannot express "photos of a dog in paris last summer" while the plan
cannot.

### 23.2 Why a model should not write chains

Size is not the obstacle. Our DSL is far smaller than SQL, and text-to-query over one fixed schema
is a task small models do well when trained for it: a T5-class seq2seq model is roughly 100–250 MB
in int8, and a 0.5–3B instruction model roughly 0.3–2 GB in int4. ⚠ Neither figure is measured on
this DSL. Constrained decoding (the model may only emit tokens the grammar allows) makes every
output parse, and `MiaChainValidator` makes every parsed chain safe. The obstacles are elsewhere:

1. **No training data.** There are no (utterance, chain) pairs. ⭐ The grammar can produce them:
   intents × slot values × paraphrases, the paraphrasing done once at build time by a large model
   over synthetic sentences, no user data.
2. ⚠⚠ **Valid is not right.** The validator proves a chain is *safe*: reads only, granted
   services, allowlisted projections, bounded. It cannot prove the chain answers the question. A
   wrong window passes and renders as an answer, which is §16.1's reason for keeping slots in the
   grammar. And a callstack is "inspectable but not legible" (`QueryPlan`'s KDoc), so the
   explanation line could not be derived from a generated chain without its own failure mode.
3. **The DSL cannot express half of Mia.** Visual search is a dedicated op, not a predicate (§5,
   MQ-4). Photos-at-place is a join Mia performs over two reads (§12.1). "Last summer" must stay a
   symbol that `TimeGrammar` resolves, never a timestamp a model invents. A model emitting chains
   meets the same walls the grammar does, one layer lower.
4. **More expressive queries need finer permissions** (MQ-D10 check 3). Grants are per service;
   the projection allowlist is the only finer control, and a free-form chain is what tests it.
5. **Schema churn.** Every reshape under House Rule 9 makes a chain-trained model stale.

### 23.3 MQ-D11 (proposed) — reads plan to a composable `Query`, which lowers to chains

A `Query` is one source plus combinable filters plus one answer shape:

| Part | Values |
|---|---|
| source | files, photos, timeline, places, workouts, devices, calendar |
| time | a **symbolic** expression (`LastSeason(SUMMER)`, `Named(christmas)`, `Weekday(SATURDAY, PREVIOUS)`), resolved by code at lowering |
| place | a name, as `FindPhotosAtPlace` and `RecallAtPlace` take today |
| content | `Label(text)` or `Like(text)`, the §13.2 distinction kept explicit |
| name | a file-name fragment |
| answer | `List`, `Latest`, `Count`, `Duration`, `Best(metric)` |

- **Legal combinations are a table, checked before lowering.** Content is legal on photos only;
  `Best(pace)` on workouts only; a time filter on files is refused, as `noMatchTimeOnFiles` does
  today, until `File.CreatedAt` is reachable by a predicate. An illegal `Query` is a `NoMatch`
  that names the missing part, never a silently narrower one.
- **Lowering is per source and per filter**, and a combination that needs two reads is a Mia-side
  join on the §12.1 pattern. "Photos of a dog in paris last summer" is the time-windowed photo read,
  the place join and the content op, intersected. `MiaChainValidator` stays the boundary for
  every chain this produces. Nothing in it changes.
- ⭐⭐ **The explanation is rendered from the `Query` by code.** "Searched your photos of “dog”
  taken around “paris” in summer 2025" names every filter, so a dropped or wrong one is visible
  to the user. No generator, grammar or model, ever writes that sentence.
- **Actions stay outside it.** `CreateEvent`, `ControlDevice` and `RunRoutine` remain their own
  typed plans with MQ-D7's confirmation. A `Query` is a read by construction, so the format
  cannot carry a write even if a generator emits one (§16.2, MQ-D10 check 1).
- **No wire change.** `QueryPlan` is plain Kotlin that never crosses the wire (its KDoc), and so is
  `Query`. No House Rule 9 bump.
- The 11 read intents become constructors of `Query`, so `QueryPlannerTest` keeps pinning them, and
  `MiaIntent` survives as the §16 picker's vocabulary.

### 23.4 What fills a `Query`, in order

1. **The grammar, now.** It emits `Query` instead of a single-slot plan, and the ❌ rows of §23.1
   become grammar work: "show"/"with" as content anchors, holidays as time symbols, place and time
   together, "how often"/"how long"/"fastest" as answer shapes. Per-language word lists and time
   grammar (MQ-D4) slot in at the same place.
2. **A small span tagger** (multilingual, tens of MB) that marks time, place, content and name
   spans, with code building the `Query` from them. It covers phrasing and German span-finding;
   German time *resolution* stays code.
3. **A small model emitting a `Query`** under constrained decoding, trained on grammar-generated
   pairs (§23.2 item 1). Its whole task is a handful of typed fields, which is what makes a small
   model plausible.
4. **Platform models where they exist.** Apple's on-device Foundation Models can emit typed
   structures directly, and Gemini Nano exists on some Android devices. Desktop has none, so this
   can only be an extra path, never the only one.

⚠⚠ **Steps 2–4 fill slots, which §16.1 forbids today.** This proposal does **not** lift that
rule. Lifting it owes, at least: the explanation rendered by code (above), symbolic time only,
and accuracy measured on a committed question set in English and German, not on a corpus written
by the grammar's author (§21's limitation). Until then step 1 is the whole proposal.

### 23.5 Owed before deciding

- **A committed question set** with expected `Query`s: supported questions in many phrasings,
  known gaps marked as expected failures, off-topic questions, German. ⚠ Written by someone other
  than the grammar's author where possible, ideally the maintainer's own questions. Its accuracy
  becomes a ratchet in the test suite.
  ✅ **Drafted 2026-11-17** as `QuestionSet` + `QuestionSetTest` in `:mia-service` `commonTest`.
  - Each case states the answer the question **means** in planner-neutral terms (source, time,
    place, content as label or likeness, name, answer shape), which is `Query`'s shape. Only the
    test's matcher reads `QueryPlan`, so the set carries over to MQ-D11 unchanged.
  - The ratchet runs both ways: a SUPPORTED case that stops matching is a regression, and a GAP
    case that starts matching fails until it is promoted.
  - **Commands are in it too**: `CreateEvent`, `ControlDevice`, `RunRoutine`, as the MQ-D7 card
    would show them. ⚠ Where the utterance leaves a slot open, the expected answer is a question
    back (`Action.ask`), not a guess. No planner produces one yet, so those cases are gaps by
    construction until a clarify turn exists.
  - Baseline, clock Monday 2026-11-16 12:00 UTC: **English 52/68, German 5/20** (88 cases), all
    `DRAFT`, up from 42/66 and 0/20 when the set landed. ⚠ Every case so far is
    `Provenance.DRAFT`, written by the grammar's author, so the English figure flatters it (§21's
    limitation). The number that counts starts with the first `MAINTAINER` batch.
  - ✅ **Fixed 2026-11-17**, each promoted to SUPPORTED with a `QueryPlannerTest` beside it:
    - ⚠⚠ **An explicit part of day now outranks the bare-hour convention.** "at 8 in the
      evening" was 08:00; it is 20:00, and "at 3 in the morning" is 03:00. ⚠ A part of day
      *alone* still fixes no time: "add dentist tomorrow morning" stays "when?"
      (`aPartOfDayAloneStillInventsNoTime`). ⚠⚠ And it counts only where it is bound to the
      time ("tonight", "in the …", after a day or the hour): in "add night shift handover
      tomorrow at 8 in the morning", "night" is title, and reading it proposed 20:00.
    - **Number words, after "at" only, and only without a clock time.** "at one" is 13:00 by the
      convention; "at noon" is 12:00. ⚠ A digit time anywhere wins: in "add lunch at five guys
      tomorrow at 8pm", "five" is the venue. ⚠⚠ And a number word is an hour only where the time
      expression ends: followed by nothing, am/pm, "o'clock", a day or a bound part of day. So
      "add lunch at five guys tomorrow" asks "when?" rather than proposing 17:00.
    - **Titles drop the request's scaffolding** ("remind me to", "an event", the "the" of "in the
      morning"), never a lone noun ("add a meeting at 10" stays "meeting").
    - ⚠⚠ **A title is the utterance minus what the time grammar consumed.** `EventTimeGrammar`
      returns the positions it used (`EventTime.consumed`), and the title keeps every other word.
      It used to strip anything that looked like time, which cost "lunch at five guys" its
      "five", "one on one with tom" its "one on one", and "book club" its "book". Only the first
      request verb is dropped.
    - **"last summer" is the most recent one that has ended.** In July that is last year's; in
      November, this year's.
    - **Labels are searched in the singular, by truncation only** ("cats" → "cat", "boxes" →
      "box"). ⚠⚠ The result is a prefix of the original phrase, so every label that matched before
      still matches. A rewrite would lose matches: "puppies" → "puppy" misses a stored "puppies",
      and "James Davies" → "james davy" misses a named face. So "-ies" is left alone. A likeness
      query keeps its wording.
    - **"open" is a stop word**, so it no longer leaks into the file name searched for.
    - **The calendar without a calendar noun**: "what's on …", and "anything / plans / busy /
      free" beside a calendar time. ⚠ Never without the time: "do I have anything from paris"
      is not a calendar question. ⚠ And never over a file word: "find files named plans for next
      week" stays a name search. ⚠⚠ Nor with a past qualifier: the agenda grammar looks forward
      only, so "was I busy last week" resolved to the rest of *this* week.
    - ⚠⚠ **German small talk is a no-match, not a file search.** German question and greeting
      openers are in §22's not-a-lookup list. This does not make Mia answer German; it stops the
      catch-all reading an unknown German opener as a lookup.
  - ⚠ **Still open** (gaps in the set):
    - ✅ ~~A missing time is refused~~ and ✅ ~~a past time today is planned anyway~~: since CL-1
      both are asked about (§25.9).
    - ✅ ~~A bare hour is still guessed~~: "dinner at 8" is 08:00 with "20:00 instead?" on the card
      since CL-4 (§25.12).
    - ✅ ~~No level slot~~ (2026-11-18): "dim/brighten/set … to N percent" is a `ControlDevice`
      with a level, lowered to `setLevel` ("0"…"100"). ⚠ Only devices with the `level`
      capability are offered, and a match with none is refused before any card ("can't be
      dimmed"), because the hub would refuse after the tap. ⚠ No number heard is never a guessed
      one ("How bright should it be?"). ⚠⚠ The level verb must open the request: "is the kitchen
      lamp set to 30 percent" is a state question and stays a read. ⚠ The capability narrows the
      chain **before** its bound (`lowerDeviceSearch(levelOnly)`), so many matching devices that
      cannot dim cannot crowd out one that can. One plain name read then tells "can't be dimmed"
      from "no such device".
    - ✅ ~~The calendar-noun path has the same forward-only problem~~ (2026-11-18):
      `AgendaTimeGrammar` reads the past.
      - "last week" is last Monday to Sunday, and "last weekend" the weekend before this week's.
      - "last friday" and "what was on friday" are the most recent Friday before today.
      - A past-tense "this week" is Monday until today.

      The inferred cue no longer refuses the past ("was I busy last week" reads last week), and
      "last weekend" is a time, not a "most recent" signal (`isLatestSignal`). ⚠⚠ A past the
      grammar cannot place ("a week ago", "the previous week", "earlier") is refused by name, on
      both paths, never answered about other dates. ⚠ `TimeGrammar` (the timeline's) still has no
      weekend.
    - Every §23.1 row that needs a second slot or an answer shape, and German itself.
- **A spike** before any model work: the smallest model that fills a `Query` reliably on that set,
  in both languages, measured on the int8 or int4 artifact that would ship (§21.3's lesson).

## 24. The pipeline as interfaces (2026-11-17)

```
Utterance ──planner──▶ QueryPlan ──lowering──▶ callstack ──validator──▶ execute ──▶ MiaAnswer ──▶ [rich cells]
            (+ ClassifyIntent)                   List<Data>   (capability grant)
```

Each stage's types, **as built** unless marked *proposed*. Bodies are trimmed to the shape;
KDoc, `create` factories and `Fields`/`Params` id constants are omitted. Proposed types follow
§23 (MQ-D11) and [`core-semantic-permissions.md`](core-semantic-permissions.md); none of them
exist.

### 24.1 The entry: `:mia-service` ops (wire, `MiaService` v1)

```kotlin
interface MiaService : Service                // "tenshu/mia/service", version = 1

interface AskMia : Operation {                // "tenshu/mia/service/askMia" — Io, Terminal
    fun askMia(utterance: String, nowEpochMs: Long, timeZoneId: String): RequestObject  // → MiaAnswer
}

interface ConfirmMiaAction : Operation {      // "tenshu/mia/service/confirmMiaAction" — Io, Terminal
    fun confirmMiaAction(token: String): RequestObject                                  // → MiaAnswer
}
```

⚠ Under `core-semantic-permissions.md` SP-D2 these two are the Mia **app's** whole permission:
two request templates. Everything below runs proxy-side, on the user's behalf, under a capability
grant.

### 24.2 Planner: utterance → `QueryPlan` (plain Kotlin, never on the wire)

```kotlin
object QueryPlanner {
    fun plan(utterance: String, nowMs: Long, zone: TimeZone,
             actionOffer: MiaActionOffer,
             granted: Set<MiaSource> = MiaSource.entries.toSet()): QueryPlan
    fun planForIntent(utterance: String, nowMs: Long, zone: TimeZone,
                      intent: MiaIntent,
                      granted: Set<MiaSource> = MiaSource.entries.toSet()): QueryPlan?  // §16
}

enum class MiaActionOffer { OFFERED, WITHHELD }      // WITHHELD on iOS route-1 (§19.2)

sealed interface QueryPlan {
    val explanation: String
    val source: MiaSource?                            // null for NoMatch / ActionWithheld

    // reads
    data class FindPhotos(val window: TimeWindow, val limit: Int, ...)
    data class FindFilesNamed(val text: String, val limit: Int, ..., val viaCatchAll: Boolean = false)
    data class FindFilesContaining(val text: String, val limit: Int, ...)   // §30 — DOCUMENT_TEXT
    data class FindPlaces(val text: String, val limit: Int, ...)
    data class RecallMoments(val window: TimeWindow, val limit: Int, ...)
    data class RecallAtPlace(val text: String, val limit: Int, val latestOnly: Boolean, ...)
    data class FindPhotosOfLabel(val text: String, val limit: Int, ...)
    data class FindPhotosLike(val text: String, val limit: Int, ...)
    data class FindPhotosAtPlace(val text: String, val limit: Int, ...)
    data class FindWorkouts(val window: TimeWindow, val limit: Int, ...)
    data class FindDevices(val text: String, val limit: Int, ...)
    data class QueryCalendar(val window: AgendaWindow, val limit: Int, ...)
    // actions — confirmed through MiaAction, never executed by the planner (MQ-D7)
    data class ControlDevice(val text: String, val on: Boolean, val limit: Int, ...)
    data class RunRoutine(val text: String, ...)
    data class CreateEvent(val title: String, val startLocal: LocalDateTime, ...)
    // no read
    data class ActionWithheld(override val explanation: String)
    data class NoMatch(override val explanation: String)
}

data class TimeWindow(val startMs: Long, val endMsExclusive: Long, val label: String)

enum class MiaIntent(val id: String, val description: String)   // the 12 reads, §16's menu (+ §30)

enum class MiaSource(val serviceId: String, val chainReferenceId: String,
                     val preference: Preference<Boolean>,          // "mia.grant.<key>", REALM, default true
                     val writePreference: Preference<Boolean>? = null) {
    FILES, TIMELINE, FITNESS, PLACES, DEVICES, ROUTINES, LABELS, VISUAL_SEARCH, DOCUMENT_TEXT, CALENDAR
}
```

*Proposed* (§23.3): the read variants collapse into one composable `Query`. Actions,
`ActionWithheld` and `NoMatch` stay as they are.

⚠ **`MiaIntent` does not go away with it.** Today an intent *is* a read variant (one each).
Under `Query` it becomes the pair a model may pick, `(QuerySource, AnswerShape)`: "photos,
as a list", "timeline, last time". Everything else in a `Query` stays grammar-filled (§16.1).
So `ClassifyIntent`'s menu survives MQ-D11 as is; only what an intent *names* changes
(MQ-D4's note).

```kotlin
data class Query(
    val source: QuerySource,
    val time: TimeExpr? = null,
    val place: String? = null,
    val content: ContentFilter? = null,
    val name: String? = null,
    val answer: AnswerShape = AnswerShape.List,
    val limit: Int = QueryPlanner.DEFAULT_LIMIT,
)   // : QueryPlan, explanation rendered from the fields by code, never by a generator

enum class QuerySource { FILES, PHOTOS, TIMELINE, PLACES, WORKOUTS, DEVICES, CALENDAR }

sealed interface TimeExpr {                                     // symbolic; resolved at lowering
    data class Relative(val unit: TimeUnit, val offset: Int)    // "last week", "this month"
    data class Season(val season: SeasonName, val which: Which) // "last summer"
    data class Weekday(val day: DayOfWeek, val which: Which)    // "last saturday"
    data class Month(val month: Month, val year: Int?)          // "november 2024"
    data class Holiday(val id: String, val year: Int?)          // "christmas"
    data class Range(val from: TimeExpr, val to: TimeExpr)
}

sealed interface ContentFilter {
    data class Label(val text: String)    // "photos of …" — reads MediaLabel rows (inert today, §23.1)
    data class Like(val text: String)     // "photos like …" — PhotosLike, ranked
}

sealed interface AnswerShape {
    data object List : AnswerShape
    data object Latest : AnswerShape                      // "when was I last …"
    data object Count : AnswerShape                       // "how often …"
    data object Duration : AnswerShape                    // "how long did I stay …"
    data class Best(val metric: String) : AnswerShape     // "fastest 5k" — per source
}
```

⚠ A legality table (§23.3) refuses a `Query` whose parts the source cannot answer, before lowering.

### 24.3 Inference: `:inference-service` ops

As built, and used by Mia:

```kotlin
interface ClassifyIntent : Operation {        // "tenshu/inference/classifyIntent" — Io, Terminal
    fun classifyIntent(utterance: String, candidates: List<IntentCandidate>): RequestObject
}                                              // → TList<IntentChoice>; empty on any failure (§16.4)

interface IntentCandidate : Composite { val intentId: TString; val description: TString }
interface IntentChoice : Composite { val intentId: TString }

interface PhotosLike : Operation {            // "tenshu/inference/photosLike" — Io, Terminal
    fun photosLike(text: String, limit: Int): RequestObject      // → TList<SimilarPhoto>
}
interface SimilarPhoto : Composite { /* filePath: String, scorePerMille: Int */ }

enum class InferenceCapability(val id: String, ...) {           // two-switch consent, absence = no
    TEXT_IN_IMAGES, SEMANTIC_IMAGE_SEARCH, CONTENT_TAGGING, FACE_CLUSTERING,
    QUERY_PLANNING, SPEECH_TO_TEXT;
    val realmConsent: Preference<Boolean>      // "inference.realm.<id>",  default false
    val deviceConsent: Preference<Boolean>     // "inference.device.<id>", default false
}
```

**Does a `Query` need new inference ops?** Not for §23.4 step 1: the grammar fills the `Query`,
and `ClassifyIntent` stays the picker. Each later step needs one, and they differ in what crosses
the wire:

```kotlin
// Proposed, §23.4 step 2 — a span tagger. The model marks spans; the GRAMMAR builds the Query.
interface TagQuerySpans : Operation {         // "tenshu/inference/tagQuerySpans" — Io, Terminal
    fun tagQuerySpans(utterance: String, languageTag: String): RequestObject   // → TList<QuerySpan>
}
interface QuerySpan : Composite {
    val kind: TString        // "time" | "place" | "content" | "name" | "answer"
    val start: TInteger      // UTF-16 offsets into the utterance
    val end: TInteger
}

// Proposed, §23.4 steps 3–4 — a model fills the Query itself (constrained decoding / a platform model).
interface DraftQuery : Operation {            // "tenshu/inference/draftQuery" — Io, Terminal
    fun draftQuery(utterance: String, languageTag: String): RequestObject      // → QueryDraft?
}
interface QueryDraft : Composite             // the Query's fields, with TimeExpr as a symbol id + args
```

⭐ **Prefer `TagQuerySpans`.** A span carries offsets, not values, so the model never states a
time, a place or a name. The grammar reads them from the utterance, which keeps §16.1's rule
nearly intact and keeps `Query` off the wire. `DraftQuery` puts the slots in the model's hands,
needs `QueryDraft` as a schema composite (a new wire shape, `InferenceService` version bump and
`SchemaMigration`, House Rule 9), and owes everything §23.4 lists before it may run.
⚠ Both gate on `QUERY_PLANNING` consent, as `ClassifyIntent` does.

### 24.4 Lowering: `QueryPlan` → callstack (`:mia-service-proxy`, internal)

```kotlin
internal class QueryPlanLowering(private val context: TContext) {
    fun lower(plan: QueryPlan): List<Data>?   // null for a plan with nothing to run
    // + the second reads of the joins: lowerMomentsAtPlace, lowerPhotosNear, lowerLabelSearch,
    //   lowerLiveFiles (§18's existence check), lowerCalendarOccurrences, lowerPhotosLike
}
```

A lowered chain is an ordinary callstack, e.g. `FindFilesNamed`:
`defaultFileSystem.root.files.traverse().filter<File> { name.contains(text) }.take(limit)
.select { fields(PATH); relations(CreatedAt) }.getAll()`.

*Proposed:* `lower(query: Query): List<List<Data>>`. A combination of filters can need more than
one read, and Mia joins the results on the §12.1 pattern.

### 24.5 Validator: callstack → verdict (`:mia-service-proxy`)

```kotlin
object MiaChainValidator {
    data class Policy(
        val allowedOperationIds: Set<String>,
        val allowedServiceIds: Set<String>,       // MiaSource.chainReferenceId of each granted source
        val fieldUses: Map<String, Set<FieldUse>>,  // field/property/relation id → permitted uses
        val boundingOperations: Map<String, String>,  // list op id → the param that caps it
        val maxRows: Int, val maxSteps: Int, val maxNestingDepth: Int,
    )
    enum class FieldUse { PROJECT, FILTER, SORT, AGGREGATE, TRAVERSE }   // by the reference's position
    sealed interface Verdict { data object Allowed; data class Refused(val reason: String) }
    fun validate(callstack: List<Data>, policy: Policy): Verdict
}
// QueryPlanLowering.policyFor(granted: Set<MiaSource>): Policy — POLICY narrowed to the grants,
// services AND the source-owned ops (photosLike, queryOccurrences, the two photo ops)
```

✅ **Built 2026-11-17** (`core-semantic-permissions.md` §3.2): `validate` walks the whole tree and
classifies every reference by where it sits: a top-level relation step is TRAVERSE, a `filter`
predicate FILTER, a `sortBy` selector SORT, a `sumOf`/`minOf`/`maxOf` selector AGGREGATE
(`core-chain-aggregates.md` A1), a `select` selector PROJECT. A reference in a literal
position, a selector outside `select` and a bare value as a chain step are refused. Ops nested in a
predicate meet the op allowlist like top-level ones. `MiaChainValidatorTest` has one refusal per
use, each mutation-checked, and `everyPlannerChainPassesTheValidator` covers every chain the proxy
runs, because the table fails closed.

*Proposed* (`core-semantic-permissions.md` SP-D3): `Policy` becomes a derived capability grant.
`FieldUse` is already built as above; what remains is deriving the table instead of writing it:

```kotlin
data class CapabilityGrant(
    val reach: Set<String>,                          // service / relation ids
    val invoke: Set<String>,                         // op ids (read class unless a write tier)
    val fields: Map<String, Set<FieldUse>>,          // composite field/property/relation id → uses
    val bounds: Bounds,                              // rows, steps, depth, bounding param per list op
    val rowScope: List<Data>? = null,                // an injected predicate, SP-D2
)
enum class FieldUse { PROJECT, FILTER, SORT, TRAVERSE }   // ⚠ FILTER and SORT are reads (SP-D3)

fun CapabilityGrant.Companion.forMia(granted: Set<MiaSource>, writable: Set<MiaSource>): CapabilityGrant
```

### 24.6 Execute → `MiaAnswer` (wire composites, `MiaService` v1)

```kotlin
interface MiaAnswer : Composite {             // "tenshu/mia/answer"
    val verdict: TString        // "answered" | "noMatch" | "confirm" | "unavailable"
    val explanation: TString    // the plan's explanation — what was actually searched
    val hits: TList<MiaHit>
    val action: MiaAction?      // present iff verdict == "confirm"
}

interface MiaHit : Composite {                // "tenshu/mia/hit"
    val target: DataId          // what a tap opens (control-cross-app-open.md TT-1c)
    val title: TString
    val subtitle: TString
    val at: UnixInstant         // 0 = unknown
}

interface MiaAction : Composite {             // "tenshu/mia/action"
    val token: TString          // single-use; spent by ConfirmMiaAction
    val title: TString          // the RESOLVED action (MQ-D7)
    val detail: TString
}
```

⚠⚠ A refusal is `noMatch` or `unavailable`, never `answered` with no hits (§14.1).

*Proposed:* `Count`, `Duration` and `Best` answers carry a value that is not a row ("6 times",
"2 h 10 min"). That needs an optional field: `val summary: MiaSummary?` with `kind`, `value` and
`unit`. ⚠ It reshapes `MiaAnswer`, so `MiaService` → v2 with its `SchemaMigration` in the same
change (House Rule 9). Every client moves in lockstep.

### 24.7 Rich cells (`:mia-shared-logic` → `:mia-shared-ui`)

```kotlin
sealed interface MessageBody {
    data class Text(val text: String)
    data class Citations(val caption: String, val hits: List<Hit>)       // verdict "answered"
    data class Confirmation(val title: String, val detail: String,
                            val token: String, val done: Boolean = false) // verdict "confirm"
    // M3 mock shapes, rendered by ChatScreen, produced only by MockConversationRepository:
    data class PhotoGrid(val caption: String, val photoLabels: List<String>)
    data class PlaceCard(val name: String, val detail: String)
    data class DeviceAck(val text: String)
}
data class Hit(val target: DataId, ...)   // the glyph switches on target's type id
```

⚠ The real path renders every answer as **one** `Citations` cell (or a `Confirmation`). The
`PhotoGrid` / `PlaceCard` cells §1 and §14.7 name exist only for the mock. A photo answer today is a
citation list with a photo glyph, not a grid. *Proposed:* a `Count`/`Duration`/`Best` answer
renders its `summary` as a headline over the citations that back it, so the number always comes
with the rows it was computed from (MQ-D1).

---

## 25. Proposed — the clarify turn: asking back, and hearing the answer (2026-11-17)

**Status:** proposed, not decided. No code. It closes the command gaps the question set records
(§23.5 "Still open"): a missing time, a bare hour, a time already past today, and the dead-end
"Which one did you mean?". Nothing here needs a model, and nothing here lifts §16.1.

### 25.1 Why: Mia already asks questions it cannot hear the answer to

- **A missing slot is refused.** "add dentist tomorrow" answers *"I can add that once you tell me
  when"*. The user must retype the whole request.
- ⚠⚠ **Disambiguation is a dead end.** Two devices or two routines matching a name answer
  `noMatch` ending in *"Which one did you mean?"* (`AskMiaImplementation`, the device and routine
  arms). The reply arrives as a fresh `askMia` with no memory of the question, so "the kitchen one"
  is planned from nothing. MQ-D4 called disambiguation "a first-class answer type, rendered as
  selectable cells"; it was never built.
- **A bare hour is guessed** ("dinner at 8" → 08:00) and **a past time today is planned** ("a
  meeting at 10", said at noon). Only MQ-D7's card stands between either and a wrong row.

What these lack is not language understanding. It is **dialog state**: a plan that waits for one
value, and a reply read only as that value. Voice makes it mandatory (MQ-D7's voice note): a spoken
turn cannot be retyped.

### 25.2 The model: frame-based slot filling, with the write op as the frame

This is the standard shape (Alexa's dialog model, Dialogflow's required parameters, Rasa forms):
an intent is a **frame** of typed slots. What is missing is found by comparing the frame with what
was heard, and the question, the parser and the choices come from the **slot's type**, never from
the intent. Tenshu has one advantage those systems lack: the frame already exists, because every
Mia command executes one write op, and that op's schema declares its params.

| Command | Frame (the op) | Its params, by who fills them |
|---|---|---|
| `CreateEvent` | `SaveEvent` | **utterance**: `TITLE`, `START_LOCAL`. **default**: `END_LOCAL`, `CALENDAR_ID`, `TIME_ZONE_ID`. **minted**: `EVENT_ID` |
| `ControlDevice` | `IssueDeviceCommand` | **utterance**: `TARGET_DEVICE_ID`, `VERB` (on/off). **minted**: `COMMAND_ID` |
| `RunRoutine` | `RunRoutineNow` | **utterance**: `ROUTINE_ID` |

⚠⚠ **What the schema does not say yet.** Every one of these params is declared `string(...)`.
The schema knows a param exists and whether it is optional, but not that `START_LOCAL` is a local
date-time or that `TARGET_DEVICE_ID` names a `HomeDevice`. "Optional" also does not say "has a
default". So the frame's *shape* can be read from the schema, but how to ask for a slot cannot be,
yet.

### 25.3 The two paths: a command lowers like a query

A filled command becomes an ordinary op call on the owning service, exactly as a filled query
becomes a chain. The write path runs in two phases, with MQ-D7's confirmation between them:

```
Read:   utterance ─planner─> QueryPlan ─lowering─> callstack ─capability grant─> execute ─> answer

Write:  utterance ─planner─> command, partly filled ⇄ clarify (CL-D1 … CL-D5)
                     ├─ resolve defaults and candidates: READS, lowered and checked as above
                     └─> confirmation card (token)
        tap ───────> lowering: frame + resolved values ─> op call ─request template─> execute ─> ack
```

- **As built, each command lowers itself by hand.** `ConfirmMiaActionImplementation` has one branch
  per `PendingMiaAction`, and each builds its op's params map and calls `dispatchOperation`. So the
  write already *is* a normal op call, but it is hand-assembled and nothing checks it.
- ⭐ **With the frame (§25.2, CL-D3) the lowering becomes generic.** The frame names the op and where
  each param comes from, so "resolved command → op call" is one mechanical step for every command.
  The per-action branches collapse into it, and a new write intent costs a `MiaFrames` entry, not a
  branch.
- ⭐⭐ **The frame is the write's request template** (`core-semantic-permissions.md` SP-D2). A
  write's shape never varies: always `SaveEvent` with these params, only the values change. So the
  frame *is* the template. Its utterance-filled params are the placeholders, clarify fills a
  placeholder, and the template matcher checks the call before dispatch. The two permission kinds
  then line up with the two paths:
  - **capability grants for what Mia reads**, because a read chain is composed and varies;
  - **request templates for what Mia writes**, because a write is one fixed op call.
- ⚠ **Lowering the write happens at tap time, never at plan time.** It is built from the values
  already resolved and shown (MQ-D7). So the write never appears in a read callstack, and the
  read validator stays reads-only (MQ-D10 check 1).
- ⚠ **The checks differ in depth because the shapes do.** A read chains steps (traverse, filter,
  sort, take), so it needs the field-use walk. A write is a single op call, so a template match is
  the whole check.

### 25.4 Decisions (proposed)

**CL-D1 — A clarification references a param of the write op, for one of three reasons.**
`QueryPlan.Clarify(partial, param, reason, candidates, explanation)`, where:
- `partial` is the command plan resolved so far;
- `param` is the op param's schema id (`tenshu/calendar/service/saveEvent/startLocal`);
- `reason` is one of three:
  - **`MISSING`**: a param the utterance fills, with no value heard ("add dentist tomorrow").
  - **`AMBIGUOUS`**: more than one value fits. That is either several candidates (two lights
    called "kitchen") or a *partial* value (an hour with no half of the day).
  - **`INVALID`**: a value was heard and breaks a constraint on the param (a start that has
    already passed).

Every case §23.5 records is one of the three; none needs a new kind. It is plain Kotlin and never
crosses the wire, like every `QueryPlan` (§24.2).
- ⚠ One param at a time. A plan with two open params asks for the first; a second clarify follows
  if needed.
- ⚠ Only commands clarify. A read with a missing value already has an honest default it names
  ("your calendar for **today**"), and asking would add a turn to every question.

**CL-D2 — How to ask, parse and suggest comes from the slot type, through one registry.**
`SlotType` is an interface with three members:
- `question(param)`, the sentence asked;
- `choices(partial, param, reason)`, the chips;
- `parse(reply, partial)`, the value or `null`.

A small set of types covers every param above:

| Slot type | Parse | Choices |
|---|---|---|
| local date-time | `EventTimeGrammar`, restricted to a time and date | representative times (CL-Q1) |
| entity reference (`HomeDevice`, `Routine`) | a name match against the **candidates offered**, never the realm | one chip per candidate, from the read chain that found them |
| free text (a title) | the reply as it is | none |

- ⭐ A new write intent needs **no clarify code** as long as its params' types are registered: its
  frame comes from its op, and its questions from its types.
- ⚠ The question text comes from the schema phrase that `core-semantic-permissions.md` SP-D4 wants
  for consent sentences ("When should it start?", "Which light?"). It is written and translated
  once, for both uses.

**CL-D3 — Until the schema carries semantic types, Mia keeps the param → slot-type table.**
`MiaFrames` maps each op param to two things: **who fills it** (utterance / service default /
minted) and **its slot type**. It sits beside the lowering, like the capability tables (SP-Q3).
- ⚠⚠ Keyed by **param id**, deliberately. Moving the type into the schema (a semantic param type in
  the DSL) reshapes every op it touches under House Rule 9, so it waits until a second consumer
  needs it: Rei's Skills, or a third write intent. Then the registry is keyed by type, and this
  table shrinks to "who fills it". That matches `core-realm-data.md`'s rule: meaning lives in the
  schema, and presentation lives with each consumer.
- ⚠ "Has a default" is asked of the service, not inferred from `isOptional`. The calendar's default
  calendar and default duration are already preference rows (`CalendarSlots`); the table names the
  resolver for each defaulted param.

**CL-D4 — The pending clarification lives proxy-side, exactly like a pending action.**
A token-keyed registry with the `MiaActionRegistry` rules: single-use, a 5-minute TTL, in memory,
lost on a proxy restart ("ask me again").
- ⭐ The token is a **narrow capability**, as for actions. It names one param of a plan the proxy
  holds, so a reply can fill that param and nothing else: never the title, the target or the verb,
  unless that is the param asked for.
- ⚠ One open clarification per conversation. A new one, or any confirmation, replaces it, so a
  stale chip cannot fill a plan the user has moved past.

**CL-D5 — The answer comes back through one new op, as a choice or as free text.**
`replyToMia(token, utterance, nowEpochMs, timeZoneId)`.
- A **choice** is a canned reply: each chip carries a canonical `reply` ("19:00",
  `ref:<deviceId>`) beside its localised `label`. A tap sends the `reply`, so a tap and a spoken
  answer meet the same `SlotType.parse`.
- ⚠⚠ **A reply that does not parse as the param is a new question.** The proxy drops the
  clarification and plans the utterance as `askMia` would. A user who changes their mind ("actually,
  what's on tomorrow") is answered, not re-asked. ⚠ Never the reverse: an ordinary `askMia` is never
  read against an open clarification, which is why the reply has its own op and not an optional
  `askMia` parameter.
- ⚠ The result is an ordinary `MiaAnswer`: `confirm` with the resolved card, or another `clarify`.
  **A clarify turn never writes.** MQ-D7's card stays the only path to a row, so a missing time costs
  two taps: the chip, then confirm.

**CL-D6 — A bare hour is `AMBIGUOUS`, and is answered on the card, not with a turn.**
Asking for every bare hour would add a turn to "dentist at 9", which the convention gets right. So
an `AMBIGUOUS` param whose slot type ranks one value first (1–7 → pm, 8–12 → am) resolves to that
value, and the confirmation card carries the runner-up as a one-tap alternative ("20:00 instead?").
A turn is spent only when no value ranks first: candidates of equal standing, such as two lights.
- ⚠ Only a **bare** hour is ambiguous. An hour with am/pm, a bound part of day or a clock time
  ("18:30") is not, and gets no alternative.
- ⚠ Not ranked from the title. "Dinner at 8" meaning 20:00 is true, but a meal-word table is a
  vocabulary that never ends, and one tap on the alternative is cheaper.

**CL-D7 — Only where actions are offered.**
iOS route-1 and the web tab run `MiaActionOffer.WITHHELD` (§19.2, §20). Their commands withhold at
the intent, ahead of any slot, and §19.2's reasoning holds unchanged: asking "what time?" there
would walk the user through a request that runtime then refuses.

**CL-D8 — The question set is the acceptance test.**
`Action.ask` already states these expectations (§23.5). It becomes the param and reason, and the
matcher maps `QueryPlan.Clarify` onto it. The GAP cases promote as the turn lands. A free reply
needs a second utterance, so the set grows a two-turn `Case`: utterance, reply, expected confirm.

### 25.5 What the derivation produces for today's gaps

These are outputs of CL-D1 and CL-D2, not cases to hand-code.

| Utterance | Param | Reason | Asked | Chips |
|---|---|---|---|---|
| add dentist tomorrow | `saveEvent/startLocal` | `MISSING` | "When tomorrow should it start?" | Morning 09:00 · Afternoon 14:00 · Evening 19:00 · Other time |
| add dentist tomorrow morning | `saveEvent/startLocal` | `MISSING` (date and part of day heard) | "When tomorrow morning?" | 08:00 · 09:00 · 10:00 · Other time |
| add a meeting at 10 (said at noon) | `saveEvent/startLocal` | `INVALID` (in the past) | "10:00 has passed today. When?" | Tomorrow 10:00 · Today 22:00 |
| add dinner at 8 | `saveEvent/startLocal` | `AMBIGUOUS`, ranked | no turn: the card says 08:00 | "20:00 instead?" on the card |
| add tomorrow at 1pm | `saveEvent/title` | `MISSING` | "What should I call it?" | none: free text |
| turn off the light (two lights) | `issueDeviceCommand/targetDeviceId` | `AMBIGUOUS`, unranked | "Which light?" | one chip per candidate |
| run my evening routine (two) | `runRoutineNow/routineId` | `AMBIGUOUS`, unranked | "Which routine?" | one chip per candidate |

- ⚠ "Other time" is not a reply. It focuses the composer (or the microphone), and the next
  utterance goes to `replyToMia`.
- ⚠ The constraint behind `INVALID` ("a start is not in the past") belongs to the slot type's
  use for `START_LOCAL`, so it lives in `MiaFrames` beside the type, not in the grammar.

### 25.6 Wire shape (proposed): `MiaService` v2

```kotlin
interface MiaAnswer : Composite {             // + one field
    // verdict gains "clarify"
    val clarification: MiaClarification?      // present iff verdict == "clarify"
}

interface MiaClarification : Composite {      // "tenshu/mia/clarification"
    val token: TString                        // single-use; spent by ReplyToMia
    val param: TString                        // the op param asked for: ".../saveEvent/startLocal"
    val reason: TString                       // "missing" | "ambiguous" | "invalid"
    val question: TString                     // "When tomorrow should it start?"
    val choices: TList<MiaChoice>
}

interface MiaChoice : Composite {             // "tenshu/mia/choice"
    val label: TString                        // localised, shown: "Evening 19:00"
    val reply: TString                        // canonical, parsed: "19:00"
}

interface MiaAction : Composite {             // + one field, for CL-D6
    val alternatives: TList<MiaChoice>        // "20:00 instead?"; empty for most actions
}

interface ReplyToMia : Operation {            // "tenshu/mia/service/replyToMia" — Io, Terminal
    fun replyToMia(token: String, utterance: String, nowEpochMs: Long, timeZoneId: String): RequestObject
}
```

- ⚠⚠ **A reshape, so `MiaService` → v2 with its `SchemaMigration` in the same change** (House
  Rule 9). `MiaAnswer` and `MiaAction` gain fields and the service gains an op.
  `SchemaShapeBaselineEnforcementTest` names every one of them. Every client moves in lockstep.
- ⚠ `param` and `reason` are for the client's rendering and for tests. The client never sends them
  back; the token already names them proxy-side (CL-D4).
- ⚠ §24.6's proposed `summary` field is a second `MiaAnswer` reshape. If both land in the same
  release they should share the bump; neither should wait for the other.
- ⚠ An alternative's tap is a reply against the **card's** token. The proxy re-resolves, mints a new
  card and invalidates the old one, so the first card cannot be confirmed afterwards.
- ⚠ Under `core-semantic-permissions.md` SP-D2 the Mia app's permission grows a third template,
  `replyToMia(?token, ?utterance, ?now, ?zone)`. It reaches nothing new: it is bounded by the plan
  and param the token names.

### 25.7 Phasing (proposed)

1. **CL-1, proxy:**
   - `QueryPlan.Clarify`, `SlotType`, and `MiaFrames` for `SaveEvent`;
   - the pending registry, `replyToMia`, and v2 with its migration;
   - the `startLocal` clarifications (`MISSING`, `INVALID`);
   - the generic frame → op-call lowering (§25.3), replacing `ConfirmMiaAction`'s per-action
     branches for all three commands at once, so no command is left on the hand-built path.

   Tested proxy-side like `AskMiaCreateEventTest`. ⚠ The template check on that call waits for
   SP-Q2's walker; until then the frame is the only thing that shapes it.
2. **CL-2, the Android and desktop app:**
   - a `MessageBody.Clarification` cell with chips;
   - "Other time" focusing the composer;
   - the composer routing its next send to `replyToMia` while a clarification is open.
3. **CL-3, entity references:** `MiaFrames` for `IssueDeviceCommand` and `RunRoutineNow`, and the
   entity-reference slot type. It replaces the two dead-end "Which one did you mean?" answers.
4. **CL-4, ranked ambiguity:** the bare-hour alternative on the card (CL-D6), once CL-1's reply path
   exists.
5. **Smoke:** House Rule 8 for CL-2 (it changes `androidMain`), and a two-turn click-through on a
   device. §14 is why: the track's last click-through found six defects no test saw.

### 25.8 Open

- **CL-Q1 — representative values.** 09/14/19 is a guess. A `:preference-service` row ("my morning
  starts at 7") is the obvious home, but only if anyone changes it; ship constants first.
- **CL-Q2 — voice.** A spoken "nine" must reach the reply path, never `askMia`. The voice turn has
  to know a clarification is open. That is CL-2's composer-routing rule, but it lives in the
  dictation path, which `inference-service.md` owns.
- ~~**CL-Q3 — where the token lives client-side.**~~ **Decided and built (§25.10):** only the
  latest question is live and older chips render disabled, because one open clarification per
  conversation (CL-D4) makes older ones dead anyway. The token travels with the tap.
- **CL-Q4 — semantic param types in the schema.** When `MiaFrames`' slot types move into the DSL
  (CL-D3): a `localDateTime(...)` / `reference<HomeDevice>(...)` param declaration. It reshapes
  `CalendarService`, `HomeDeviceService` and `RoutineService` ops. Worth doing once, for all
  consumers: Mia's slots, SP-D4's consent sentences, and the validator's field types.
- **CL-Q5 — German.** Every slot type's parser is English. A German clarification is blocked on
  whatever answers §23.4 for German, not on this design.

### 25.9 As built — CL-1, the proxy half (2026-11-17)

`askMia` asks for a missing or impossible event start, or a missing title, and `replyToMia`
hears the answer. `MiaService` is v2.

- **Wire:**
  - `MiaClarification` (token, param, reason, question, choices) and `MiaChoice` (label, reply);
  - `MiaAnswer.clarification` and the `clarify` verdict;
  - `MiaAction.alternatives`, shipped empty until CL-4;
  - the `replyToMia` op;
  - an empty v1 → v2 `SchemaMigration`, because Mia stores no rows.
- **Planner** (`:mia-service`):
  - `QueryPlan.Clarify` carries the op, the values heard, the param, the reason, canonical
    choices, and what is known of a date-time param (the day, the part of day, a rejected time).
  - `MiaFrames` has the three frames. `MiaFramesTest` pins each one against its op's schema.
  - `QueryPlanner.answerClarification` fills the param and runs the frame's checks again (title,
    then start, then "not in the past"), so a reply can produce the next question.
- **Proxy:**
  - `MiaActionRegistry` holds clarifications under the action rules: single-use, 5 minutes, in
    memory.
  - `AskMiaImplementation` checks the write's preconditions (the grant, a default calendar)
    before asking.
  - `ReplyToMiaImplementation` sends a parsed reply through `answerPlan` and anything else
    through `answerUtterance`.
  - ⭐ `ConfirmMiaAction` lowers every confirmed action through its frame (§25.3). Its three
    hand-written branches are gone, and a frame param with no value fails closed.
- **Web:** `replyToMia` is in `MiaPlugin.EXCLUDED_OPS` beside `confirmMiaAction`, so a WITHHELD
  tab cannot reach it (`MiaWebContractTest`).

**Where it deviates from the design, and why:**

- ⚠⚠ **Asking needs the verb first.** `opensWithCreateVerb` allows polite lead-ins ("please",
  "can you"). The first run asked *"What time?"* for "can you recommend a good **book**": "book" is
  a create verb, so the sentence was already planned as an event and refused for lack of a time.
  Asking would coach the user into an event they never wanted. Without a time, such a sentence
  keeps the plain refusal.
- ⚠⚠ **A reply must be a time and nothing else** (CL-D5, tightened by review). Every word has to
  belong to the time expression or be filler ("make it 9", "how about nine"). Otherwise the reply
  is a new question: "actually, what's on my calendar tomorrow at 3pm" holds a time, and reading it
  as the answer booked the dentist for 15:00. Relative replies ("in 10 minutes") are parsed before
  clock ones, so they are never read as 10:00.
- ⚠ **One open clarification per proxy, not per conversation** (CL-D4). The proxy has no
  conversation id. A new question closes every older one, so the app and Home's embed, which share
  the proxy, close each other's. The reply then gets "That question is no longer open — ask me
  again".
- **`MiaFrames` lives in `:mia-service`, not beside the lowering** (CL-D3). The planner reads it
  for the owed params and the proxy for the lowering, and the planner cannot see the proxy.
- **Choices are computed by the planner**, as pure data, so they are tested without a proxy.
  Representative hours are constants (CL-Q1), and a choice in the past is never offered.
- ⚠ **The client half of CL-2 came forward.** `TenshuConversationRepository` routes the next send
  to `replyToMia` while a question is open. Without that, a user answering "What time tomorrow?"
  would have sent "9" to `askMia`, which would plan "9" from nothing. CL-2 (§25.10) added the cell
  and the test.
- ⚠ `AMBIGUOUS` is not produced yet: devices and routines are CL-3, and a bare hour is CL-4.
- ⚠ The Mia manifest still declares only `askMia` (it never listed `confirmMiaAction`). It is not
  enforced (`core-semantic-permissions.md` §3.1), and SP-D2's templates replace it.

**Verified:**
- `ClarifyTurnTest` (11) and `AskMiaClarifyTest` (11) cover asking, a typed reply, a chip reply,
  "nine", the part of day the question already knew, a past start, title then start, a
  never-past choice, a reply that is a new question, single use, one open question, the
  preconditions before asking, and a grant revoked before the reply.
- Five guards are mutation-checked: single use, one open question, the preconditions, the
  past-start check and the opening verb.
- The question set promotes its ask cases and gains "add tomorrow at 1pm": English 57/69, German 5/20.

### 25.10 As built — CL-2, the chat half (2026-11-18)

Mia's question is a cell with a chip per choice and an **"Other…"** chip, which focuses the
composer. While the question is open, the composer's placeholder reads *"Your answer…"*.

- `MessageBody.Clarification` (question, choices, token, `open`) and `MessageBody.Choice` (label,
  reply), in `:mia-shared-logic`. `ChatScreen`'s `ClarificationCell` renders them with
  `SuggestionChip`s, and the strings are in English and German.
- **A tap shows the chip's label as the user's message, and sends its canonical reply**
  (`ConversationRepository.answer(token, label, reply)`).
- ⚠⚠ **A chip answers only its own question.** The first version used whatever question was open,
  so a chip scrolled back to on an older question would have answered the newer one. The token now
  travels with the tap, and a token that is no longer the open question sends nothing
  (`aStaleChipCannotAnswerANewerQuestion`).
- An answered or superseded question renders its chips disabled (CL-Q3, the "latest only" lean).
  History renders every question disabled (`MessageRow(interactive = false)`): a past chip has no
  question left to answer.

**Verified:** `MiaClarifySystemTest` (4) drives the real `TenshuConversationRepository` over a real
proxy in `:system-test-utils`. It covers:
- a typed answer reaching `replyToMia`, then the card, then a real calendar row after the tap;
- a chip showing its label and sending its reply;
- a stale chip sending nothing;
- a new question asked instead of an answer being answered as one.

Two guards are mutation-checked: the routing (sending every message to `askMia` fails both answer
tests) and the chip token.

⚠ **Not verified:** the cell itself on a screen (layout, the focus jump), and a click-through on a
device. §14's lesson stands: the last click-through found six defects no test saw. iOS and the web
are WITHHELD and never receive a clarification, so they render none.

### 25.11 As built — CL-3, *which one?* (2026-11-18)

The two dead ends §25.1 named are closed. Two devices or two routines matching a name answer
*"Which “lamp” did you mean?"* / *"Which routine did you mean?"* with one chip per candidate.

- **Asked proxy-side**, because only the read knows the candidates. It is an `AMBIGUOUS`
  `QueryPlan.Clarify` on the op's entity param (`issueDeviceCommand/targetDeviceId`,
  `runRoutineNow/routineId`).
  - A choice's reply is `ref:<id>`.
  - A device keeps the on/off the user said in `heard`, so the pick does not re-read the
    utterance.
  - Two devices with one name carry their room ("Lamp (Bedroom)").
- **Read against the candidates only** (`QueryPlanner.answerCandidate`, pure). A reply must be a
  candidate and nothing else, the same rule as for a time:
  - a chip;
  - a name;
  - a part only one candidate has ("strip", "the bedroom one");
  - an ordinal ("the second one", "last").

  ⚠ A part that fits several asks again with just those ("kitchen"), never a guess. ⚠⚠ A device
  that exists in the realm but was not offered is no answer: the reply is planned as a new
  question.
- **The pick is checked again** (`AskMiaImplementation.confirmCandidate`): the grant is read
  again, and a routine is re-read by id, so one deleted or suspended since the question is
  refused. The result is the ordinary card. A pick never acts, and MQ-D7's tap still does.

**Verified:**
- `AskMiaWhichOneTest` (8) covers a chip through to the command row, a name and an ordinal, a
  narrowing reply, a realm device that was not offered, colliding names, routines, and a
  suspension and a revoked grant between the question and the pick.
- `CandidateReplyTest` (4) covers the matcher.
- Three guards are mutation-checked: narrow-not-guess, the grant at the pick, and the state at
  the pick.
- ⚠ Two devices with one name **and** one room still label identically. The room is the only
  disambiguator the row carries.

### 25.12 As built — CL-4, the other half of the day on the card (2026-11-18)

"add dinner tomorrow at 8" still plans 08:00 by the convention, and its card now offers **"20:00
instead?"** as one tap (CL-D6). That completes the clarify turn's phasing.

- **Grammar:** `EventTime.alternative` is the other half of the day for a **bare** hour: a 1–11,
  digit or word, with no am/pm, no bound part of day and no clock form.
  - ⚠ "at 12" offers nothing, because it is noon far more often than midnight.
  - A typed reply is just as bare ("8" answering *"What time tomorrow?"*), unless the question
    already knew the part of day.
- **Planner:** `CreateEvent.alternativeStart` carries it. ⚠ It is dropped when it has passed: at
  noon, "lunch today at 1" offers no 01:00.
- **Proxy:** the card ships it in `MiaAction.alternatives`, the field CL-1 put on the wire empty.
  The card's token also holds a clarification for the start, so the tap is an ordinary
  `replyToMia`, which mints a new card from the canonical reply. ⚠⚠ The two halves spend each
  other:
  - `replyToMia` takes the card's pending action, so the 08:00 card cannot be confirmed beside the
    20:00 one;
  - `confirmMiaAction` takes the card's clarification, so after the row exists the alternative
    writes nothing.

  ⚠⚠ The card's clarification is held **beside** the open question (`putAlternative`), not in
  its slot. Otherwise a second card, or a question asked in between, would silently disable the
  first card's alternative while the card itself stayed confirmable (Codex review).
- **Client:**
  - `MessageBody.Confirmation` gains `alternatives` and `replaced`;
  - the card shows the chip;
  - a tap marks the card *Changed* and replies against its token (`ConversationRepository.alternative`).

**Verified:**
- Planner tests cover a bare hour (digit and word), seven settled forms that offer nothing, a past
  alternative, and a bare versus a settled reply.
- `AskMiaClarifyTest` covers the replacement, both directions of the spent token, and a settled
  time.
- `MiaClarifySystemTest` covers the round trip through the real chat.
- Five guards are mutation-checked: both token directions, "bare only", "never past", and the
  client routing.
- The question set promotes "add dinner with anna tomorrow at 8". The four other bare-hour
  commands now state their alternative. English 58/69.
- ⚠ The alternative is offered for every bare hour, including ones nobody means at night ("a call
  at 3" offers 03:00). That is the cost CL-D6 accepted against a meal-word table: a chip nobody
  taps costs nothing, and a wrong guess with no way back would cost a wrong row.

### 25.13 Measured — the first phone pass (2026-11-19)

The clarify turn on a real phone for the first time: a OnePlus (Android), every app from master
`45cac02`, Control's planner over the production realm. Driven with `adb input`, nothing confirmed.

**Works as designed:**
- "add dentist tomorrow" asks *What time tomorrow?* with 09:00 / 14:00 / 19:00 / Other…, and a typed
  "10" answers it: a card for tomorrow 10:00–11:00 in Personal, offering 22:00 instead.
- "add dinner with Anna tomorrow at 8" proposes 08:00 with *20:00 instead?* (CL-D6's accepted cost:
  a meal word does not pick the half).
- The keyboard's Send key sends; the placeholder switches to *Your answer…* while a question is open.
- "add haircut on Friday" on a Thursday asks *What time tomorrow?*, which is right but reads oddly
  next to the user's "Friday".

**Defects, all fixed in the same change:**
1. ⚠⚠ **The composer floated a nav bar's height above the keyboard.** `AdaptiveNavScaffold` padded
   its content by the docked bar but consumed that inset only under the floating pill, so the chat's
   `imePadding()` added the keyboard's full height on top of the bar's. The scaffold now consumes
   `innerPadding` under every chrome, which also corrects Control's unavailable wall
   (`safeDrawing`). ⚠ Any screen inside the scaffold that applies an inset itself now gets it net of
   the bar.
2. ⚠⚠ **Live chips looked inert.** `SuggestionChip`'s enabled border is `outlineVariant`, invisible
   on the cell's `surfaceVariant`, while its disabled border is visible: the tappable chips read as
   plain text and only the spent ones had an outline. Both cells now draw the enabled border in
   `outline`.
3. **"Other…" left the keyboard down.** The composer keeps focus after a send, so `requestFocus()`
   was a no-op and the user tapped twice. It now also shows the keyboard.
4. **The alternative sat below Confirm.** The maintainer's call: the card asks about the time first
   and ends on the action that commits (`theAlternativeSitsAboveConfirm`).
5. ⚠⚠ **The event title lost the user's case**: "dinner with Anna" became "dinner with anna",
   because the title was assembled from the lowercased tokens. Words are still *matched*
   lowercased, but the title is written from the user's own tokens at the same positions
   (`aTitleKeepsTheUsersCase`, mutation-checked).

6. ⚠⚠ **After the keyboard was hidden and reopened, the composer floated half a screen above it**,
   and the thread slid under the status bar. Mia's activity declared no `windowSoftInputMode`, so
   Android chose per focus event and *panned* the edge-to-edge window on top of `imePadding()`.
   ⚠ It reproduced on master too (so not defect 1's fix), and only on a reopen: the first open after
   launch was right, which is how a one-shot check misses it. Mia now declares `adjustResize`.
7. ⚠⚠ **A tap that wrote nothing said "Done".** Control restarted between a card and its tap; the
   proxy no longer held the action and said *"That's no longer waiting to be confirmed"*, while the
   card read Done. `confirmMiaAction` answered `answered` for every outcome, so the client could not
   tell. It now answers `noMatch` when nothing was written, and the card reads *Not done*
   (`aTapThatWritesNothingIsNotDone`, mutation-checked). ⚠⚠ **No answer at all is a third
   outcome, *Unknown***: a transport failure can come after the write (a proxy dying mid-call), so
   reading it as *Not done* would invite repeating an action that ran (Codex review;
   `eachSpentCardSaysWhatHappened`). ⚠ The test that pinned the old verdict
   for a spent token was pinning the defect.
8. **"never mind" to an open question searched file names for "never mind".** A whole-reply
   dismissal now closes the question: *"OK, I've left it."* (`neverMindClosesTheQuestion`).
   ⚠ The whole reply only: "no, at 9" still answers, and "cancel my dentist" is a request.
9. **Politeness became title**: a stored event read "please a dentist appointment". "please",
   "can", "could", "would", "you" join the front-only title scaffolding.
10. **"what devices do I have" searched for a device called "devices".** The generic noun is
    dropped from device text; a command with no name left ("turn on the device") asks which.

**Not covered by this pass:** CL-3 and dimming (this realm has no Home devices and no routines),
and confirming any card (nothing was written to the calendar). "was I busy last week" read last
week and found nothing, which this realm may well be. The iPhone has not had a pass. ✅ CL-3, dimming and a confirmed device card
are covered by §25.14.

### 25.14 Measured — which one, dimming and routines on an emulator (2026-11-19)

The half §25.13 could not reach, on an Android emulator with a throwaway realm. A local relay and
commerce stack (`scripts/local-commerce-stack.sh`), Control built against it
(`-Ptenshu.relayUrl=http://10.0.2.2:8080 -Ptenshu.commerceUrl=http://10.0.2.2:8081`), and a desktop
`tenshu-hub --simulated-devices` paired by its typed label (`android_shots.py`'s `pair_hub`).
Seeded with the simulated light named "Desk bulb", a second bulb joined through Home's pairing
window ("Simulated bulb 1"), a sensor ("Bedroom climate") and two automations made in Home ("Lights
out", "Evening lights"). Cards were confirmed: the realm held nothing of anyone's.

**Works, end to end through the hub:**
- *"turn on the bulb"* asks *"Which "bulb" did you mean?"* with both bulbs as chips. A typed
  "desk" or "the second one" picks; the card's tap turns the bulb on.
- *"dim the bulb to 30 percent"* asks which, a chip picks, and after the tap Home reads the
  bulb *On · 30%*, reported back by the hub.
- *"run the lights routine"* asks *"Which routine did you mean?"*, and after "Lights out" is
  confirmed Home reads Desk bulb *Off*: the automation ran its action.
- *"dim the climate to 30 percent"* → *""climate" can't be dimmed."*; *"brighten the desk bulb"* →
  *"How bright should it be?"*; *"turn on the kitchen light"* → no such device; *"turn off the
  device"* → name the device; a real question in place of an answer (*"what devices do I have"*)
  is answered as one.

**Defects, both fixed and re-checked on the emulator:**
1. ⚠⚠ **A device named outside the noun list was no device.** *"turn on the bulb"* searched file
   names for "bulb": `DEVICE_WORDS` (light, lamp, plug, …) is closed, and a device's name is the
   user's. A command's **shape** now names a device whatever it is called: "turn"/"switch"
   opening the request with exactly one of on/off, "dim"/"brighten", or "set" with a level heard
   (`QueryPlanner.commandsADevice`; `aCommandNamesItsDeviceWithoutADeviceNoun`, mutation-checked).
   ⚠ "put" stays out ("put on some music"), and a "set" without a level is not a device ("set a
   reminder").
2. ⚠⚠ **A missed answer was answered as something else.** "kitchen" to *"Which "bulb" did you
   mean?"* became a file search for "kitchen". §25.11's rule, *a reply that is no candidate is
   planned as a new question*, is now narrowed: only when it **reads** as one. A reply the grammar
   could only answer with the catch-all or a no-match (the plans a model may second-guess, §16.3)
   asks the same question again with a fresh token: *"None of these is "kitchen". Which "bulb" did
   you mean?"*, or for a time *"I didn't catch a time in "banana". What time tomorrow?"*
   (`ReplyToMiaImplementation.answerOrAskAgain`; `aReplyThatIsNoCandidateAsksAgain_orIsANewQuestion`,
   `aMissedTimeIsAskedAgain`, both mutation-checked). ⚠ The deterministic plan decides, without the
   classifier: an open question is the one place a model's guess at a fragment would replace a
   question the user can still answer. ⚠⚠ It decides **with every source granted**: a question
   about a source that is switched off plans as a `NoMatch`, yet it is a recognised question, and
   it gets the grant's own refusal, not the open question again
   (`aQuestionAboutARevokedSourceIsNoMissedAnswer`, Codex review).

**Not covered:** the time re-ask on a device (this realm had no default calendar; the unit test
carries it), the iPhone, and anything with rooms (every seeded device was *Unassigned*, so two
devices with one name were not exercised). ⚠ The emulator is shared between sessions: another
session's `android-smoke.sh` reinstalled its own Control over this pass mid-way, and the answers
silently reverted to the unfixed planner. The pass was redone on a second AVD (`-port 5556`);
check the installed APK's hash before trusting a device answer.

### 25.15 As built — a run verb names a routine (2026-11-20)

§25.14's first defect, one source over. `ROUTINE_WORDS` is closed (routine, automation) and a
routine's name is the user's, so *"run evening lights"* carried no routine noun. Its "lights" made
it a device command, which could only answer *"on or off?"*. §25.14 saw *"run lights"* do exactly
that on the emulator.

- ⚠⚠ **A run verb opening the request (after the polite lead-ins) names a routine**: run, start,
  trigger, execute, fire, activate (`QueryPlanner.commandsARoutine`). The rest is the name, and the
  existing `RunRoutine` resolution answers it: one match is a card, several ask which, none is
  *"I couldn't find a routine called …"*.
- ⚠ **Device nouns do not veto it**, since routine names are full of them (*"trigger the kitchen
  light"* is a routine). Any other source's noun does: *"start a workout"* stays a workout read and
  *"run the photo backup"* is no routine.
- ⚠ **Something must be left to name**: *"run yesterday"* is a question about running. And only an
  *opening* verb commands: *"how far did I run last week"* is a question.
- ⚠ **The lead-ins are no part of the name**, for a routine or a device: *"hey mia run evening
  lights"* names "evening lights", and *"hey mia turn on the bulb"* names "bulb"
  (`QueryPlanner.commandWords`; Codex review). Device commands had carried "hey mia" into the
  name since §25.14.
- ⚠⚠ **The verb must stand outside a quoted phrase.** The routine arm runs ahead of the quoted
  one, so `"Trigger Warning"` would otherwise have run a routine instead of finding the file of
  that name (Codex review). `run "evening lights"` still runs.
- ⚠ On a runtime that withholds actions (iPhone, the web), the same utterance is now refused as an
  action (*"I can't run routines from this device yet"*), not answered as a device read.

**Verified:** `aRunVerbNamesARoutineWithoutARoutineNoun` (mutation-checked), `aCommandsLeadInIsNoPartOfTheDevicesName` and three new
`QuestionSet` rows (*"turn on the bulb"*, *"run evening lights"*, *"please start lights out"*).
**Not covered:** a device pass. The change is planner-only, and the routine resolution it feeds is
the one §25.14 ran on the emulator.

## 26. Measured — the first questions on a real iPhone (2026-11-26)

§19.4's owed pass, on the maintainer's iPhone 17e with the **installed 1.0.1 build** (developer-signed,
every app container created 2026-11-09), against the real realm. The maintainer typed; screenshots
(`devicectl device capture screenshot`) and Mia's console were read here. Actions are withheld on
iOS (§19.2), so nothing could be written.

**Works:** the set-up gate passed and onboarding rendered; *"what's on my calendar tomorrow"*,
*"was I busy last week"* and *"photos from last summer"* answered with real rows; *"where was I
last friday"* planned as a moment read over the right day.

### 26.1 ⚠⚠ A fenced device answered "nothing matched"

Every *"where was I …"* read came back empty, October included, while the same question on the
maintainer's Android phone answered. The iPhone's Timeline app was empty too, so Mia was faithful
to its store; the store was what was wrong. Two causes, one of them Mia's to surface:

- ⚠⚠ **The pull fence.** Mia's console at launch: *schema pull fence ENGAGED … behind a realm epoch
  for tenshu/inference/service*. The realm's other devices run builds with `InferenceService` v2 and
  v3 (2026-11-19/20), so since then this 1.0.1 device has pulled nothing (`core-schema-evolution.md`
  §7.3). Its reads still run, so nothing below the chat could tell an empty store from an empty
  answer, and "nothing matched" asserted an absence the device never had the chance to check.
- **Moments never reached the iPhone at all.** October predates the fence, and Drive rows from the
  same realm did arrive. A joiner's catch-up snapshot carries only recent days of `MOMENTS`
  (`MomentSliceSnapshotProducer`); everything older must come by log replay, and on this device it
  did not. Not Mia's defect, and not diagnosed here. ⚠ The `ClassCastException` once named as the
  suspect was fixed on 2026-08-06 (`ios-drive-parity.md` §29.3); what is ruled out since, and the
  device check still owed, is `sync-device-catch-up.md` §13.

**Fixed:** `TenshuConversationRepository` reads the proxy's `SchemaFenceStatus` row
(`SyncService.schemaFence()`) on every `answered` turn. Fenced, an empty answer reads *"… Nothing
matched here, but this device has stopped receiving changes until it's updated, so it may not have
it yet."*, and a citation list keeps its rows under a caption adding *"newer items may be missing"*.

- ⚠⚠ **Unknown is not fenced.** No row yet, a failed read or a slow one (2 s) answers as before:
  the note is itself a claim about the store, and making it without the verdict is the unchecked
  assertion it exists to stop.
- ⚠⚠ **On iOS route 1 Mia reads its own verdict, not the row.** Every app's runtime writes the one
  singleton `SchemaFenceStatus` row into the shared replica, judged against its own versions, so
  the row is whichever sibling wrote last: an updated Control clears it while an older Mia is still
  behind, and the reverse. `MiaLocalRuntime` passes this process's `SyncHealthHolder` verdict
  instead. The same skew in the Fit, Maps, Contacts and Timeline banners is fixed by
  `core-schema-skew-surface.md` §8.9, and Mia now reads through the same `Base.ownSchemaFence()`.
- ⚠ **No app is named.** Who to update depends on who hosts the runtime (Control on Android and
  desktop, the apps themselves on iOS route 1); `UnreachableReason.Fenced` says the same when the
  host is unknown, and Mia does not read the host here.
- ⚠ Only `answered` carries it. A refusal already says what it could not do, and a clarification or
  card is not a claim about what exists.
- ⚠ The shell banner stays unwired: `MiaClientModule` still passes no `schemaFence` to
  `miaControlReachability`, so Android and desktop Mia show no fence banner either. The answer is
  where the false claim was made, and it is the one surface iOS has.
- ⚠ The web conversation is re-implemented (§20.2) and does not read the fence.

**Verified:** `MiaFencedAnswerSystemTest` publishes the `SchemaFenceStatus` row as `SchemaPullFence`
does and asks through the production read over a real client and proxy: an empty answer carries the
note, a calendar answer keeps its row and gains the caption, and an unfenced device says *". Nothing
matched."* and nothing more (mutation-checked both ways). ⚠ The row is written directly: a lone
host's scheduler returns before the fence, and the producer is pinned by `SchemaPullFenceTest`.
`MiaLocalRuntimeTest` pins the iOS read: its holder says fenced and no row exists, so only the
runtime's own verdict can produce the note.

### 26.2 Smaller findings

- **The suffix and Mia's copy lost their em dashes** (onboarding, greeting, settings, the
  set-up walls; Compose, SwiftUI and web English). *"X — nothing matched."* is now *"X. Nothing
  matched."* ⚠ Web's fr and de keep their dash forms, which their typography expects.
  The iOS screenshot guard matches it case-insensitively. ⚠ The shared iOS *"Can't reach Tenshu
  Control — …"* banner (`ios-onboarding`) is every app's and is left for a suite pass.
- **`TimeGrammar.weekdayOf`'s comment claimed "last Saturday" meant the one before the most recent.**
  The code never did, and should not: on a Wednesday, "last Friday" is five days ago, as
  `AgendaTimeGrammar` reads it. Comment corrected; behaviour unchanged.
- ⚠ **Photo citations draw a file icon and no thumbnail** on iOS (`ChatView.swift`'s citations
  cell is still §19.1's inert one). Not fixed here.

**Not covered:** the action-withheld sentences, the edge set (*"my runs last week"*, off-topic,
*"never mind"*) and freshness after adding a photo in Drive. The phone's console link dropped mid-pass;
these want the device moved past the fence first, since a fenced store cannot show freshness at all.

## 27. As built — a cited photo shows its thumbnail (2026-11-27)

The iPhone pass (§26.2) saw photo answers drawn as file icons. Android and desktop drew them the
same way: no Mia cell had ever drawn a photo. A thumbnail is **content bytes**, which MQ-D10's
table keeps out of every chain, and Mia's client calls only Mia's ops (MQ-D2). So this needed a
decision before code, and the maintainer chose (2026-11-27) a scoped op over the client reading
the file service directly:

- **Rejected: Mia's client reads `File.Preview` itself** (Timeline's pattern). Smallest change,
  but Mia's manifest would grow file-service ops, and nothing would tie a preview to a row Mia
  showed: the client could draw any file. That is the shape semantic permissions will have to forbid.
- **Built: `previewMiaHit(typeId, key, width, height) → TByteArray`**, served proxy-side.

**What the op answers** (empty bytes otherwise, and the row keeps its glyph):

1. the target is a `File`, the only type with a thumbnail;
2. ⚠⚠ **an answer cited that path.** Every answer is built in one place
   (`AskMiaImplementation.answer`), which records its `File` hits in `MiaActionRegistry`. The record
   is bounded by count (`MAX_CITED_PATHS` = 500), not time, so a conversation scrolled back an hour
   later still draws, and it is in memory, so a proxy restart costs a glyph;
3. ⚠⚠ **the `FILES` grant is on now.** Switching Files off stops thumbnails already on screen from
   loading, the same moment it stops new answers;
4. a thumbnail exists or can be pulled: Drive's two reads, `File.Preview` (with `eager`, since
   it is deferred), and on a miss a projection of `File.Thumbnail` to pull the on-demand LIST rung,
   then the preview again (`QueryPlanLowering.lowerFilePreview` / `lowerThumbnailPull`).

- ⚠⚠ **The size is the op's, never the caller's: clamped to the LIST rung (100 px).** Above it,
  `GetPreview` decodes the **original** on a device holding the bytes and returns it at up to its
  own size, or renders a cited PDF's page. Uncapped, `previewMiaHit(cited, 100000, 100000)` returned
  the photo itself (the review's mutant drew the full 640×480). At or below it the resolver serves
  the stored thumbnail without reading the file, which also keeps a row cheap.
- ⚠ **A point read, never a folder scan.** Each level is a `search` by key, as in Drive's
  `readPreview`; a `filter` there materialised every child, a full scan of a 10k-photo folder per row.
- ⚠ **The cited record is locked** (`SynchronizedObject`): every answer cites while a burst of
  previews (one per visible row) reads, and the Mia app and Home's embedded chat share one proxy.
- ⚠ **The record is per proxy, not per caller.** Any client of a Control can draw what any Mia
  conversation on it cited, or cite something by asking. Today that adds nothing (the manifest is
  not enforced, and `GetPreview` is a file-service op any app can call); once semantic permissions
  land, granting `previewMiaHit` means thumbnails of anything a Mia question can cite, which the
  clamp keeps at thumbnail size.

⚠ A refusal and a missing thumbnail are deliberately the same answer: the row is cited either way,
and there is nothing for the user to act on.

**Wire:** `MiaService` v2 → v3 with an empty migration step (Mia stores no rows; the bump is for
the wire). Mia's manifest declares `previewMiaHit` beside `askMia`. ⚠⚠ The web runtime excludes it
(`MiaPlugin.EXCLUDED_OPS`): it projects `File.Preview`, which a tab must never do
(`drive-web-parity.md` §1.2i), so web Mia keeps glyphs until it reads `File.Thumbnail` instead.

**Drawn:** `ConversationRepository.preview(hit, sizePx)` (default `null`, so the mock and the
not-connected repository draw glyphs) → Compose `CitationLeading` and SwiftUI `CitationLeading`
(through `MiaSurface.citationThumbnail`). Each row asks as it composes, keyed on its target, so a
long answer costs the rows on screen and a reused row never shows the previous row's photo. Home's
embedded "Ask Mia" shares `ChatScreen` and gets it too. 40 pt tiles from a 100 px request.

**Verified:** `MiaHitPreviewSystemTest` over a real client, wire and decodable PNG, two folders deep:
a cited photo decodes as a list-sized image, and a 4000 px ask comes back at most 100 px; a never-cited photo with a real thumbnail, a non-`File` type, and
the cited photo after `FILES` is switched off all come back empty. ⚠ Each refusal is asserted
against a file that just drew, so none passes because no preview could exist. Mutation-checked
four ways: no clamp, no cited check, no grant check, and no citing in `answer` each fail. iOS: the Swift
app compiles; not yet seen on a device (the iPhone still runs 1.0.1, §26).

## 28. Measured — the iPhone on master, and a simulator pass (2026-11-28)

**The iPhone.** All ten apps were built from master (`0bb11fe39`) as signed device builds and
installed back to back, Control first, in 24 s, so no app ran a different schema from its
siblings for long. The store migrated in place; Control's and Mia's consoles show them admitted
with **no `schema pull fence ENGAGED` line**, so the §26.1 fence has cleared and the phone pulls
again.

- ⚠⚠ **Control crashed once, on the first launch after the upgrade.** The migration's graph
  rebuild (`[replica-host] rebuilding the graph (JOB_FINISHED)`) raced the landing screen's
  `ControlSurface.landingStateKey → getUnlockStatus`, which ran against the graph being torn down:
  `TContext.dataFactory()` returned null, the `NullPointerException` went uncaught, and the app
  aborted. Every later launch was clean. Not Mia's: raised as its own task.
- Whether Timeline's moments now arrive (§26.1's other cause) is the separate sync task.

**The pass**, on a simulator, because the rest of §19.4 needs no real realm: a throwaway realm
(`store-screenshots.sh drive --offline --keep-sims`, Control's genesis plus Drive's seed fixture),
master builds, and Mia driven by the simulator tools. ⚠ The `mia` shots set refuses `--offline`
and its online walk reads codes from a Mailpit mailbox, which the local stack does not run; Mia
only reads the device's store, so the offline Drive realm serves it.

Works:
- **Thumbnails (§27):** "photos from last summer" drew the ten seeded July photos as thumbnails.
- **Withheld actions (§19.2):** the desk lamp, the dentist and "run evening lights" each refused,
  with no card.
- **Freshness:** a photo added in Drive a minute earlier came back for "photos from today", drawn.
- The client copy without em dashes (§26.2) and "… Nothing matched."

**Defects, fixed here:**

1. ⚠⚠ **iOS's smart punctuation defeated the planner.** The keyboard types `what’s` (U+2019); the
   word rules spell `'`, and the quote trimming touched only the ends of a word. "what’s the
   weather" missed §22's openers and searched file names for "what’s weather"; "what’s on" missed
   the calendar cue. ⚠⚠ **The rule words learn the curly form; the user's words are never
   rewritten** (`withCurlyApostrophes()` on every rule set holding an apostrophe, and
   `isDismissal` compares a straightened copy). The first fix straightened the utterance, and the
   review caught what that cost: every search needle and title is built from those words, so
   "turn off Anna’s lamp" stopped finding the lamp iOS stores with `’`, and "Anna’s birthday" was
   saved as "Anna's". Pinned both ways, `aCurlyApostrophePlansAsTheStraightOne` and
   `aCurlyApostropheInANameOrTitleIsKeptAsTyped`, each mutation-checked.
2. ⚠⚠ **A bare "never mind" searched file names for it.** §25.13 handled it only as a reply to an
   open question. With nothing open the planner now answers *"OK."* through `QueryPlan.Dismissed`,
   ⚠ its own plan rather than a `NoMatch`, which a model may overrule (§16.3), for
   `ActionWithheld`'s reason. The whole utterance only: "find the cancel form" is still a search
   (`aDismissalWithNothingOpenIsAnswered_neverSearched`, mutation-checked).
3. **Mia's own sentences still carried em dashes.** §26.2 swept the client copy and missed the
   planner's and proxy's: the withheld refusals, the grant refusals, the clarify and confirm
   sentences, about twenty in all. Each now takes the punctuation its sentence needs.

**Seen, not Mia's:** the shared sync strip on the offline realm read *"isn't connected to your
account any more"*, for a realm that never had one. Drive first showed *"Not syncing. This device
has no storage plan"*, then flipped to the same strip.

## 29. As built — the fence strip on Android and desktop (2026-11-29)

§26 made a fenced device say so **inside an answer**. Every sibling app also says it up front, in
the shell's sync strip, and Mia did not: its engine was built without `schemaFence`/`proxyHost`
("a DI line away … a separate decision"), and its shell passed the strip no Control verdict at all,
because Mia shows Control trouble as walls.

- `MiaClientModule` binds the fence row and the host identity onto `MutableSchemaSkewSource`, as
  Fit and the others do, and hands both to `miaControlReachability`.
- ⚠ The shell passes the strip **only `Fenced`**. `NotSetUp`/`NotInstalled` stay walls, and a
  transport outage stays silent (a strip that flickers on a three-second blip is worse than none). A
  fenced device answers every read, so it can never be a wall.
- ⚠⚠ The strip names the binary by host (`UpdateTarget`): **Control** on Android and desktop, never
  "update Mia", which would leave the user stuck after doing it; `null` names nothing. Copy in the
  catalogue, English and German.
- The strip takes the siblings' update icon and their **Update** button
  (`rememberControlBannerAction`), which opens this copy's download page where there is one (a
  direct Android install, desktop). The first cut drew the outage cloud with no button (review).
- ⚠ Still silent: a reachable-branch `Skew(BOTH)` (the "unreadable" verdict) reaches neither a wall
  nor this strip, since only `Fenced` is passed. Not new here; the siblings show it in their strip.
- ⚠ iOS route 1 does not use this module; its runtime reads its own verdict
  (`core-schema-skew-surface.md` §8.9) and Mia on iOS has no strip yet.

**Verified:** `FencedBannerTest` (the four sentences; any other reason draws nothing). The engine's
fence-plus-host → `Fenced` is `app-reachability`'s `UnreachableReasonTest`. ⚠ Not seen on a device:
a fence needs a peer on a newer schema, which an emulator alone cannot produce.

## 30a. Pointer — "how much did I pay for X": `SumPaid` (2026-12-02)

A thirteenth read, built on §30. It searches documents like `FindFilesContaining`, then reads the
`AmountMention`s on the found documents' lines and adds them up per currency, citing each line. The
as-built record lives with the rest of the track, `core-chain-aggregates.md` §4.4.
- ⚠ A time span is refused; no mention carries a date.
- ⚠ The sum is Mia's, over the rows it cites, under two fixed policies (`CONTENT_HASH_POLICY` and
  `MENTIONS_POLICY`), never a planned chain.

## 30. As built — inside documents: `FindFilesContaining` (2026-12-01)

The twelfth read, and the Mia half of `drive-content-search.md` (CS-D9): *"find the document that
mentions the marmalade order"*, *"which file says invoice 2024-113"*. The as-built record — grammar,
grant, lowering, refusals, tests — is that doc's **§16**; this section is the summary Mia's own
readers need.

- **Plan** `QueryPlan.FindFilesContaining(text, limit)` → the CS-1 `filesContaining` op, exactly as
  `FindPhotosLike` → `photosLike`, then the P0g live-file check (§18). A hit is cited as its `File`,
  with the passage as its subline and no score.
- **Grant** `MiaSource.DOCUMENT_TEXT` (`mia.grant.documentText`), **default granted** — the
  `VISUAL_SEARCH` precedent: nothing is searchable until Control's own "Search inside documents"
  switch is on, and that one is off by default. It is the **third** source over `InferenceService`,
  so `policyFor` binds `filesContaining` to it; the service check alone cannot tell it apart.
- **Intent** `MiaIntent.FIND_FILES_CONTAINING` joins §16's menu. ⚠⚠ The slot is still the grammar's:
  a model choosing it for a sentence with no contents verb gets `null`, and the grammar's plan stands.
- ⚠⚠ **Grammar: a file noun, then a contents verb** (`mention`/`say`/`contain`/`quote` and their
  forms). Without the verb, leftover text beside a file noun stays a **name** search (§22's
  convention) — "search my documents for marmalade" and "the documents about the move" did not
  change meaning. The arm sits ahead of the write arms unless the sentence *opens* with a write verb,
  because "which document mentions the schedule" otherwise created an event.
- ⚠⚠ **Every refusal is a sentence, never an empty `ANSWERED` (§14.1).** `noConsent` names Control's
  switch, not Mia's grant (the §14.2 mistake); `notIndexed`, `indexOutOfStep`, `noIndex` and
  `queryTooShort` each have their own line; an unknown reason gets the generic one. iOS has no index
  (`noIndex`); the web maps no inference op, so it gets the generic line.
- No format change: `MiaService` stays at its version (the plan is plain Kotlin, the grant a new
  preference id over the existing row, the hit an existing `MiaHit`).

