# Timeline Home load — measured, and a windowed feed with deferred stop names

**Status:** done (H0–H7, 2026-12-14 to 2026-12-16); nothing owed. The track's history follows §1.

**In short.** On a 15-day history, Home's first days took **57 s** from a cold start; they now take
**~2.1 s** on the same phone (release builds).
- **What fixed it:** traces emit first, and enrichment never blocks the first frame (H0, §5).
  Transit stop names became a deferred property (H2, §6), and Home reads a 7-day window (H3,
  §7) by each moment's derived end (H7, §8.3).
- **What is left is Control starting up, not Timeline.** Of the ~2.1 s, about 1.2 s passes before
  Control answers anything: process start, then Keystore reads on its main thread (§8.2).
- **Measured, no gain, not built:** binding Control earlier (H5), holding back whole-history reads
  (H6), and moving the device-key read off Control's start-up path (§8.2).
- ⚠⚠ **The floor is StrongBox.** Each secret Control reads at start costs ~0.3 s in the secure
  element, and the device signing key is needed before any app's first call. Going lower means
  a TEE key, which is a threat-model decision (§8.2 option 3), not a performance one.

Timeline's Home tab took **57 s** to show anything on a cold start, on a history of only 15 days.
This doc records what the time is spent on (§2), why the read machinery we already have does not
help as wired (§3), and a three-stage plan (§5–§7). §8 covers the 4.5 s before Timeline can read
at all, which is Control's own cold start and not Timeline's.

---

## 1. Setup

- Phone: OnePlus CPH2581, Android, under heavy memory pressure during the runs (~670 MB free,
  ~7 GB swap in use).
- Control 1.0.1, a debug build installed 2026-12-01. Store: 339 moments, 196 movement traces
  (45 of them transit), 28 places, 166 workouts.
- Timeline built from master `62f5be0c0` (the commit the installed Control matches) plus
  temporary `DIAG-HOME` printlns: each Home source logs when it subscribes and each time it emits,
  and the transit-stop lookups, the photo query, the workout lookups and the projection are timed.
  ⚠ A Timeline from current master is **refused** by that Control (file service client 5,
  proxy 1), and then every read comes back empty; see §9.1.
- ⚠ Both apps are debug builds. Absolute times will be lower on release builds; the *shape* (what
  waits on what) does not change.

## 2. Measurements

Cold launch of Timeline, Control not running (Android had killed it). Times from Timeline's
repository being created:

| What | When |
|---|---|
| Control process starts | +0 s |
| Timeline admitted by Control; first read subscribes | +4.5 s (§8) |
| Places (28), roles, merges | +4.8 s |
| Traces, raw (196) | +5.3 s |
| Moments (339); workouts referenced by moments (0) | +5.6 s |
| **Stop names for 45 transit trips, done** | **+56.4 s (51 s of work)** |
| Projection: reconcile 24 ms, photo query 412 ms (250 photos), day projection 22 ms | +56.9 s |
| **Home emits its first value (15 days)** | **+56.9 s** |

Per transit trip, the two `nearestTransitStop` calls plus `linesServing` took 0.2–3.5 s, run one
trip after another. Screenshots agree: blank at 30 s, 15 days at 60 s.

Earlier the same day, on the stock 1.0.1 Timeline, Home stayed blank for over 3 minutes while both
processes were idle (thread dumps showed nothing working), and Timeline's outbox writes timed out
at 30 s twice. The most likely explanation is one stop lookup that never answered: nothing bounds
it, and Home cannot emit until the traces source does. ⚠ Not proven; the instrumented run did not
reproduce the hang.

### 2.1 Smaller costs seen in the same run

- **The photo query runs inside the projection** (`readPhotos` in the `homeDays` `combine`):
  ~400 ms per projection, searching Drive's photos across the full date range of all moments, and
  re-run on every emission of any source, including the 30 s live tick.
- **Moments emitted 5 times in the first 2 s.** Every emission re-runs the whole projection.
- **Workouts wait for moments** (`workoutsFor` derives the ids from them) and are read one id at a
  time. Harmless here (0 ids); it is a serial chain on a busier history.
- **No loading state.** Home and Places draw nothing until their first value, so a slow read
  looks like an empty or broken screen.

## 3. Why the existing machinery does not help

The feed is reactive (`.flow()` everywhere, shared with `replay = 1`), but it does not stream in
any useful sense:

1. **Home waits for every source.** `homeDays()` is a `combine` of moments, places+roles,
   workouts, traces and live capture. `combine` emits nothing until every source has emitted once,
   so the slowest source sets the first frame, and a source that never answers blanks Home for
   ever. This is the third time that shape has blanked Home (unbounded workouts in July, the
   workouts scan fixed in the 11.5 s → 1.8 s pass, and this).
2. **The reads are whole tables.** Moments, places and traces are `relation.select { … }.flow()`
   with no sort and no window. Ordered-window fusion (`core-ordered-window-fusion.md`) matches the
   *shape of the chain* — `sortBy(key).take(n)`, with filters in front since F4 — not how much of
   the result the screen uses. Nothing in Home has that shape, so nothing fuses.
3. **The slow work is in Timeline, after the stream.** The stop lookups run in `tracesFlow`'s
   `.map`, over the full list Timeline received. Control cannot skip work it never sees; only work
   inside the `select` benefits from a window.
4. **A stream has no demand signal.** `.flow()` sends its whole result; which rows the
   `LazyColumn` shows never travels back to Control. The one consumption-driven mechanism is
   paging (`:core-paging`), which works in one-shot pages.
5. **The projection is whole-history by design.** `reconcile`, merge-folding and
   `TimelineProjection.days` take every moment, and `moment(id)` answers from that same projection
   so the feed and the detail screen always agree (`homeDaysReplay`). Windowing Home therefore
   means windowing the projector, not adding `.take()` to a read.

Today the history is 15 days, so (5) costs little. After a Takeout import of years of history
(`takeout-import-and-recall.md`), every read and the projection grow with history again.

## 4. Goals

- **G1** Home draws within ~1 s of Timeline being admitted, whatever the history size.
- **G2** No optional enrichment (stop names, lines, photos, workout labels) can delay or blank
  the feed. Each fills in when it arrives, and each has a time limit.
- **G3** A cold start does not repeat enrichment the device has already done.
- **G4** The work Home does is bounded by what it shows, not by the size of the history.
- Non-goal: changing what the feed shows, or how `reconcile` and the projector decide it.

## 5. Stage 0 — Timeline only, no wire change

Everything here lives in Timeline; no schema, no version bump, no Control update. It meets G1 (at
today's history size), G2 and G3.

1. **Traces emit before their names.** `tracesFlowFresh` emits the trace list at once with the
   names already known, looks up the missing ones (`resolveStops`), then emits again. A trip reads
   as a bare "Transit" until its names arrive.
2. **Bounded parallelism and a time limit.** Four legs are named at once, each under an 8 s
   timeout (`STOP_LOOKUP_PARALLELISM`, `STOP_LOOKUP_TIMEOUT_MS`). A timeout counts as an attempt in
   `StopLookup`'s retry budget, as a blank answer does, and never takes a name away.
3. **Names are saved on the device.** `TransitStopNameStore` (a file store, bound on Android)
   keeps names keyed by `traceId|consent`, so a cold start reads them instead of asking Control.
4. **Bursts.** `combine` already collapses values that arrive while a projection is running, and
   with the photo scan gone a projection costs ~50 ms, so no explicit `conflate()` was added.
5. **The photo query leaves the projection.** `feedPhotosFlow` is its own source: it starts empty,
   re-reads when the moments' time span changes or on the live-capture tick, and is joined like
   the other sources.
6. **A loading state.** Home and Places show a spinner while their read has not answered.

### 5.1 As built

- ⚠⚠ **Naming runs in the repository's own scope, never in the collector that asked.** The feed
  asks from inside `transformLatest`, which every new trace emission, resubscription or departure
  from Home cancels. A lookup cancelled there may already have sent its coordinate through the
  geocoder fallback without its attempt being counted, so the same legs went out again on every
  emission. Each key has at most one lookup running; a second asker (the feed, `nameTransitLegs`)
  waits for it. Guard: `aLookupWhoseFeedWentAwayStillCountsAndIsNotAskedAgain`.
- Each call has its own 8 s timeout, so answers that did arrive are kept, and a retry asks only for
  the parts still missing: a leg with both stops and no line never sends its stops again. A pass
  in which a call timed out (Control still starting) is repeated after 30 s while the budget lasts.
  If the opt-in changes during a lookup, its stop names are not stored; the attempt still counts.
- ⚠⚠ **A saved leg that is not fully named gets one retry per cold start, not three.** Most legs
  have no line, so `StopLookup.isResolved` is false for them; reloading them with a fresh budget
  would re-ask every one of them three times per start, through the geocoder fallback. The store
  saves blanks too and reloads an unresolved entry with `MAX_ATTEMPTS - 1` spent. One retry keeps
  the self-healing the budget exists for (§36.6a of the movement-capture doc).
- ⚠ **A ride can re-fold when names land.** `TimelineProjection.stationStopCapFor` reads the stop
  names, and it only widens, so a stop between two legs can merge into the ride on the second
  frame; nothing merged splits.
- ⚠ **A detail projects with the names the feed knows, never with a new lookup.** Names fold
  rides, so projecting with names the feed has not shown yet could merge away the row the user
  tapped. If names land between the tap and the read, a tapped leg opens the ride that now holds
  it (matched through the ride's `traceIds`).
- The feed's first frame shows no photos; they arrive with the next. `moment` answers from the
  feed's replay only once a frame carried its photos, since a detail is loaded once.
- Photos are re-read when the moments emit or on the live tick, which the feed and the photo
  refresh share.
- Guard: `GeocodingConsentEgressTest.aLookupThatNeverAnswersDoesNotHoldTheFeed`. ⚠ It measures the
  wall clock: the projection runs on `Dispatchers.Default`, where the timeout is real, so a
  virtual-clock check passed against a feed that waited for lookups.
- Desktop and iOS bind no store yet, so they keep names in memory only, as before.
- ⚠ Stage 1 (§6.2) moved the naming, the budget and the store into Control. The Timeline-side
  machinery described above no longer exists; the rules it carried moved with it.

### 5.2 Measured after (same phone, 2026-12-14)

Built on the 1 Dec base the phone's Control accepts, times from the launch command:

| Case | Before | H0 | H0 + id hashing (`core-schema-id-precompute.md` step 1) |
|---|---|---|---|
| Control already running, first frame | not measured | — | 0.9–1.0 s |
| Control started cold, first frame | 56.9 s | 7.2 s (no saved names) | 6.7 s (two runs) |
| Control restarted ~2 s before launch, first frame | — | 4.2 s | 3.8–4.0 s (four runs) |
| Stop names all in | 51 s after the read | 25.8 s | 12–20 s |
| Control's main thread blocked at cold start | 3.3 s | 3.6 s | 3.4–3.5 s |

- With saved names the first frame already carries every name; the later pass only retries the
  10 legs that are not fully named, and the feed does not change.
- ⚠ The id-hashing change does not move Control's cold start measurably, as its own benchmark
  predicted: building the schema objects dominates, which §8 and that doc's steps 2–3 address.
- ⚠ One run took 17.8 s to its first frame, every second of it waiting on Control's reads with the
  phone short of memory. That is §8's territory, not the feed's.

## 6. Stage 1 — stop names as a deferred property

The cleaner long-term home for the lookup is a deferred dynamic property on the trace, resolved in
Control (`core-deferred-properties.md`). Declared like `Person.Avatar` and `File.Preview`:

```kotlin
// timeline-service (common)
val MovementTrace.Companion.TransitStops: Property.Dynamic<TransitStops> get() = transitStops

private val transitStops = dynamicProperty<MovementTrace, TransitStops>(
    id = "${MovementTrace.ID}/transitStops",
    receiver = MovementTrace.Schema,
    params = listOf(TBoolean.Schema),          // the geocoding opt-in (see 3 below)
    deferred = true,
) { params -> resolveTransitStops(allowGeocoding = params[0]) }
```

```kotlin
// Timeline
geocodingConsent.flatMapLatest { allowed ->
    client.timelineService.traces
        .select {
            fields(*TRACE_FIELDS)
            relations(MovementTrace.TransitStops(allowGeocoding = allowed))
        }
        .flow()
}
```

What it gives for free: rows go out at once with the property empty; Control resolves it in the
background through the per-stream resolution queue (four at a time), re-sends each row when
ready, and stops when Timeline unsubscribes. Stage 0's enrichment flow, `transitStopCache` and
`StopLookup` move into Control.

What it needs:

1. **New wire surface on the timeline service**: a `TransitStops` composite and a
   `ResolveTransitStops` operation. ⚠ That is a timeline-service version bump with its
   `SchemaMigration` step (House Rule 9), and Control and Timeline must update together.
2. **The transit-only gate moves into the operation.** The property's chain is materialised once
   against a synthetic receiver, so it cannot branch on the trace's mode. ⚠ The gate is the whole
   safety argument (a walk ending near a station must not be named after it), so it must exist
   in exactly one place.
3. **Consent travels as the parameter.** The opt-in is stored in Timeline
   (`AndroidPlaceGeocodingControl`, `IosPlaceGeocodingControl`); Control cannot read it. Passing
   it as the property's parameter keeps "absence is no" (a missing value refuses) and makes a
   change of mind a resubscription.
4. **One-off reads use `eager(...)`.** Deferred properties are `null` on one-shot terminals, so the
   moment and trip detail paths that read traces once must ask for the one trace eagerly.
5. ⚠ **Unverified:** that a timeline-service operation inside Control may call the map-region
   service's lookups. Both existing deferred properties call operations of their own service.

Each re-sent row re-emits the whole trace list to Timeline, so §5.4's conflation stays necessary.

### 6.1 Where the cache lives

Device-local, inside Control's map-region lookups (`nearestTransitStop`, `linesServing`), keyed
by the rounded coordinate and kept across restarts — the pattern `GetPreview` already uses with its
stored-thumbnail short-circuit and `PreviewCache`. Maps gets the same benefit. Deferral bounds
*latency*; the cache bounds *work*.

**Not** a stored property on `MovementTrace`:
- It reshapes a synced row (version bump, migration).
- The names are not facts about the trip: they depend on that device's consent, its installed
  regions and the retry rules, so two devices could write different names and the synced row would
  have to settle a conflict over derived data.
- It would make a read path write.

If names ever need to be queryable rows (Mia, search), the shape to follow is a locally maintained
table, never synced, like `WorkoutActivityRollupMaintainer`.

### 6.2 As built (H2, 2026-12-14)

Built as §6 describes, with three departures, each forced by what the code could do.

- ⚠⚠ **Control had to learn to wait for an async resolver.** Every existing deferred resolver was a
  synchronous operation, and `resolveAndPatch` used whatever the chain walk returned. The stop and
  line lookups are async (tile reads, the geocoder), so they came back as an `AsyncReference` and
  would have been patched in as one. `StreamRegistry.awaitResolution` now waits for it and walks the
  rest of the chain, as `LocalTaskExecutor.executeAsync` does. The inline path (`eager(...)`,
  one-shot reads) cannot wait, so `SelectImplementation` drops such a value and the row reads as a
  miss. `core-deferred-properties.md` §10 records the rule.
- **The cache is keyed by trace, not by coordinate, and lives in the timeline proxy, not in
  map-region (§6.1 said otherwise).** `TransitStopResolver` carries Stage 0's rules unchanged:
  `StopLookup`'s bounded budget, `traceId|consent` keys, the parts-still-missing retry, the per-call
  8 s timeout, one lookup per key at a time, and the lookup running in the resolver's own scope so
  a cancelled resolution still finishes and counts. Those rules are about a *leg*, and moving them
  to a coordinate cache would have re-derived them. The lookups themselves are map-region's own
  operations, dispatched by id (§11 Q1: yes, through the `implementationFactory` every operation is
  handed, as Mia already does), so the tile tier and the geocoder fallback did not move.
- **The saved names moved too.** `TransitStopNameStore` sits on a small backend interface; Control
  backs it with a file directory on Android and desktop. ⚠ iOS keeps names in memory only:
  `app-outbox` has no iOS file store, so each Control start asks again there.
- ⚠⚠ **The resolver is one per Control.** The factory lambda runs on every operation lookup, so a
  resolver made there would forget every answer and re-send every leg on every re-projection. The
  factory's parameter defaults to a fresh, memo-less resolver for tests and the web SDK.
- ⚠⚠ **Each deferred resolution runs in its own scope.** Over IPC a stream's first resolutions
  are scheduled inside the subscribing request, and an async resolver joins whatever evaluation
  scope is live, so the first slow lookups were cancelled when the subscribe reply went out and
  those rows kept a bare "Transit" until the next write. The in-process harness never cancels a
  request scope, so only `DeferredStreamPatchTest.anAsyncResolutionOutlivesTheRequestThatSubscribed`
  (a per-request context, cancelled mid-lookup) sees it.
- A detail (`moment`) reads the traces without the property, so opening one starts no lookup in
  Control; its names come from the ones the feed already holds.
- Android's old `filesDir/transit-stop-names` in Timeline is left behind, so the first Control
  start after the upgrade asks every leg once more.
- ⚠ **Every resolution holds one of Control's four deferred permits while it waits**, shared with
  thumbnails and every other deferred property. That is why the per-call timeout stays.
- Timeline keeps the last names Control gave it (memory only), because a re-projection, which any
  live capture write causes, briefly reads the property as `null` before the patch. One-shot reads
  (`moment`) use the same map, which keeps §5.1's "detail uses the names the feed knows" rule.
- ⚠⚠ **The patches arrive one trace at a time, walks included, so the read coalesces them.** On
  the phone the list was re-emitted ~200 times and Home re-projected ~140 times in the ~10 s after
  its first frame. The traces read drops emissions that change nothing it keeps
  (`distinctUntilChanged`), then passes at most one per 250 ms, first and last always
  (`coalesceBursts`). Guards: `namesLandingOneTraceAtATimeDoNotReprojectHomeForEachTrace`,
  `CoalesceBurstsTest`. A core fix (the registry batching its patches) would serve every deferred
  property, and is left for when a second one needs it.
- ⚠ The transit gate lives in `ResolveTransitStopsImplementation` and nowhere else. Guard:
  `GeocodingConsentEgressTest.aWalkThatEndsBesideAStationIsNeverNamedAfterIt`.
- Timeline-service v1 → v2 with an empty migration step: an operation, its return composite and
  the property, nothing stored reshaped.
- Guards, each checked by breaking the rule it pins: the await
  (`GeocodingConsentEgressTest`, five tests), the gate, the opt-in (three tests), Control's memo
  (`withTheOptInOnControlNamesTheStopsOnceForEveryReader`), the owning scope
  (`TransitStopResolverTest.aLookupWhoseAskerWentAwayStillFinishesAndCounts`).

## 7. Stage 2 — a windowed feed

G4 needs the feed itself to be windowed by days:

- **Moments**: the newest *D* days, read as a fusable window (filter on time, sort, `take`, select)
  and widened as the user scrolls (paging by day range).
- **Traces**: read by time range for the same window, or by the ids the windowed moments reference
  (the `workoutsByIds` pattern). With §6, the window also caps how many trips get stop names:

```kotlin
client.timelineService.traces
    .filter { startAt greaterThanOrEqual windowStart }
    .sortByDescending { startAt }
    .take(n)
    .select {
        fields(*TRACE_FIELDS)
        relations(MovementTrace.TransitStops(allowGeocoding = allowed))
    }
    .flow()
```

- **Photos**: the window's date range, as in §5.5.
- **The projector** runs over the window plus a margin at both edges, for moves that cross midnight
  and a visit still in progress.

⚠⚠ The constraint to design around is `moment(id)`'s agreement with the feed: it answers from the
feed's projection (`homeDaysReplay`) and falls back to its own whole-feed projection when the id is
absent. With a window, a moment outside it must still resolve to what the feed *would* show for
it. Settle that (project a window around the moment, with the same margin) before building this
stage.

⚠ Check the sort-key shape against fusion's gates first: `fit-app.md` §9.17 records that a
property-overload `sortByDescending` cannot round-trip, which is why existing callers pass a lambda.

### 7.1 The agreement rule

Every step of `TimelineProjection.days` looks only at near neighbours in the time-sorted moments:
visit fragments merge across ≤ 15 min, station stops fold between legs ≤ 1 min apart, and a
movement's endpoints come from visits ≤ 30 min away. A day shows the groups that *start* on it. So:

- **Reads cover overlap, not starts.** The rules measure from a moment's *end*, so a stay from
  Friday to Sunday is the neighbour of Sunday's first moment. A read for `[from, until)` keeps the
  moments that start before `until` and whose derived end (`Moment.EndsAt`, §8.3) falls after
  `from`, in Control's store, however early they began. (Until H7 it took starts from a 7-day
  lookback and cut any stay longer than that.)
- **The feed** reads from one day before its first shown day and drops that margin day after
  projecting. Every day it shows is then exactly what the whole history gives that day.
- **`moment(id)`** reads the moment's time by one keyed lookup and projects its own day with two
  days of margin before and one after, plus 7 days **forward** (`DETAIL_FORWARD_REACH_DAYS`): a stay that starts on
  the day can run on for days in fragments, and the row shows the whole merged stay. A row that
  projection cannot find falls back to projecting the whole history, never to "not found".

`WindowedProjectionAgreementTest` (`:timeline-projection`) pins both over 25 generated 40-day
histories with split stays, multi-day stays (30 h and 3 days), two-leg rides around station stops,
gaps, and stays and moves that cross midnight, plus a stay that began 10 days before the window
(`aStayThatBeganLongBeforeTheWindowStillReachesIt`). With no margin both checks go red. ⚠⚠ If it goes red after a projection change,
that step reaches further than a day: widen `HOME_WINDOW_MARGIN_DAYS` or make the step local again.

### 7.2 As built (H3, 2026-12-15)

- **Reads.** Moments and traces are read with `filter { timestamp.inRange(from, 2100) }` (traces
  on `startAt`) rather than `sortByDescending.take`: the window is a range of *days*, and a count
  would cut through one. ⚠⚠ `filter`, never `searchAll`: `searchAll` is a tree search that also
  runs the predicate on every member of a row's list fields. A moment's `sources` entries have no
  `timestamp`, so the read threw, folded to empty, and every moment with provenance (all real ones)
  vanished from Home. `WindowedHomeFeedTest` seeds provenance for that reason. ⚠ A filter ahead of the sort disarms ordered-window fusion, so
  Control still scans every row; what the window saves is the IPC, the projection, the photo scan
  and the stop-name lookups for traces outside it. Whether older days exist is a `take(1)` over
  `timestamp.inRange(0, windowStart)`, re-read when the window moves. ⚠ Not
  `sortBy { timestamp }.take(1)` for the oldest moment: in the repository's tests that read threw
  `IllegalStateException` against stored moments (cause not chased), and a read that throws
  retries forever and holds back every Home frame.
- **Window.** It starts at the newest 7 days and only grows. Reaching the end of the feed widens it
  by 14 days (the footer item is composed only when scrolled to; on iOS the feed became a
  `LazyVStack` for the same reason).
- **Sparse history.** While fewer than 5 days show, or while the user's last "earlier" request
  added no day, the repository widens by itself, doubling the span each time, so a gap of years
  costs a handful of reads. ⚠⚠ It emits no frame while widening: an empty frame reads as "no
  history" and shows the import prompt to a user whose history is merely older.
- ⚠⚠ **Shared reads replay the previous window's answer.** In production (`probeScope` set) the
  "older days exist" read is shared, and replays the old window's answer the instant the window
  moves. Each window therefore waits for an answer tagged with its own start. Taking the stale one
  as "none" let an empty frame through mid-widening; letting the feed's-end flag drop to false on
  each move removed and re-added the end, which asked for more days again and walked the history.
  The two `withSharedReads…` tests in `WindowedHomeFeedTest` are the only ones that share, so the
  only ones that can see either. A frame also counts as having its photos only when they were read
  for its own window's span.
- **Opening Home no longer reads for other tabs.** The view model subscribed to `places()` on
  start, which reads every moment and scans the whole history's photos; it now starts the first
  time the Places tab shows (`tabShown`, called by the Compose screen since its tab arrives from the
  shell, and by `selectTab` on iOS). `boundTrips()` with no trips reads nothing.
- **Still whole:** places, roles, merges and trips (all small), and the trip suggestion, whose
  home detection needs the whole history. ⚠ So opening Home still reads every moment once, for
  the suggestion; what it no longer does is project, trace-join, photo-scan or name them all.

### 7.3 Measured (2026-12-15)

Per-source timings on the phone before H3 (5 cold starts, Control not running; 364 moments, 208
traces, 24 places):

| From launch | Time |
|---|---|
| Home subscribes | 4.15–4.6 s |
| Places arrive (24 rows) | +0.6–0.7 s |
| Traces arrive (208 rows) | +0.9–1.3 s |
| Moments arrive (364 rows) | +1.15–1.5 s |
| Projection | 40–55 ms |
| Photo scan (after the first frame) | 150–330 ms |

After H3, same phone, 3 cold starts (2026-12-15). The window read 152 moments and 83 traces of
the 364 and 208, for 6 days shown:

| From Home subscribing | Before H3 | After H3 |
|---|---|---|
| Moments (window) arrive | +1.15–1.5 s | +0.86–1.04 s |
| Traces arrive | +0.9–1.3 s | +0.88–1.03 s |
| Projection | 40–55 ms | 12–17 ms |
| **First frame** | **+1.28–1.56 s** | **+0.90–1.05 s** |

So about 0.4 s off the first frame here, now gated by the places read (+0.68–0.77 s) and the
window read behind it.

⚠ Row count is not what costs at this size: 24 places take 0.6 s. Most of each read is a fixed
cost in a Control that has just started (§8), so H3's gain on this phone is at most ~0.5 s. The
window is for histories of tens of thousands of moments, where the projection and the transfer grow
with the history.

## 8. The 4.5 s before Timeline can read

Not Timeline's: Control was not running (killed under memory pressure), and Timeline's launch
started it.

| Control, cold | When |
|---|---|
| Process starts | 50.39 |
| Koin started (189 definitions, 7 ms) | 50.69 |
| *main thread busy* ("Skipped 279 frames") | 50.69 → 53.68 |
| `ProxyService` bound | 53.68 |
| Client connected; Control's own announce admitted | 54.28 |
| Timeline admitted | 54.71 |
| Timeline's first read subscribes | 54.93 |

With Control already running (two other runs the same day) the same path took ~0.7–0.9 s. So the
gap is **~3 s of Control's main thread** plus ~0.6 s of connect, announce and admission.

Sampling Control's main thread with the debugger during a cold start (40 samples) put **39 of 40**
in one place: `ControlApplication.onCreate` → the first `koin.get` → `buildProxyModule` →
`coreSchemaConfigurations()` (`ProxyModule.kt`), which constructs every service's schema module
(`registerComposite`, `registerTrait`, `operation`, and `md5Hash` for every id) on the main thread.
⚠ A debugger slows the interpreter, so the proportions are the finding, not the absolute time.

Why other apps seem faster: most often they meet a Control that is already running. Timeline was
the first app opened after Control died. ⚠ Not measured for another app.

Options, in the order I'd try them:

1. **Measure a release build first.** Debug builds get no ahead-of-time compilation; schema
   construction is exactly the kind of code that profile-guided compilation speeds up. If a release
   Control starts in well under a second, stop here.
2. **Make registration cheaper.** Ids are hashed with `md5Hash` at registration time; precomputing
   them, or caching the built registry, removes per-start work.
3. **Get it off the main thread.** Starting the graph from a background thread keeps Control's UI
   responsive but does *not* shorten the wait: the first binder call still needs the graph. Do it
   for jank, not for this latency.
4. **Keep Control alive while apps use it.** Out of scope here; it interacts with the foreground
   service rules in `control-background-work-off-fgs.md`.

### 8.1 Measured: a release Control (H1, 2026-12-14)

Release Control builds from the same 1 Dec base, signed with the debug key so they installed over
the phone's Control with its data intact. Each block is a warm-up run plus four measured runs, every
one a true cold start of **both** apps: force-stop and launch in one shell call, because this OEM
restarts both processes within ~2 s of a force-stop. Times are medians of the four runs (range in
brackets).

| Control build | ART compile mode | Control's main thread blocked | Timeline first frame |
|---|---|---|---|
| Debug (§5.2) | — | 3.4–3.6 s | 6.7–7.2 s |
| Release | `verify` (no AOT) | 2.69 s (2.67–2.75) | 4.7 s (4.2–5.2) |
| Release | `speed` (all AOT) | 2.78 s (2.42–3.12) | 5.1 s (4.8–5.5) |
| Release + id hashing | `verify` | 2.49 s (2.43–3.36) | 5.3 s (4.7–5.8, one run 11.3) |
| Release + id hashing | `speed` | 2.51 s (2.39–3.37) | 4.9 s (4.7–5.0) |

- **Release does not save us.** It takes ~0.8 s off the debug block and leaves ~2.5 s, far from
  option 1's "well under a second". Options 2–3 still matter.
- ⚠ **Compilation is not the cost.** Fully compiled (`speed`) is no faster than interpreted
  (`verify`), so a baseline profile for Control would not move this, as `speed` is that
  profile's upper bound. ⚠ This section read that as "schema building is the cost; make it lazy".
  §8.2's stack samples of a release build say otherwise: the debug build's schema cost is gone
  in release, and what is left is Keystore work.
- The id-hashing step makes no difference here either; the spread between runs is larger than
  any gap between builds.
- In 3 of 20 runs Control started ~0.05 s after the launch; in the rest ~0.85 s, so on a cold
  start Timeline's own startup usually precedes its bind to Control. Binding earlier would hide
  up to ~0.8 s behind Timeline's startup. Not investigated.

### 8.2 What a release Control waits on (H4, 2026-12-15)

A release Control with timing logs, five cold starts of both apps, then a thread sampling Control's
main-thread stack every 150 ms during `Application.onCreate`. Times are from `onCreate`'s start.

| Step | Before H4 |
|---|---|
| Store open (`runBlocking` on main) | 0.13–0.15 s (0.69 s on the first run after install) |
| Rest of `onCreate`, main thread | to 2.44 s |
| Proxy initialisation (`PROXY_PROCESS_INITIALIZATION`, a Default worker) | 0.40–0.45 s |
| Timeline's first call waits for it on `proxyInitLock` | 0.38–0.45 s |
| Every later call: session and dispatch | ≤ 4 ms |

- ⭐ **The ~2.3 s after the store opens is the Android Keystore.** Every sample in it was a binder
  call into `keystore2` under `SyncManagerImpl`'s constructor (the joiner autoload) or
  `CommercePublisherClient`'s. ⚠ This phone's key is StrongBox-backed (`AndroidSecureStorageDelegate`,
  StrongBox-preferred), and each Keystore call costs ~150 ms in the secure element. One secret
  read or write is several calls (create the operation, one or more updates, finish), so ~0.3–0.6 s.
- ⚠⚠ **The joiner autoload wrote its secrets back on every start.** It read `JOINER_PAYLOAD` and
  `OWNER_ID`, then called `initializeWithKeys`, which persisted both again: ~1.1 s of StrongBox
  writes. H4 fix: the restore adopts the keys and writes nothing (the genesis flag only when unset)
  (`JoinerUnlockTest.restartRestoresTheJoiner_writingNoSecret`). A payload whose owner disagrees
  with the `OWNER_ID` slot is still rewritten, reconciling the slots as before.
- **The proxy lock is not the wait.** The first call does wait on `proxyInitLock`, but only for the
  initialisation's own ~0.4 s, which runs after `onCreate`. `DatabaseLock` waits seen: three of
  50–70 ms. The Default dispatcher did not delay a request (≤ 1 ms to start).

| After H4 (3 runs) | |
|---|---|
| `onCreate` ends | 1.62, 2.26, 1.63 s (was 2.44–3.14) |
| Timeline's first call answered (session) | 2.11, 2.72, 2.10 s (was 2.87–3.55) |

What is left on the main thread is three StrongBox decrypts, ~0.3–0.45 s each (one run took
~1.4 s for the first): `JOINER_PAYLOAD` and `OWNER_ID` (needed to restore the identity) and the
commerce session (`CommercePublisherClient` reads it at construction). Options, none built:

1. **Read the commerce session on first use**, not at construction (~0.3 s). Worth it only if
   nothing on the startup path reads the account; not checked.
2. **Restore the joiner off the main thread**, as the host phrase already is. It does not shorten
   the wait for the first call, which needs the identity, unless it overlaps something else.
   ⚠ **Measured 2026-12-17, no gain.** Since H4 the first call's ~0.4 s is one StrongBox decrypt of
   the device signing key (`currentDeviceIdentity`, ~0.3 s), reached through the sync engine's
   own-Device-row check in proxy initialisation and through app registration (`currentDeviceId`).
   With both moved off the path, Control answered the first call 0.3 s sooner, but Home's first
   days moved only 0.1 s (median 2.15 → 2.04 s, six alternating cold starts each): Home's reads
   then wait for the same decrypt. Not built.
3. ⚠ **A TEE key instead of StrongBox** would make each operation ~10× cheaper, but it is the
   at-rest posture of asset A1 (`control-keep-device-unlocked.md` Q2) and needs a threat-model
   decision, not a performance one.
4. **Bind earlier** from Timeline (§8.1's last bullet, ~0.8 s). Measured in §8.3: no gain.

### 8.3 From Control connecting to Home's first days (H5, H6, 2026-12-16)

**H5, binding at the first activity: a null result.** A platform helper bound Control as the app's
first activity was created. Five cold starts each, against a release Control: Control connected at
2.3–2.75 s and Home showed days at 4.5–4.95 s, with and without it. Timeline already binds ~0.05 s
after Koin starts, and the first activity cannot arrive earlier than that; most of §8.1's ~0.8 s is
process fork and class loading before `Application.onCreate`. Shelved, not merged.

**H6, where the time after connecting goes.** Timing logs in the app and in Control (each
subscription's first evaluation, and each push to the app with its size), six cold starts with no
other session driving the phone. Seconds after `am start`, release Timeline:

| Run | Home subscribes | Moments arrive | First days |
|---|---|---|---|
| 1 | 1.84 | 2.77 | 2.78 |
| 2 | 2.31 | 3.18 | 3.19 |
| 3 | 1.99 | 3.02 | 3.03 |

Of run 2's 0.87 s, Control's first evaluation of Home's window read (326 moments, 211 KB) took
318 ms, 192 ms of it serialising; the app then took ~0.46 s to emit. In the same second three more
reads of the whole history ran (391 moments, 190–250 KB each): the shared moments flow behind the
trip suggestion, `MomentTransitAdjacency` (via the place-name backfill) and the rail pass at app
start. ⚠ The first cold start after an install saw one moment, in both rounds; not explained.

⚠⚠ **Those three reads are not what holds Home back: measured, not assumed.** A build that held
every whole-history read until Home's first frame (shared flow, both app-start passes, a 10 s
grace) against master, five alternating release cold starts each, same release Control, no other
session on the phone: first days at a median **2.52 s** (2.39–2.74) before and **2.75 s**
(2.10–3.05) after. No gain at a spread that would have shown 0.4 s. The gate was dropped; the
contention reading came from one run and was built on before it was measured.

**What Home's own read costs.** The window reads **15 days to show 7**: the 7 shown, the margin day
(§7.1) and a 7-day lookback (`HOME_LONG_STAY_LOOKBACK_DAYS`) for a stay that began earlier and runs
into the window. The lookback fetches every moment in those days and keeps only the rare one long
enough to reach the window. On this phone's ~17-day history at ~22 moments a day (stays, the trips
between them, superseded rows), that is 326 of 391. The lever: a derived `Moment.EndsAt`, the
`Event.EndDay` pattern from §12.1, built as H7 below. ⚠ The window rule is pinned by
`WindowedProjectionAgreementTest`.

**H7, the window read by derived end** (built and measured 2026-12-16, results below).

```kotlin
// `TList<Moment>.overlapping(fromMs, untilMs)`, in `MomentEndOf.kt`: the repository's read and the
// proxy test's are this one function, so the test cannot pass on a copy while the read drifts.
moments.filter<Moment> { timestamp.inRange(Long.MIN_VALUE, untilMs) }
    .filter<Moment> { endsAt.inRange(fromMs + 1, Long.MAX_VALUE) }
```

- `Moment.EndsAt` is a **dynamic property, derived on read** (`MomentEndOf.kt`): timestamp plus
  `durationSec`, a negative duration counted as zero. An operation (`momentEndOf`) computes it,
  because the chain DSL has no arithmetic; the proxy runs it once per scanned row, store-free.
  ⚠⚠ Not a stored field, for `Event.EndDay`'s reason: `Moment` rides positionally inside
  `recordMoment`'s parameters, and the migration registry refuses a nested reshape. Nothing
  stored changes, so nothing migrates and an old row answers like a new one.
- ⚠ The lower bound is `fromMs + 1` because `inRange` is half-open: a moment that ends exactly at
  `fromMs` does not overlap, as the client-side filter it replaces read it.
- **The lookback is gone, and so is its limit.** A stay is read if its **stored** end reaches the
  window, however early it began. ⚠⚠ A stay the capture is still in is stored once at
  confirmation with a duration of about the dwell threshold, corrected only on departure, so one
  that began before the window is not read. That costs nothing on screen: a stay is shown on the
  day it began, which is then not a shown day either. "Still running" in the tests means an
  import's duration that runs past now. The detail's **forward** reach (a stay starting on the row's day, merged with
  fragments after it) is a start bound and stays, renamed `DETAIL_FORWARD_REACH_DAYS`.
- **Traces follow on their stored `endAt`**: a trace that starts before the window's end and ends
  no more than a day (`TRACE_END_SLACK_MS`) before its start. A movement's trace spans its moment;
  the day of give covers an import that timed the two apart, so a leg never loses its mode. No new
  property: `MovementTrace` already stores its end.
- The service moved to **v3** with an empty migration step (`fromVersion = 2`), the iOS pin with it.
  As for Calendar, the bump is the fence: an older Control refuses the new app by name, never by an
  unknown operation inside a predicate.
- ⚠ **The op runs once per stored moment on every evaluation.** Home's upper bound is the year 2100,
  so the first filter keeps every row and `momentEndOf` is dispatched for the whole history each
  time the stream re-evaluates (every moment write). It was one field comparison per row before. At
  this phone's 393 rows that is noise; on a years-long Takeout import it is unmeasured CPU in
  Control, to be measured with the import (Calendar has the same pattern over far fewer rows).
- **Measured** (2026-12-16, release Control and Timeline with §8.3's timing logs, a warm-up and
  five cold starts each, no other session on the phone; 407 moments by then). Master first, then
  H7, not alternated: H7's Control is timeline-service v3, and going back to v2 over a migrated
  store is a downgrade.

  | | Home's read | On the wire | First days, median (range) |
  |---|---|---|---|
  | master | 342 moments | 222 KB, Control's first evaluation 234 ms | 2.54 s (2.50–3.21) |
  | H7 | **167** moments | ≈108 KB at master's ~650 B a row | 2.35 s (2.07–3.27) |

  The read halves, and the projection draws the same 167 moments either way: the lookback's 175
  extra rows were all discarded. ⚠ **First days moved ~0.2 s, inside the run-to-run spread**, as in
  H6: Home's read is now one of several of its size in that second, not the long pole. H7's byte
  count is an estimate: Control's push lines for it were lost from logcat in every run (logd drops
  under Control's start-up burst; master's showed in only two runs of six).

Tests: `MomentEndsAtWindowTest` (`:timeline-service-proxy`; the predicate through the proxy's
resolver; mutation-checked: without it, the moment that ended before the window is served),
`WindowedProjectionAgreementTest` (the read rule now has no lookback; a stay 10 days before the
window ending inside it or still running, which a fixed lookback fails), and `WindowedHomeFeedTest`
(through the repository: stays 10 and 20 days old, ended inside the window or still running;
mutation-checked by restoring a 7-day start bound, which fails the 20-day case; and a leg on a shown
day keeping its trace's mode, which inverted or misplaced trace bounds fail). Since review the proxy
test runs the repository's own chain (`overlapping`), and dropping the `endsAt` filter or the `+ 1`
from it is caught there.

**What the moments are** (Control's store, read off the phone 2026-12-16). 393 moments over 17
days: 220 trips, 159 stays, 14 superseded stays; 29 places. ⚠ 59 KB in the store (~150 B a moment
row), but 326 of them were 211 KB on the wire (~650 B): the IPC form is several times the stored
one, a lever of its own. Persisting the projection's merges would not shrink the read: same-place
stays within 15 min (10 rows), same-mode legs with no gap between them (10) and transit station
stops (up to 6) are 7% of the rows. ⚠ Two capture patterns, not read costs, for
`timeline-movement-capture.md`: 18 drive legs sit next to a short "cycle" leg (e.g. 2.2 km in
4 min, 33 km/h: slow driving), and 3 stays at different places overlap by 7–16 min.

**H6, as built** (work every launch saves, not first-screen time):

- **The rail pass reads what is new** (`RailSweepMark`, device-local). Control filters out external
  (version 0) and refined (23+) traces; of the rest, a pass reads only traces that ended since the
  last one, and reads moments only across the candidates' time span. It used to read every trace's
  polyline and every moment on every launch. ⚠⚠ The mark never hides work:
  - it never moves past a candidate still waiting (over the limit, no tiles, a write Control
    refused), nor past now (a trace from a device with a bad clock);
  - it reaches back 7 days for traces synced in late; ⚠ an older late arrival (a device offline
    for over a week, the capture outbox draining after a long fence) waits for the weekly full
    pass, where it used to wait one launch;
  - a full pass runs weekly, when the clock moved back, and whenever `CANDIDACY_GENERATION` moves:
    it contains the refined stamp, and must be bumped with `needsRefinement`'s rules or the
    kinematics thresholds it calls. Losing the mark costs one full pass.

  ⚠ The saving is real only while nothing waits: a drive outside every downloaded region is never
  stamped, holds the mark at its end, and every pass then reads from there, as before. Pinned by
  nine `RailRefinementSweepTest` cases, each rule mutation-checked.
- **One-time reads are one-time.** The rail pass and the transit check used `.flow().first()`: a
  live subscription Control registers, evaluates, pushes and tears down. Now `getAll()`.
- **Left as they are:** the trip suggestion is a whole-history read by nature (its home is the most
  visited grid cell, its trips need the timeline in order; the chain has no group-and-count, and a
  window would drop an older unresolved suggestion). A maintained local derivation (Fit's rollup,
  Mail's thread index) is the option if it ever costs something. The transit check could read per
  candidate place, but needs a derived `Moment` subject-id property to filter on.

## 9. Side findings

### 9.1 A refused client re-announces ~14 times a second

While Control refused the master Timeline (schema skew), Timeline logged
`TenshuSchemaAnnounce … admitted=false` **597 times in 42 s**. Every refused read appears to
re-announce. A phone with an out-of-date Control would spend this for as long as Timeline is open.
Worth a look by whoever owns `core-schema-skew-surface.md`.

### 9.2 Places blank in the morning run

On the stock 1.0.1 build, the Places tab stayed blank along with Home. In the instrumented run,
every source Places needs had emitted by +5.6 s. Not explained; re-check after Stage 0, when the
traces source can no longer hold anything up.

## 10. Phasing

| Phase | What | Wire change |
|---|---|---|
| **H0** | §5: traces emit first; enrichment with parallelism, timeouts, device-local names; conflation; photos as a source; loading state | none |
| **H1** | §8.1: measure a release Control's cold start; act on §8.2 only if it still matters | none |
| **H2** | §6: `MovementTrace.TransitStops` deferred property; cache in the timeline proxy (§6.2) | timeline-service bump |
| **H3** | §7: windowed feed (rule §7.1, as built §7.2); Places loads on first show | none |
| **H4** | §8.2: what a release Control waits on; a joiner restore writes no secret back | none |
| **H5** | §8.3: bind Control at the first activity: measured, no gain, shelved | none |
| **H6** | §8.3: whole-history reads measured not to delay Home (gate dropped); the rail pass reads what is new; one-time reads | none |
| **H7** | §8.3: derived `Moment.EndsAt`; Home's window reads the moments that reach it, with no lookback | timeline-service bump (v3) |

H0 alone takes this phone's Home from 57 s to roughly the 5–6 s the other sources need, of which
4.5 s is Control's cold start.

## 11. Open questions

1. ~~Can a service's operation inside Control call another service's operations?~~ Yes (§6.2).
2. Stage 0's device-local name store: Timeline's own storage, or wait for H2's cache in Control and
   accept repeated lookups on cold start until then?
3. ~~Should H3's day window be fixed (*D* days) or follow the `LazyColumn`'s visible range through
   paging?~~ Neither: it starts at 7 days and only grows, by 14 each time the feed's end is reached
   (§7.2). A shrinking window would re-read on every scroll back.

## 12. The same lessons in the other apps (2026-12-15)

A read-only sweep of every other app's opening screens and main tabs for the patterns this doc
fixed in Timeline. Each finding below was checked against the code before it was acted on.

| App | What | Pattern | State |
|---|---|---|---|
| Mail | Opening a conversation read **every message's body** in the mailbox, then kept the thread's on the client; `message(id)` the same | full read for one row | **fixed**: both filter by `threadId` / `messageId` in the store (`MailAppTest.a_thread_and_a_message_read_only_their_own_rows`) |
| Fit | The Year chart's workout window and a metric's sample history used `searchAll`, which no fusion recognises | `searchAll` as a flat query | **fixed**: `filter`, which F4 fuses with the sort and window (`core-ordered-window-fusion.md` §9) |
| Contacts | The address book waited for **every avatar's bytes** before showing anyone | enrichment blocking the first frame | **fixed**: monograms first, photos when they arrive |
| Maps | `place(id)` read every place to find one | full read for one row | **fixed**: filtered by `placeId` in the store |
| Calendar, Photos services | KDoc examples taught `searchAll` as the flat-query idiom | — | **fixed**: `filter` |
| Mail | The mailbox reads every message summary, every label entry and every contact on open, and re-ships all of it on any change; the folder is chosen on the client | unwindowed first screen | **designed**: a thread index in Control (`mail-mailbox-thread-index.md`); ⚠ a folder-filtered read cannot keep the conversation order or a deleted folder's mail (its §4) |
| Calendar | A 42-day grid subscribes to **every event ever**, and re-subscribes on every page step | unwindowed first screen | **fixed**: one-off events are read by day overlap in the store, series whole (§12.1) |
| Fit | At launch, auto-detect or the first-detection prompt reads every Timeline trace beside Home's first reads | launch-time competition | **not acted on**: scalar fields only (no points), and at most one of the two runs (the prompt only while the feature is off, the pass only while it is on). Unmeasured; move it only on a measurement |
| Fit | `coverageFromMs` is read once into the shared chain | stale shared read (§7.2) | **not a defect**: a stale far edge only *widens* the window by a day per day of process life; the chart draws its own year from it, so nothing is missing |
| Photos | The shell's Trash view model, which only moves photos into the trash, read the whole trash at launch and after every trash | eager hidden tab | **fixed**: it lists nothing (`TrashWritesTest.aWriterThatListsNothingNeverReadsTheTrash`, `TrashRouteWiringTest.theShellsViewModelListsNothing`) |
| Photos | The Trash screen named its rows with one point read each, one after another | serial reads per row | **fixed**: one listing per folder, and the trash is one folder; a failed listing falls back to the point reads |
| Photos | Collections | eager hidden tab | **already right**: its first live read waits for the feed's first rows (`photos-app.md` §38) |

Already right, and the shape to copy: Photos' feed and Fit's History (keyset paging + `cachedIn`),
Drive's Files list and Home (`getFilesPaged`, a fused recent window), Control's Home
(`getEvents` + `cachedIn`), Photos' `FeedFirstPage` latch holding secondary reads.

Candidates for shared modules, and what became of them:

1. **A keyed shared read** — `shareIn(WhileSubscribed, replay = 1)` with a no-scope fallback,
   in Timeline (`Flow.shared()`) and Fit (`shared(build)`). **Not extracted**: two copies of a
   few lines, each tied to its own repository's scope. Sharing a stream also only hides a whole
   read rather than narrowing it, which is why Calendar got a window (§12.1) instead. ⚠ Whoever
   does extract it: it must carry the key it was read for (§7.2's stale replay, and Fit's frozen
   `coverageFromMs` above are the same bug).
2. **`loadTracked` / `foldTracked`** — fold a result and mark Control unreachable on failure.
   Only Timeline and Fit have them (Maps does not). **Not extracted**, for the same reason.
3. **A day-window read** — §7's overlap read (by derived end since H7), the growing window and the
   "older exists" probe. **Not extracted**: Calendar's window (§12.1) has a second half no
   generic helper would know about (the series, read whole), and Fit Home, Mail's list and
   Home's Activity are not built on dates yet. Revisit with a second date-windowed caller; its
   home would be `platform/core-paging`, beside `KeysetPagingSource`, which pages by count where
   these need dates (a count cuts through a day).
4. **A first-frame latch** — Photos' `FeedFirstPage`, generalised; Timeline's `tabShown` is its
   per-tab form. ⚠ No third caller yet: Fit's launch reads turned out cheap and gated (above), so
   this waits for one.

### 12.1 Calendar's window, read in the store

Calendar's grid needs "every occurrence between two dates". An occurrence is computed: a series
row stores its **first** occurrence and a rule, so no predicate over the row can tell whether it
falls in a window. Before this change the repository read every event and expanded them all on
the client, on every page step.

The read is now three:

```kotlin
// One-off events whose days overlap (from - 1)..to; whole days, both inclusive.
events.filter<Event> { oneOff equalTo true }
    .filter<Event> { startDay.inRange(Long.MIN_VALUE, to.toEpochDays() + 1) }
    .filter<Event> { endDay.inRange(from.toEpochDays() - 1, Long.MAX_VALUE) }
// Every series, whatever its first day; the resolver expands it.
events.filter<Event> { oneOff equalTo false }
// Overrides, whole, as before.
eventOverrides
```

`Event.StartDay`, `Event.EndDay` and `Event.OneOff` are **dynamic properties, derived on read**
(`EventDayOf.kt`), the `File.Category` pattern: the days are parsed from `startLocal` and `endLocal`
by an operation (`EventDayOf`), because the chain DSL cannot parse a date, and `OneOff` is a plain
template (`recurrenceRule equalTo ""`), because there is no negation.

- ⚠⚠ **Not stored fields, and that was tried first.** `Event` is embedded positionally in
  `ApplyExternalEvents`' parameters, and the migration registry refuses a nested reshape
  (`core-schema-evolution.md` §8.4, *Nested types ripple*). A derived property changes no stored
  byte: nothing migrates, nothing is backfilled, and an old row answers like a new one.
- ⚠ **The days are the event's own local dates**, never converted to the reader's zone. That is
  the date `OccurrenceResolver` windows on. ⚠ The end bound reaches back **one day** before the
  window, because the expander does: an override can move an event in from the day before, and a
  one-off can carry one (an imported `RECURRENCE-ID` on an `RDATE`-only master stores no rule).
  With that day, the store's cut is a superset of what the resolver keeps, and the resolver still
  makes the exact cut.
- ⚠⚠ **The two halves are two subscriptions with no common snapshot**, so an event whose rule was
  just added or removed can sit in both for one emission. The day list keys rows by
  `eventId + recurrenceId`, and a duplicate key crashes it, so the repository keeps one row per
  event id (`plusSeries`). An unparseable row gets the widest days, so
  it reaches the client, which skips it as before.
- ⚠ **Reads only.** Every write path (import, mirror sync, delete) keeps the whole read: it must
  see the rows it is about to overwrite, wherever they fall.
- The service moved to v2 with an empty migration step: nothing stored reshaped, and the bump is
  the fence that makes an older Control refuse the new app by name rather than fail the read.

Tests: `EventDayWindowTest` (the predicates through the proxy's resolver; mutation-checked on the
end day and on `OneOff`), and the repository's 45 existing occurrence tests (a series half that
reads one-offs fails 15 of them).

