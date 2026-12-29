# Mail: the mailbox reads only what it shows (a thread index)

**Status:** proposed 2026-12-16; D1–D3 settled (§8). **MR-1 built 2026-12-16** (as-built §9).
**MR-2 built 2026-12-17** (as-built §10): the mailbox pages listings and reads the sidebar from the
totals, so MR-3's sidebar and MR-4's label views came with it; it reads no message to show a
folder. While the index is first built the mailbox says so instead of showing an empty folder
(§10.3). **MR-0 measured in-process on the JVM 2026-12-17** (§2.1; harness and runbook §2.2): the
index's own work is flat, but a page and every reload walk the whole index, about 2.4 s at 100k.
On a phone (in-process, 2026-12-18) the first build takes 4 s at 10k and 15 s at 30k, and a first
page 0.8 s and 2.7 s. Owed: MR-0's Binder numbers and a 100k run that fits (§2.2).
**MR-5 built 2026-12-18** (§11, as-built §11.6): one listings array per view, so a page walks and
watches only its own view; Mail is at service version 7. **MR-5c on the phone 2026-12-19** (§11.7):
an Inbox first page 0.19 s at 10k and 0.30 s at 30k (was 0.8 s and 2.7 s); Archive, most of the
mail, 0.5 s and 1.2 s; a change in another view no longer reloads the page.

The Mail app's mailbox screen reads **every message summary, every label, every label entry and
every contact** when it opens, and re-ships all of them on any change to any of them. It then
picks the folder, groups conversations and counts unread on the client. This was flagged in the
sweep of `timeline-home-load-performance.md` §12, and `mail-private-email-service.md` §3.9 already
says *"Correct at the size a mailbox is today. A thread index is what replaces it."* This doc is
that thread index.

Related: `mail-private-email-service.md` §3.6 (the message model), §3.9 *Reads and writes* and
*Search*; `fit-read-scaling.md` and `WorkoutActivityRollupMaintainer` (the local-rollup
precedent); `core-ordered-window-fusion.md` §9 (what a fused read accepts);
`bounded-store-cache.md` (why an unbounded read is also a memory problem).

---

## 1. What the mailbox reads today

All in `TenshuMailRepository` (`apps/mail/mail-shared-logic`), collected by `MailboxViewModel`:

| Read | Rows | Re-shipped when |
|---|---|---|
| `messages()` → `summaryRows()` | every `MailMessage`, 12 summary fields | any message changes (a new mail, one read flag) |
| `placing()` | every `MailLabel`, every `MailLabelEntry` | any label or entry changes |
| `names()` | every `TenshuIdentity` and `Person` | any contact changes |
| `labels()` | every `MailLabel` (a second subscription) | any label changes |

`MailboxViewModel.render()` then derives everything the screen shows from the full list
(`MailThreads`): the folder's conversation rows, the sidebar's unread counts, the unread count
"Mark all as read" offers, and the sidebar's list of folders a newer client created.

`ComposeViewModel` also subscribes to the whole `messages()`, to watch the one draft it edits.

Search (`searchable()`) reads every **body**, but only while a query stands; its own index is
already owed (`mail-private-email-service.md` §3.9 *Search*) and is out of scope here. So is
`names()`: it grows with the address book, not with the mailbox.

⚠ The size that matters is an **import**. Takeout and mbox import (§3.9) bring tens of thousands
of messages in one go, and `mail-private-email-service.md` §11 already records that such imports
"need paged listings from the start".

## 2. Measured

THROWAWAY probe (`MailboxReadCostProbe`, never committed). It imports N plain-text messages
through `MailRepository.importMessage` into a `MailTestWorld` (one in-process Control, no IPC),
then times `messages()`'s first complete answer, and the complete re-answer after flipping
**one** message's read flag. Desktop JVM, an Apple-silicon Mac, one run each (2026-12-16):

| Messages | First complete answer | Complete re-answer after one read flag |
|---|---|---|
| 1,000 | 107 ms | 75 ms |
| 4,000 | 105 ms | 187 ms |
| 10,000 | 274 ms | 314 ms |

The re-answer is the number that matters: it is paid on **every** change to the mailbox (a new
mail, a sync, one read flag, a label), it grows with the mailbox (about 30 µs a message at
10,000), and the user's own action waits for it. The first answer is paid once per open.

What this does **not** include, and why it is a floor: no Binder or socket (every row crosses IPC
on a device, the cost `timeline-home-load-performance.md` §5 measured for Timeline), no
`render()` (grouping and counting run again over the whole list on every answer), and a debug
phone is several times slower than this Mac.

### 2.1 MR-0: the index at a Takeout-sized mailbox (2026-12-17)

⚠⚠ **Every number in this section is in-process on the JVM, in a cloud container: no Binder, no
phone.** One process holds Control and the Mail repository (`MailboxScaleBenchmarkTest`, §2.2). The
device table at the end is empty and **owed**; the runbook in §2.2 fills it. Do not quote a number
from here as what a user waits.

**How.** `MailboxShape` seeds a mailbox with the shapes a Takeout import has (deterministic, so a
device run seeds the same one): ~55 % one-message threads and a tail to 40; replies in Sent across
Inbox, Archive and three user folders; Spam, Trash and a few drafts; ~12 % of threads labelled,
Starred on ~3 % of received mail; unread mail dense in the newest Inbox threads; 64-hex ids and
realistic subject and preview lengths. One thread of 200 messages is the Inbox's newest row. At
100,000 messages: 35,191 threads and 52,277 listings over 16 views.

The rows are written straight into the store with **no index**, as after the upgrade that brought
MR-1; then the old whole-mailbox read is timed (§2's shape, re-measured on this machine); then
`initMailService` installs the index and builds it as a proxy start does; then the new reads and
the changes. A `DatabaseLock` wrapper times every outermost store hold, a wrapper around
`MailThreadIndexMaintainer` times its own share of a write, and the runtime's GC time is recorded
beside each change. After the build the run checks that the totals of Inbox, Archive, Sent and the
user folders equal `MailThreads.conversations` over every message, so the seed is the index the
rules make. Linux, 4 cores, JDK 17, 6 GB heap; three runs each, the median shown, except the first build and its holds, which run once per size (a build is a one-time cost on a fresh store).

⚠ This machine is about **3–4× slower** than the Mac of §2: the old first answer at 10k is 0.8 s
here, 274 ms there. Compare rows with each other, never with §2's table.

| SQLite store (Control's pair on Android and desktop), median ms | 10,000 | 30,000 | 100,000 |
|---|---|---|---|
| **Old:** whole mailbox, first answer (§2's probe) | 799 | 2,478 | 9,115 |
| **Old:** whole mailbox, re-answer after one read flag | 1,267 | 4,363 | 13,309 |
| **First build** (`deriveIfStale`), whole | 971 | 2,646 | 10,255 |
| — its longest store hold / holds over 100 ms | 72 / 0 | 123 / 2 | 229 / 12 |
| **Sidebar totals**, first answer | 2.9 | 1.7 | 1.5 |
| **First page**, Inbox (`conversationsPaged`, subscribe to 20 rows) | 170 | 593 | 2,394 |
| First page, Archive | 165 | 576 | 2,536 |
| First page, a label view | 162 | 429 | 1,129 |
| First page, Inbox through `MailboxViewModel` | 193 | 522 | 2,601 |
| **One message arriving** in the open Inbox: the maintainer | 2.8 | 1.4 | 1.4 |
| — the save, whole (with the index; without it: 2.7 / 1.9 / 7.0) | 4.2 | 5.0 | 9.6 |
| — the open page's rows change | 484 | 645 | 1,647 |
| **One read flag** on the open page's newest message: the maintainer | 2.0 | 1.5 | 1.8 |
| — the open page's rows change | 509 | 640 | 1,662 |
| **One label on the 200-message thread** (`applyLabel`): the maintainer | 365 | 310 | 389 |
| — the write, whole | 431 | 395 | 598 |
| — the open page's rows change | 919 | 1,027 | 2,167 |
| **One read flag in Spam** (not on the page): the maintainer | 0.5 | 0.6 | 0.6 |
| — the open Inbox reloads anyway, done after | 484 | 643 | 1,681 |

The in-memory store gives the same picture, 10–30 % faster at 100k (first page 1.7 s, first build
7.4 s). Every reload read a window of 20 rows. Every "rows change" and "reloads" time includes the 400 ms
trailing debounce `keysetPagingSource` puts in front of a reload (`INVALIDATION_COOLDOWN_MS`); a
first page has none. The
full output, both stores and every run, prints as `MAIL-BENCH` lines.

**What the numbers show:**

- ✅ **The index's own work is flat.** One arrival or one read flag costs the maintainer 1.4–2.8 ms
  at every size, and the totals answer in ~2 ms at every size. The old re-answer that every change
  paid (13.3 s at 100k here) is gone.
- ✅ **The first page beats the old first answer** by 4–5× at every size, so §7's MR-2 bar ("not
  slower than today's first answer") holds in-process, and on a phone (3.2× at 10k, 3.4× at 30k,
  §2.1's device table).
- ⚠⚠ **But the first page grows with the whole index, not with the view.** 170 ms → 593 ms →
  2.4 s, linear in listings (~45 µs a listing at 100k). Archive lists six times the Inbox's rows and
  costs the same. This is §5.4's warning ("fused is not O(folder)") measured: a page is one walk
  over every listing of every view. The doc's title claim, *reads only what it
  shows*, is true of what crosses IPC (20 rows) and not of what Control reads to find them.
- ⚠⚠ **Every change re-pays that walk for the open page, wherever it lands.** A read flag in
  Spam reloads the open Inbox exactly as one on its own top row does (1.7 s at 100k: 400 ms debounce
  plus the walk), because `changes()` signals per relation (§10.2). The change is cheap; telling
  the open page is not. A stream of arrivals (another device's import syncing in) re-walks at
  least once per 3 s (`INVALIDATION_MAX_WAIT_MS`) while the mailbox is open.
- ⚠ **A label on a long thread is O(thread²).** "Label as…" on a row writes one entry per message,
  and each entry rebuilds the whole thread from its digest: 200 rebuilds of 200 messages, ~0.3–0.4 s
  of maintainer work, flat in mailbox size. Each is its own short transaction (longest hold under
  70 ms), so it starves nobody, but it grows with the square of the thread.
- ✅ **No store hold near the iOS replica's 1 s `HOLD_MAX` on the JVM.** The build's longest hold
  was 229 ms at 100k; the few longer ones in the raw output each overlap a GC pause of the same
  length (a 5.3 s hold in a forced rebuild beside 7.2 s of GC). §9.5's premise that a whole-relation
  scan is one hold is stale: `DatabaseImpl.readArrayWindow` now pages every relation read across
  lock holds (`core-ordered-window-fusion.md` §6.1). The iOS replica's holds are still unmeasured.
- ⚠ **A first build leaves the mailbox partial for as long as it runs** (§10.3): ~10 s at 100k
  here, and longer on a phone.
- The index adds about the maintainer's 1.5 ms to a saved message (arrival 9.6 ms with it, 7.0 ms
  without, at 100k). The seed writes rows straight into the store, so what the import operation
  costs per message at size is the Binder run's to say (§2.2, B).

**Proposed since (§11, MR-5):** one listings array per view, so a page walks only its view and a
change reloads only the views it lands in. The phone numbers below are what made the case.

**On a device.** Run A, in-process, median of 3, ms (the builds run once):

| Device, build | Messages | First build | First page, Inbox | Reload after one read flag | Totals | Old first answer |
|---|---|---|---|---|---|---|
| **OnePlus CPH2581**, Android 16, 512 MB test heap, debuggable test APK, 2026-12-18 | 10,000 | 4,236 | 817 | 758 | 12.5 | 2,646 |
| same phone | 30,000 | 15,086 | 2,735 | 1,564 | 11.4 | 9,202 ⚠ |
| same phone | 100,000 | 62,334 ⚠⚠ | — | — | — | not run |
| ⚠ **EMULATOR** (host figures), API 37 arm64 on an M-series Mac, debuggable test APK, 2026-12-17 | 10,000 | 1,696 | 501 | 590 | 3.4 | 959 |

⚠ The 30k old answer's re-answer never finished; 100k: only the first build completed (below).
These rows are before MR-5; the same runs after it are in §11.7.

What the phone says (2026-12-18):

- ⚠⚠ **The first build is what a user waits through, and on a phone it is long:** 4 s at 10k, 15 s
  at 30k, about a minute at 100k, about 4–6× the JVM's (§2.1). That is how long a Takeout-sized
  mailbox shows "Getting your mail ready" (§10.3) on its first start.
- ⚠ **A first page grows with the mailbox, not the page:** 0.8 s at 10k, 2.7 s at 30k, for 20 rows.
  Every view costs the same; the walk is the whole index (§2.1's reading holds on the phone).
- ⚠ **Every change reloads the open page at that cost, wherever it lands:** a read flag in Spam
  reloads the open Inbox in 1.6 s at 30k. The maintainer's own share stays 20–40 ms.
- **A label on the 200-message thread:** 2.2 s of maintainer time and 3.2 s to the page at 10k,
  3.4 s and 5.2 s at 30k.
- **The old whole-mailbox read** answered in 2.6 s at 10k and 9.2 s at 30k. At 30k its re-answer
  after one read flag did not finish within the 10-minute timeout (each answer holds every summary;
  the runs slowed 8.7 → 12.8 s as the heap filled), so 30k and 100k were measured with
  `-e mailBenchOld no`.
- ⚠⚠ **100k did not finish in-process.** Its first build took 62 s, with 49 s of GC (summed over
  threads) and four store holds over 1 s (the iOS replica's `HOLD_MAX`); the forced rebuild after it
  ran 24 minutes and died of memory in a SQLite page read. The test process holds the seed and the
  app's side as well as Control's store, so this is the harness's heap, not Control's: the 100k
  build figure is an upper bound inflated by GC, not a Control number. Run B (Binder, its own
  Control process) is the one that can say what Control pays at 100k.

⚠ The emulator row proves the harness runs on Android, not what a phone pays; it is not a phone
number. Its other figures: a label on the 200-message thread costs 1.2 s of maintainer time and
1.8 s to the page, and a read flag in Spam still reloads the open Inbox (0.6 s). GC time in the
build (1.8 s, summed over threads) is about as long as the build itself.

### 2.2 Runbook: the same numbers on a phone

The JVM numbers in §2.1 say how the design scales; only a device says what a user waits. Two runs,
both by hand, neither part of any gate. Take numbers from a **release-like phone**, not the
emulator: an emulator's figures are the host's, and the runs label them `EMULATOR`.

All three runs share the seed and the probe (`apps/mail/mail-shared-logic/src/benchShared`), so a
size means the same messages and threads on each. ⚠ Not quite the same views: over Binder the seed
goes through the Gmail import, which turns the user folders into labels, so run B has more label
views and no user folders. None runs in `scripts/run-gate.sh`: the JVM bench returns at
once unless `TENSHU_MAIL_BENCH` is set, and the two device runs are instrumentation tests nothing
in the gate installs. The one always-on test (`the_shape_is_the_size_asked_…`) checks the seed's
shape in about a second.

**The JVM run (§2.1's table).** About 45 minutes for both stores at the three sizes, three runs
each; the build script raises the heap to 6 GB and the test timeout to 6 hours only when
`TENSHU_MAIL_BENCH` is set, and never lets the task be up to date.

```bash
TENSHU_MAIL_BENCH=10000,30000,100000 TENSHU_MAIL_BENCH_STORE=sqlite,memory ./gradlew :mail-shared-logic:jvmTest --tests 'app.tenshu.mail.bench.MailboxScaleBenchmarkTest'
```

⚠⚠ **Never against a real realm.** Step B writes up to 100,000 messages into the Control it talks
to, and Control syncs what it holds to every device in its realm and to the relay. Use a phone (or
emulator) whose Control is on a realm made for this run and joined by no other device, and throw
that realm away afterwards. Step A needs no realm at all.

**A. In-process on the phone** (the build, the maintainer and the store holds on the device's CPU,
over `SqliteObjectStore`; no IPC, no realm: the test app's own store, deleted when it ends).

```bash
./gradlew :mail-shared-logic:assembleAndroidDeviceTest
```

```bash
adb install -r -t apps/mail/mail-shared-logic/build/outputs/apk/androidTest/mail-shared-logic-androidTest.apk
```

```bash
adb shell am instrument -w -e class app.tenshu.mail.bench.MailboxScaleDeviceBenchmark -e mailBench 10000 -e mailBenchStore sqlite -e mailBenchRuns 3 app.tenshu.mail.logic.test/androidx.test.runner.AndroidJUnitRunner
```

```bash
adb logcat -d -s MAIL-BENCH
```

The same lines are in `mail-bench.txt` under the test app's external files directory
(`adb shell run-as` is not needed: `/sdcard/Android/data/app.tenshu.mail.logic.test/files/`). ⚠⚠ The
test app asks for `largeHeap`: it holds Control's store **and** the app's copies (the seed, three
whole-mailbox answers) in one process, and on the default heap (192 MB on an emulator) a 10k run
died of memory in the forced rebuild, the 3-run attempt first stalling for its 10-minute timeout in
GC. Control has no large heap, so this process's memory says nothing about Control's. A 100k run
does not fit (it died on a phone, §2.1). Run the sizes one at a time, pulling `mail-bench.txt`
after each (every run starts it afresh), and from 30k add `-e mailBenchOld no`: the old
whole-mailbox read does not finish there.

**B. Over Binder** (`:mail-android`'s `MailboxBinderBenchmark`: the Mail app's own repository, in its
own process, against the Control beside it). This is the only run that includes IPC and the keyset
first load's subscribe round trip (§5.4).

1. A phone (or emulator) with a debug Control (`./gradlew :control:installDebug`) on a **new,
   throwaway realm**: create one in Control's onboarding; join no other device to it.
2. Seed and measure (the seed is the real Takeout import, a Gmail mbox entry per message; it logs
   its rate every 1,000 messages, which is itself MR-0's "an import pays the index per message"):

   ```bash
   ./gradlew :mail-android:installDebug :mail-android:installDebugAndroidTest
   ```

   ```bash
   adb shell am instrument -w -e class app.tenshu.mail.android.bench.MailboxBinderBenchmark -e mailBench 10000 -e throwawayRealm yes -e mailBenchRuns 3 app.tenshu.mail.android.test/androidx.test.runner.AndroidJUnitRunner
   ```

   ```bash
   adb logcat -d -s MAIL-BENCH
   ```

   The run refuses without `-e throwawayRealm yes`, and refuses a mailbox that holds mail it did not
   seed (it reads the messages for that, never the thread index, which is empty until Control has
   built it). It labels the realm `mail-bench-seeding` before the first import and
   `mail-bench-seeded-<size>` once the seed is complete; a later run finding the second measures
   without seeding again, and one finding only the first refuses, because a seed that died partway
   cannot be resumed. Each measuring run makes its own arrivals and labels, so a realm can be
   measured any number of times. One size per realm: for 30k and 100k, start from a new realm.
   At 100k, seed with `-e mailBenchSeedOnly yes` (it takes long), then run again without it; skip
   the old whole-mailbox read with `-e mailBenchOld no` if it fails outright.
3. Throw the realm away: clear Control's and Mail's data (`adb shell pm clear` on
   `app.tenshu.control.android` and `app.tenshu.mail.android`), or wipe the emulator. Never pair that Control with a realm that matters afterwards.

Record the results in §2.1's device table, with the phone, its Android version, and the build.

## 3. What a listing must keep

These rules are pinned by `MailThreadsTest` (rules 5 and 6 by `MailLabelThreadsTest` and
`MailLabelsAppTest`), and the screen depends on every one. A new read that loses one is a
regression, not a simplification.

1. **A row is a conversation**, not a message, in every folder but Drafts, where every draft is
   its own row.
2. **A row borrows.** A folder row stands for the thread's messages in that folder **plus** its
   messages in other folders, except Drafts, Spam and Trash (`MailThreads.counted`). Sent, Drafts,
   Spam and Trash rows stand only for their own messages. So an Inbox conversation shows the
   user's reply that sits in Sent.
3. **Rows are ordered by the newest message they stand for, borrowed ones included.** Replying to
   an Inbox conversation moves it to the top of the Inbox.
4. **Unread is about what is here**: in a folder, a row is unread only for an unread message in
   this folder. ⚠ A label view differs: there any unread labelled message outside Spam and Trash
   makes the row unread (`labelConversations` passes `{ _ -> true }`).
5. **A label view** gathers a thread's labelled messages from every folder but Spam and Trash.
   Only entries that are `applied`, of a label that still exists, count: an entry whose label is
   gone is ignored.
6. **Mail in a deleted user folder is listed under Archive** (`MailFolder.listedAs`). Deleting a
   folder writes nothing to its mail; the dangling `folder` value stays stored (§3.6).
7. **A folder this version does not know is listed in the sidebar**, by name. A message in a folder
   nothing shows is a message the user cannot find.
8. **The sidebar counts unread messages** per folder, not conversations.
9. **Ties keep one order**: newest first, then thread id **ascending** (Drafts: message id
   ascending), pinned by `MailThreadsTest.rows_are_newest_first_and_ties_keep_one_order`.
10. **A view whose label or folder disappears** falls back: a gone label leaves its view, a gone
    folder's view shows Archive, and deleting the viewed one on this device returns to the Inbox
    (`MailboxViewModel.render`, `deleteLabel`). This stays in the view model; it needs only
    `labels()`.
11. **The user is not among a row's people** (`MailThreads.withoutUser`, applied by the view
    model): so a listing must keep the full participant list and leave the filtering to the app.

## 4. Why a filtered read is not enough

The first idea, and the one `timeline-home-load-performance.md` §12 named, is a folder-filtered
paged read: `messages.filter { folder equalTo F }.sortByDescending(…).take(n)`. Three of the rules
above defeat it.

- **Rule 3: the order is a property of the thread, not of a row.** A conversation's place in the
  Inbox depends on a message in Sent. A page cut on in-folder messages puts it where its newest
  *Inbox* message is. Rows loaded by a later page would then sort above rows already on screen, or
  the order changes meaning.
- **Rule 6 needs a negation.** Archive is `folder equalTo ARCHIVE` **or** "a user-folder id that is
  no longer a folder". The chain DSL has no negation (`timeline-home-load-performance.md` §12.1
  hit the same wall), and the set of live folders is not a per-row fact.
- **The sort key is computed.** A summary's time is `receivedAt`, else `sentAt`, else `editedAt`.
  A fused window sorts only by a stored field, a value property or a pure transform of one field
  (`core-ordered-window-fusion.md` §8); a derived key falls back to a full scan and sort in
  Control on every answer.

Rules 7 and 8 need one more thing a filtered read does not give: an answer about **all** folders,
which would be one count subscription per folder, each scanning every message on every change.

## 5. The design: a thread index in Control

A **locally derived** index, kept by an observer in Control, never synced. It follows
`WorkoutActivityRollupMaintainer` exactly: every save, the device's own and every row arriving by
sync, passes through the maintainer, and the rows it writes go straight to the database with no
observer dispatch and no sync emission. Each device derives its own index from the rows it holds.

### 5.1 The row types (all in `:mail-service`, all local)

- **`MailThreadDigest`**, one per thread: a compact list of its messages, each with what a row
  can show of it: `(messageId, folder, at, read, own, draft, attachmentCount, labelIds, the
  sender's and recipients' fingerprints and addresses, subject, preview)`. It exists so a change
  to one message recomputes its thread **from one row**, never from a scan; a thread is small, and
  a preview is a short field already.
- **`MailListing`**, one per *(view, row)*: `viewKind` (`FOLDER` or `LABEL`) and `viewId` (a
  folder as `listedAs` gives it, or a label id). ⚠ Two fields, not a `label:` prefix: `label:x` is
  a valid user-folder id (`MailLabel.isValidId` refuses only `|` and system shapes). `rowKey` (the thread id, or the message id in Drafts), `threadId`,
  `latestAt` (rule 3, borrowed messages included), `unreadHere` (rule 4, a count, for rule 8),
  and **everything the row draws**: the latest counted message's summary fields, the
  participants, the count, attachments, labels and folders, exactly as `MailThreads.row` builds
  `MailConversation` today. This is what a page reads, and a page is these rows alone.
  ⚠ Names are **not** stored: the row carries fingerprints and addresses, and the app resolves
  them with `names()` as it does now, so renaming a contact rewrites no listing.
- **`MailViewTotals`**, one per view: `viewKind`, `viewId`, `unread` (messages, rule 8), `rows`.
  The sidebar reads all of them in one subscription: there are as many as there are folders and
  labels. A folder a newer client made appears as a totals row of its own, which is rule 7.
  ⚠ A totals row is **deleted when its view has no rows left**, or the sidebar lists an empty
  unknown folder forever; known and user folders still come from `SIDEBAR` and `labels()`.
- A **generation row**, as Fit's `WorkoutRollupState`, for §5.3.

### 5.2 The maintainer

On a `MailMessage` save or delete: read the thread's digest, replace that message's entry,
recompute the thread's listings with `MailThreads`' own rules (the same `counted` /
`countedInLabel`, moved to `:mail-service` so Control and the app share one copy), write the
listings that changed, delete the ones that vanished, and adjust the totals by the difference.

On a `MailLabelEntry` save or delete: the same, for the message's thread (its label views).

On a `MailLabel` **coming into or going out of existence** (its first save, or its delete; a sync
can also bring a deleted one back, `mail-private-email-service.md` §3.6 *Known limits*):
recompute every thread that names it. For a `FOLDER` that is rule 6, the listings moving between
the folder and Archive with nothing written to the mail; for a `LABEL` it is rule 5, the label's
chips and its view. ⚠ Not on every save: a rename or a reorder saves the label (and a reorder
renumbers its siblings), and neither changes whether it exists. This is the one scan the
maintainer makes, over digests.

**Deletes and arrival order:**
- `onDataDeleted` hands only a `DataId`, so the thread of a deleted message is read in
  `beforeDataDeleted`, while the row is still there (Fit keeps an attribution row for the same
  reason).
- An entry can arrive by sync before its message, and a message after its entries. So a message's
  save also reads its own entries (one point read per known label: the entry key is
  `messageId|labelId`), and an entry for a message with no digest is left for that save to find.

⚠⚠ **One transaction per thread.** `saveData` dispatches observers after releasing its lock, so
two saves to one thread can both read the old digest and one entry is lost. Read digest, write
listings, adjust totals: all inside one `database.transaction`.

⚠⚠ **Recompute the thread, never increment a count.** Sync re-delivers rows and an import can run
twice. Every write recomputes the thread's listings from its digest, so a re-delivered row changes
nothing: the `WorkoutRollupAttribution` lesson. Totals change only by the difference between a
thread's old and new listings. (The digest itself is still an accumulator, which is why the
transaction above matters.)

### 5.3 Building it for a store that has mail

`deriveIfStale()` on Control's start, as Fit's rollup does: when the index is empty or its stored
generation is behind the code's, scan the messages and entries once, projecting only the digest's
fields, and write the index **in slices, stamping the generation last**. ⚠ Not in one transaction
as Fit does: tens of thousands of messages would hold the store far past the iOS replica's 1 s
`HOLD_MAX` (`core-ordered-window-fusion.md` §6.1). ⚠ **The generation is the repair lever**: a derived view keeps what
past code wrote, so a fix to the maintainer does not fix rows already on disk until the
generation moves.

### 5.4 What the app reads

- **A folder:** `keysetPagingSource` with the cursor `latestAt` over
  `listings.filter { viewKind equalTo FOLDER }.filter { viewId equalTo F }.filter { latestAt.inRange(0, cursor + 1) }`
  `.sortByDescending { latestAt }.thenBy { rowKey }`: the shape Photos' feed pages with
  (`core-paging`). The window is inclusive and owns the ordering; ties at the cursor are
  `KeysetKey.skip`'s, so `K` stays one `Long`. ⚠ `thenBy`, ascending, for rule 9. The `mapper`
  turns one listing into one `MailConversation` with no second read.
  ⚠ **Fused is not O(folder).** A filtered window is one walk over every listing of every view
  (`core-ordered-window-fusion.md` §9.1, §9.6), and a change re-runs it. Listings are about
  threads × views per thread: far fewer and far thinner than the mailbox, but MR-0 measures the
  page and change cost on a Takeout-sized index rather than assume it. ⚠ That is why the
  listing carries the row: `keysetPagingSource`'s mapper is synchronous, so a page cannot fetch
  its threads after the window. Every rule in §3 holds because the maintainer built each row from
  its whole thread.
- **Android and desktop** collect it with `cachedIn(viewModelScope)` under the three reactivity
  guards of `core-paging-scroll-restoration.md`; **iOS** draws it through
  `TenshuPagingPresenter`, as `PhotosFeedBinding` does, and route-1 passes a `readContext` as
  Photos does. ⚠ A keyset first load waits for the change observer's subscribe confirmation, a
  round trip to Control (`PagingUtil`, `photos-app.md` §38): MR-2 checks it is not the new
  first-screen cost.
- **A label view:** the same read with `viewKind equalTo LABEL`. Starred is a label.
- **The sidebar:** `totals.select { … }.flow()`, whole: a few rows.
- **Row actions** (mark read or unread, delete, star, "Label as…", move): today they work over the
  view model's whole `messages` list (`MailboxViewModel.viewMessages` / `rowMessages`, and
  `MailActions.move` needs each message's folder, origin, draft state and labels). A listing does
  not carry those, so an action first reads **its thread**, summary fields only
  (`threadRows`' `threadId equalTo` read), then applies `MailActions` to that list.
  `labelsOnRow` becomes suspending.
- **Mark all as read:** the ids come from the view's listings' threads (their digests), not from
  `folder equalTo F`, which would miss a deleted folder's mail that Archive counts (rule 6).
- **The composer** watches its draft with a `messageId equalTo` read instead of `messages()`.
- **Names, search and an open conversation:** unchanged.

A change to one message then rewrites its thread's listings and the totals they moved; the open
page's source is invalidated and reloads a window from its refresh key: a window of listings
instead of the mailbox (§10.2 has how that came to be true).

### 5.5 Threat model and house rules

- The index is derived in Control from rows Control already holds, never synced, never sent to
  the relay. No asset in `docs/sync/threat-model.md` changes; no relay change; HR #1 untouched.
- **HR #9:** new types reshape nothing, so the baseline lists them as additions (two lines each,
  with their `/dataIdProvider`) and HR #9's clause does not force a bump
  (`core-schema-evolution.md`, *A new type, so no version moves*). ⚠ Bump anyway, once, with an
  empty step: an app that pages listings against a Control without the index would fail its first
  read, and the bump turns that into the announce gate's named refusal. The iOS/JS
  `PinnedServiceVersions` (one file both compile) moves with it.

## 6. What this does not fix

- `names()` reads the whole address book (bounded by contacts, not mail).
- Search still reads every body while a query stands. Its index is the other half of
  `mail-private-email-service.md` §3.9's "one piece of work", which places it in the Mail process;
  this doc does not move it to Control.
- A conversation opened from the list still reads its thread whole, which is right: a thread is
  what the user asked for.

## 7. Phases

| Phase | Work | Done when |
|---|---|---|
| **MR-0** | The probe at a realistic size on a phone, over Binder: open the Inbox of a Takeout-sized import; and, once MR-1 exists, a page and a change over a Takeout-sized index. | A number in §2 that includes IPC, and the index's own page and change cost. ⚠ Half done: §2.1 has the index's cost in-process on the JVM and on a phone (10k, 30k); Binder and a 100k phone run are owed (§2.2) |
| **MR-1** | `MailThreads`' rules move to `:mail-service`; the types; the maintainer (transactions, deletes, arrival order); `deriveIfStale` in slices; the version bump. | A test rebuilds the index from scratch after every write of a randomised script, in random arrival order, and compares it with the incremental one; sync re-delivery changes nothing; deleting and reviving a folder moves its mail to Archive and back, and a label its view |
| **MR-2** | The folder read on `keysetPagingSource`, on Android, desktop and iOS (`TenshuPagingPresenter`); row actions over their thread; the composer's draft read. | `MailThreadsTest`'s rules hold against the paged read; a change reloads a window of listings, never the mailbox; the scroll-restoration guards pass; the first page is not slower than today's first answer |
| **MR-3** | The sidebar totals and "Mark all as read". | Counts match a full recount in the randomised test |
| **MR-4** | Label views. | As MR-2, for labels and Starred |
| **MR-5** | One listings array per view (§11): a page walks and watches its own view only. | §11.5 |

⚠⚠ MR-1 must ship with the rebuild-and-compare test. An index that drifts from the mail lists a
message in no folder, which is a message the user cannot find: rule 7's failure, silently.

## 8. Decisions owed

- **D1: Keep rule 3 exact.** Settled 2026-12-16: yes, as Gmail does. A conversation's place in a
  folder is its newest message, borrowed ones included, which is what the index buys. The cheaper
  alternative, a filtered read ordered by the newest message *in the folder*, changes what the
  Inbox means and still cannot list a deleted folder's mail (§4).
- **D2: Paging 3, like every other paged listing.** Settled 2026-12-16. `MailboxViewModel` is
  shared with the iOS shell (`MailSurface.mailboxViewModel()`), but that is no reason against it:
  Photos, Drive and Control page shared view models (Photos with `keysetPagingSource`, Drive and
  Control positionally) and iOS draws them through
  `TenshuPagingPresenter`. A hand-rolled growing window would be the one listing that skips the
  scroll-restoration guards. The cost is the one in §5.1: a page is listing rows alone, so a
  listing carries what its row draws.
- **D3: Page size 20, first load 20.** Settled 2026-12-16: Drive's `LISTING_PAGING_CONFIG` shape,
  as Fit's history uses too. A mail row is a list row; 20 of them fill a phone screen about twice,
  and the next page is prefetched as soon as the first is drawn. ⚠ Not `defaultPagingConfig()`:
  it leaves Paging's default first load of three pages (60 rows), which Drive, Fit and Photos each
  turned off because a bigger first read only delays the first row (`photos-app.md` §38).

## 9. As built: MR-1 (2026-12-16)

The index exists in every runtime that calls `initMailService` (Control on Android and desktop, the
iOS route-1 runtime, the hub). No app reads it yet: the mailbox still reads every message (§1) until
MR-2.

⚠ **Not in a browser tab.** `MailPlugin` passes `threadIndex = false`: building the index at start
is background work a tab does not run (`NoBackgroundWorkInATabTest`, which names
`MailThreadIndexMaintainer` beside the Fit rollups'). The index is never synced, so in a tab
`listings` and `viewTotals` are empty and stay so. A web Mail would need its own answer, as web Fit
did (`fit-app.md` *Web scope*).

### 9.1 Where things are

| Piece | Where |
|---|---|
| The row rules, one copy | `MailThreadRules` in `:mail-service`, generic over `MailRowMessage` / `MailRowParty`. The app's `MailThreads` delegates `counted`, `countedInLabel`, `people`, `threadRow`, `draftRow`, `conversations` and `labelConversations` to it; `MailMessageSummary` and `MailPerson` implement the two interfaces, so neither moved and Swift sees the same types. `withoutUser`, `folders`, `tree` and `SIDEBAR` stay in the app: they are the screen's |
| The rows | `MailThreadIndex.kt` in `:mail-service`: `MailThreadDigest`, `MailListing`, `MailViewTotals`, `MailThreadIndexState`, none `Syncable`. Relations `threadDigests`, `listings`, `viewTotals` on `MailService`, not `maintained`; `listings` and `viewTotals` are on the client interface for MR-2 |
| The maintainer | `MailThreadIndexMaintainer` in `:mail-service-proxy` (`impl/`), installed by `initMailService` on the proxy's store-wide registry (`RELATION_MAINTENANCE`), with `deriveIfStale()` run there |
| The test §7 requires | `MailThreadIndexTest` |
| HR #9 | `MailService` v2, an empty step in `mailServiceCommonModule`; both baselines regenerated; `PinnedServiceVersions` at 2. v3 since §10.3 |

### 9.2 How the maintainer works

- **Every event rebuilds one thread from the store**, never increments: a `MailMessage` save
  re-reads that message (projected to the summary fields) and point-reads its entries for every
  label that exists (`STARRED` included); a `MailLabelEntry` save or delete does the same for the
  message it names; a `MailMessage` delete reads the message's thread in `beforeDataDeleted` and
  rebuilds it in `onDataDeleted`, both inside `deleteData`'s one transaction. Every other message
  of the thread comes from its digest. The thread's listings are then rebuilt with
  `MailThreadRules`, compared with the ones its digest records, and the differences written.
- **One `database.transaction` per thread**, and the array writes, the digest and the totals of
  that thread in it. A listing whose bytes did not change notifies nobody
  (`saveDataReportingChange`); a changed one is `notifyArrayMemberUpdated`, not removed and re-added.
- **Totals move by the difference** between the listings a thread's digest recorded (with each
  one's `unreadHere`) and its new ones. ⚠ A totals row whose `rows` reaches 0 is deleted.
- **The digest keeps the stored folder**, and only labels that exist. Whether a user folder exists
  is applied when the listings are built (`MailIndexMessage.listedIn`), so a folder's deletion
  rewrites no digest message.
- **Rows go straight to `sessionContext.database`**: no observer dispatch, no sync emission.
- ⚠⚠ **A label coming into or going out of existence is queued, not done in the event.** A delete
  and a sync arrival call observers inside their own transaction (`SessionContext.deleteData`,
  `SyncProcessor.resolveConflictAndSave`), where every affected thread's rebuild would join one hold.
  The event records the change in the state's `pendingLabels`, a fresh `labelId|token` per change,
  in the event's own transaction, so a kill cannot lose it. The queue is then worked off in the
  background, one transaction per thread, and only the tokens a pass saw are taken off: a change
  that lands mid-pass stays queued. A start works off what a killed process left.
- ⚠⚠ **One process builds at a time.** On iOS every first-party app's process runs the shared
  proxy graph and so a maintainer over the one App-Group store; two interleaved builds could list a
  thread twice and stamp the result current. The build claims the state with a run id and a 60 s
  lease (`buildRun`, `leaseUntilEpochMs`); every clear and build slice re-checks and renews it, and
  only the holder stamps the generation. A live lease is left alone; an expired one (its builder
  killed) is taken over, and a builder that was only suspended stops at its next slice. ⚠⚠ A
  process that left the build to a live lease **checks back once that lease has run out**
  (`buildThenDrain`, `LEASE_RECHECK_SLACK_MS` past it), and again for as long as a live builder
  keeps renewing it: a builder killed mid-build with a start inside its lease (an OOM in the first
  build, an iOS app swiped away and reopened) would otherwise leave the mailbox "not ready" until
  the proxy's next start.
- **Off the startup path.** The build and the queue run on the proxy's scope, never inside the
  proxy's initialisation, which must return before any app gets a session; a failure is logged and
  left for the next start (the stale generation or the queued token says what is owed), never
  thrown. Tests pass an inline runner (`initMailService(threadIndexWork = …)`).

### 9.3 Found while building it: where §5 was wrong or short

- ⚠⚠ **§5.1's "fingerprints and addresses only" would lose the internet sender's name.** The app
  names a party by the contact's name, *else the display name the message gave it*
  (`TenshuMailRepository.toPerson`), and an internet sender has only the second. So a listing
  stores parties as `MailParty` (role, fingerprint or address, **the message's display name**):
  still no contact name, so renaming a contact still rewrites no listing.
- ⚠⚠ **"Its first save" (§5.2) cannot be seen from `onDataSaved`.** An observer is handed the row
  after it is written, never whether one was there before. So `MailThreadIndexState` carries, beside
  the generation, the ids of the user folders and labels that existed when the index was last
  changed: a label save whose id is already in its set (a rename, a reorder, a re-delivery) changes
  nothing; one that is not (a create, a revival, a kind two devices minted differently) or a delete
  recomputes. The same sets are what a thread rebuild reads, so it needs no read of the labels.
- ⚠ **"The one scan, over digests" (§5.2) is not enough for a label coming into existence.** An
  entry for a label that did not exist was never read into any digest (its message's point reads
  only cover labels that exist). So a label's arrival also scans the entries for that label and
  re-reads their messages. That is how an entry that arrived before its label is found; the test
  breaks without it (§9.4, M8). Two scans, both only when a label comes or goes.
- ⚠ **A derive in slices needs events held off while it clears (§5.3).** A maintainer event between
  two clearing slices could leave a listing the next slice deletes but its digest still names. So
  the state reads `CLEARING` (-1) while the old rows go, and events change nothing then; the labels
  are read and the state stamped `BUILDING` (0) in one transaction; then the messages are scanned
  (two fields) and each slice of 200 threads rebuilt from the store. From `BUILDING` on, events are
  kept: they and the slices both rebuild a thread from the store, so either order ends the same.
  The generation is stamped last; a process killed part way rebuilds on the next start.
- **A message's thread is taken to be fixed.** `threadId` is set when a message is first written and
  no writer changes it; a re-read that finds a message in another thread drops it from the old
  digest, but nothing then adds it to the new one until its next save.
- §3.9 of `mail-private-email-service.md` says Sent and Trash rows stand for their own messages;
  the code (and rule 2 here) has Spam too. The code is right: `MailThreadRules.OWN_MESSAGES_ONLY`.

### 9.4 Verified

- `MailThreadIndexTest`: eight seeds × 120 steps of a random script (saves, moves, read flags,
  deletes, entries applied, removed and deleted, entries for messages not stored yet, labels and
  folders created, renamed, reordered, deleted and revived, one id saved as both kinds, messages
  in deleted user folders and in a folder this version does not know), each step's writes
  **shuffled** and saved as `USER` or `SYNC_INGEST` at random on one proxy. After every step that
  proxy's kept index equals a second proxy's rebuilt from scratch (same writes in order, then
  `rebuildMailThreadIndex`), and both equal `MailThreadRules` read over every stored message, totals
  counted as the sidebar counts. Every seventh step re-delivers a stored row and asserts the index
  did not move. Each relation is checked to list every row once. Plus four named cases: a folder
  deleted and revived, a label's view coming and going with an entry that came first, a reply in
  Sent ordering the Inbox row and its delete undoing that, and a store with mail but no index built
  on start. Since review: a stale generation rebuilt and a current one not, a live lease left
  alone and an expired one taken over, a build whose claim is stolen never stamping, events
  dropped while clearing and kept while building, and a queued label change surviving a kill.
  Each of those seven rules was broken alone and its test went red.
- **Mutation check**, each rule broken alone; the randomised test went red for every one:
  M1 digest keeps gone labels; M2 a label's arrival recomputes nothing; M3 an empty view keeps its
  totals row; M4 a message save does not read its entries; M5 a delete does not read its thread
  first; M6 totals incremented, old listings never subtracted; M7 rows arriving by sync ignored;
  M8 a label's arrival does not scan its entries; M9 a vanished listing left behind.
- `MailThreadsTest`, `MailLabelThreadsTest` and `MailLabelsAppTest` unchanged and green on the moved
  rules.
- ⚠ **Not verified:** any device, and true concurrency: two builders are exercised by turns
  (a claim stolen between slices), not in parallel threads. The iOS lane compiles (the quick gate
  on macOS).

### 9.5 Owed, for MR-0 to measure

MR-0 measured both bullets in-process on the JVM (§2.1); the iOS replica and a phone are still owed.

- ⚠ **Whole-relation scans run under the store's lock.** ⚠ *Stale* (§2.1): relation reads page
  across lock holds (`DatabaseImpl.readArrayWindow`), so no scan is one hold; the first build's
  longest hold at 100k was 229 ms on the JVM, and the rest of this bullet stands only as the
  iOS replica's open question. `getArrayData` materialises eagerly under
  the lock (`Database.getArrayData`), so a queued label reads every digest, and a label coming reads
  every entry, in one hold each, now in the background rather than in the event; the derive's
  message scan is one hold too, as Fit's is.
  Fine at today's sizes; on a Takeout-sized index on the iOS replica it may pass the 1 s
  `HOLD_MAX`. If MR-0 shows it does, scan by window (`getArrayDataWindow`) and tolerate the shift a
  concurrent delete causes by re-checking the label sets afterwards.
- **An import pays the index per message**: each new listing is an `addAllToArray` of one, a rewrite
  of the listings array, as the generic relation maintainer already pays for `messages`. MR-0's
  Takeout-sized import measures what it adds. *Measured, JVM in-process (§2.1):* the maintainer's
  share of one saved message is ~1.5 ms at every size; the import operation's own cost per message
  at size is the Binder run's to time (§2.2, B).

## 10. As built: MR-2 (2026-12-17)

`MailboxViewModel` no longer calls `messages()`, `labelEntries` or any whole-mailbox read: the
folder or label on screen is `listings` a page at a time, and the sidebar is `viewTotals`. A test
hands the view model a repository whose `messages()` throws, and every paged test passes over it
(§10.4). So MR-3's sidebar totals and MR-4's label views shipped here too. Splitting them out would
have meant keeping the whole-mailbox read alive just for them.

### 10.1 Where things are

- **Read:** `TenshuMailRepository.conversationsPaged(folder, label, readContext)` is
  `keysetPagingSource` over `MailService.listings`, with `MAILBOX_PAGING_CONFIG`
  (20 / 20, placeholders off: D3) and the window `mailboxWindow`. `viewTotals()` reads the
  totals whole. `Entity<MailListing>.toConversation()` is the synchronous mapper.
- **View model:** `MailboxViewModel.conversations` is the view's `flatMapLatest` then
  `cachedIn(viewModelScope)`. Names (`MailThreads.named`) and the user's own addresses
  (`withoutUser`) are mapped **after** `cachedIn`, so a renamed contact never rebuilds a `Pager`.
  `MailboxUiState.loading` now means "totals not answered"; the rows' own state is Paging's.
- **Sidebar:** `MailThreads.foldersFromTotals`, the same list `folders` made from every message,
  rule 7 included.
- **Compose** (Android, desktop): `collectAsLazyPagingItems()` in `MailScreen`, rows keyed by
  `MailConversation.key`. An empty list is "Nothing here" only once refresh is `NotLoading`. A
  refresh `Error` shows `mail_list_failed` and a retry, never an empty folder.
- **iOS:** `MailboxListBinding` (in `mail-shared-logic`) wraps a private `TenshuPagingPresenter`
  and gives Swift `rows`, a `MailListStatus` and `touch(index)`. Swift sees no paging type.
  `MailSurface.mailboxViewModel()` passes `pagingReadContext = Dispatchers.Default`, as Photos'
  route-1 reads do. `MailboxScreen.swift` calls `touch(index:)` from each row's `onAppear`.
- **Row actions** (read, unread, star, label, move, archive, trash, delete for good) read their
  thread at tap (`threadMessages`: `threadId equalTo`, summary fields, placed as `messages()`
  places them), then run `MailActions` as before. A thread that cannot be read answers
  `UNEXPECTED` and nothing is written. `toggleStar`, `labelsOnRow` and `labelAs` now take the
  row's `threadId`.
- **Mark all as read** reads the view's unread messages at tap (`unreadInView`: `read equalTo
  false`, placed, then the same folder or label rule as the rows). §5.4 asked for the listings'
  digests, but a listing does not carry its message ids. This read ships only unread messages.
  It still walks every message in Control, but only on a tap, never on open.
- **The composer** follows its draft with `watchMessage(messageId)` (`messageId equalTo`).

### 10.2 Where §5 was wrong or short

- ⚠⚠ **A change did not reload "from its refresh key", and now does** (fixed 2026-12-17 in
  `:core-paging`). §5.4's last paragraph assumed it would. `keysetPagingSource` built a **new**
  `Pager` for each settled change, and a new `Pager` starts at the head; the refresh key only
  re-anchors an invalidation inside one `Pager`. So a change re-read the newest 20 listings and the
  reader walked back down.
  ⚠⚠ **And the change need not be in the open view.** `changes()` signals on any write to a
  relation the chain reads, filtered or not: mail arriving in Spam or a read flag set in Archive
  reloaded the open Inbox, and took a reader 120 rows deep back to the newest 20. Filtering the
  receiver does not help (tried, the reset stayed). The fix is in `:core-paging`, not in Mail:
  `keysetPagingSource` now keeps one `Pager` and **invalidates** its source per settled change, so
  the reload re-opens at the reader's place (`getRefreshKey`: the rank where the anchor page began,
  since Mail has no placeholders). ⚠⚠ **By rank, never by the old page's cursor.** A reload is a new
  generation over a changed list, and the cursor's tie skip and the refreshed page's positional
  `prevKey` are both of the OLD list: one conversation archived above a deep reader made the prepend
  re-serve a row (a duplicate `MailConversation.key`, which `MailScreen`'s `LazyColumn` throws on),
  and mail arriving at the head skipped the row above the reader. A rank is read entirely in the new
  list, so the generation's pages agree; the reader's row may sit a row or two off, still loaded. A
  rank past a shrunk list's end re-opens at its end. ⚠ It is still one reload per write anywhere in
  `listings`, now one seek to the reader's rank (`O(rank)`) rather than 20 rows at the head. Telling which writes touch
  the view would need Control to evaluate the chain per write, which a signal-only stream exists not
  to do. (⚠ Since §11 a write in another view reloads nothing at all; the Spam-reload test that
  pinned this is gone, replaced by `mail_arriving_in_spam_does_not_reload_the_open_inbox`.) Pinned here by
  `a_change_reloads_one_window_where_the_reader_is`, the exact-list pair
  `a_conversation_archived_above_a_deep_reader_leaves_every_row_once` and
  `mail_arriving_while_a_reader_is_deep_leaves_every_row_once`, and in `:core-paging` by
  `KeysetListingKeepsItsPlaceTest`.
- ⚠⚠ **A row action acts in the view its row was drawn in**, not the view selected
  (`MailboxViewModel.shownView`). After a folder switch the list keeps drawing the old folder's
  rows until the new folder's first page arrives, and "Delete forever" on one of them must not
  delete the thread's messages in the new folder. Pinned by
  `a_row_still_drawn_after_a_folder_switch_is_acted_on_in_the_folder_it_was_drawn_in`.
- **The window starts at `Long.MIN_VALUE`, not 0.** An imported message can be dated before 1970,
  and a window from 0 would never list it.
- **Contacts are still read whole**, to name rows (§6's first bullet). The brief for this phase
  said the mailbox should stop reading every contact. That holds for messages, labels and entries,
  but not for the address book, which is bounded by contacts rather than mail. A listing stores
  only the message's own display names (§9.3), so naming needs the contacts somewhere.
- **A folder this version does not know must be system-shaped** (`MailFolder.isSystemShaped`) to be
  listed as itself. Any other id is a deleted user folder, listed under Archive (`listedAs`). Both
  readings agree (§10.4), but a test that writes `"Receipts"` gets Archive, not a new folder.
- **A static `PagingData.from(list)` reports no load state**, so `LazyPagingItems` stays on its
  initial refresh `Loading` forever. The desktop UI test fake therefore pages through a real
  `Pager`. A fake that does not would show "Loading" where the app shows "Nothing here".

### 10.3 While the index is being built (2026-12-17)

⚠⚠ **Not built is never empty.** On a store that had mail before MR-1, the index is built once in
the background (§5.3, §9.2), and until the build stamps its generation `listings` and `viewTotals`
hold only what it has reached. MR-2 as merged showed that as "Nothing here" and no counts: a
mailbox full of mail reported as empty. It now reads the build's state and says so.

- **The read.** `MailService.threadIndexState`, a relation whose one member is the
  `MailThreadIndexState` row the maintainer already kept (§9.2). Not `maintained`, as the other
  index relations; the maintainer's `writeState` keeps the row listed (remove, then add, as
  `writePreviewBackfillStatus` does: `addToArray` appends, so adding a listed row would list it
  twice). ⚠ A state an MR-1 maintainer saved is in no relation, so `deriveIfStale` rewrites a
  current state (or one another process holds) unchanged on every start: without that, a store
  built by MR-1 would never be listed and its mailbox would wait for a build that finished.
  The app reads only `generation` and `leaseUntilEpochMs` (`TenshuMailRepository.threadIndexState`).
- **HR #9.** `MailService` **v4** with an empty step (v3 was taken by accounts at other providers,
  `mail-private-email-service.md` §3.11, which landed first): the state row's shape did not move, so no
  composite is reshaped: the shape baseline changes only by the version, and the property-kind
  baseline gains the relation's one line. The bump is for the announce
  gate, as v2's was: an app that reads the relation is refused by name by a Control without it,
  rather than told "no state" for ever. `PinnedServiceVersions` at 4.
- **The rule** (`MailIndexReadiness`, in `:mail-shared-logic`). `READY` once a generation above 0
  is stamped. Otherwise `PREPARING` until the build's lease (`leaseUntilEpochMs`, renewed by every
  slice, §9.2) runs out, or, with no state row at all, until `NO_STATE_GRACE_MS` (60 s, the lease's
  length) after the mailbox first asked: a Control with the index claims a build at its start, so
  absence is normally the moment before the claim. Past that with nothing new, `STALLED`.
  ⚠⚠ The grace runs from the moment the mailbox **asked**, not from a first answer (the read
  starts as "no state row"): a read that never answers (Control unreachable, or refusing
  `threadIndexState` by name) would otherwise never start the timer and spin for ever.
  ⚠ Superseded in part by §11.6: a generation **below** the app's `MailThreadIndex.GENERATION`
  now reads as no state, because its rows are not where this version reads them. That cannot wait
  for ever: it runs into the no-state grace and reads `STALLED`, and an app a generation ahead of
  its Control is refused at connect anyway, since every generation bump so far came with a service
  version bump. A rebuild for a new generation goes back through `CLEARING`.
- **What the mailbox shows** (`MailboxUiState.index`, `mailShown`, `mailIncomplete`):
  - `PREPARING`: "Getting your mail ready…" in place of the rows, whatever the rows say, and the
    sidebar's counts **withheld** (`render` builds the folders from no totals, "Mark all as read"
    is hidden) with "Counting your mail…" over the folders. ⚠ Withheld, not zero: a count of
    nothing next to a folder of mail is the same lie as "Nothing here".
  - `STALLED`: "Your mail is not ready yet", why, and **Show mail so far**
    (`MailboxViewModel.showMailSoFar`), which shows the rows and counts the index holds under
    "Some mail may be missing here…". A running Control (on iOS route-1, the app's own runtime)
    checks back once the lease has run out, takes it over and builds again (§9.2), as does its
    next start; once that build is stamped the mailbox is whole and the note goes, with no action
    from the user.
  - `READY`: as MR-2. An empty folder is "Nothing here" only now.
- **Where.** Compose `MailScreen.ConversationList` checks the index before the rows' other
  outcomes, ⚠⚠ but after a failed first page: "could not be read" is said over any index state,
  because "getting your mail ready" over a read that cannot succeed spins for ever. `MailboxListBinding.status` gains `PREPARING` and `NOT_READY`, ahead of the rows'
  own, so iOS gets the same rule from the same state; `MailboxScreen.swift` draws both and the
  incomplete note, and its folder menu says "Counting your mail…". `NotConnectedMailRepository`
  answers built: its empty mailbox is explained by the not-connected screen, and a build "under
  way" there would be a Control that is not there.
- **What a build that fails looks like.** The maintainer logs and leaves the state behind
  (§9.2), its lease stops being renewed, and 60 s later the mailbox reads `STALLED`. Nothing in
  the app restarts the build: there is no operation for it, and adding one would be the second
  writer of a state that has one. ⚠ So a build that fails every time leaves the user on "Show mail
  so far" for good, a partial mailbox said to be partial, until a fix moves the generation.
- **Tests** (`MailPagedListingTest`, over a real proxy): the build held back
  (`MailTestWorld.user(threadIndexWork = …)`), the mailbox says `PREPARING` with counts withheld,
  then shows its rows once the held build runs; an empty folder of a built index is `EMPTY`; a
  lease renewed keeps `PREPARING`, a lease run out gives `NOT_READY`, Show mail so far shows the
  rows and counts said to be incomplete, and a later stamp makes them whole; no state row at all
  is `NOT_READY` after the grace. `MailboxViewModel` takes a `MailClock`, so a lease runs out on the
  test's word. In `:mail-service-proxy`, `MailThreadIndexTest` checks the state is the relation's one
  member at every stage of a build and that a store whose state is in no relation is listed on start.
  Compose: `MailScreenTest` shows "Getting your mail ready…", not "Nothing here", then "Nothing
  here" once built, and Show mail so far.
- **Mutation check**, each rule broken alone, and each test named went red:
  - M1, the binding's two index states removed: the build, stall and no-build tests.
  - M2, the lease ignored (a build never stops): the stall and no-build tests.
  - M3, the counts read from a partial index: the stall test.
  - M4, the state saved but not listed: the relation test, the build test and the empty-folder test.
  - M5, a current state not relisted on start: the relation test.
  - M6, generation 0 taken as built: the stall test.
  - M7, the index never ready: the build, empty-folder and stall tests.
  - M8, `ConversationList`'s two index branches removed: both `MailScreenTest` cases.
  - M9, a start that left the build to a live lease never checking back: `MailThreadIndexTest`'s
    takeover test.
  - M10, the grace armed on the first answer, not the ask: the never-answering read test.
  - M11, a failed first page below `PREPARING` in the binding: the failed-first-page test.

**How long the user reads "Getting your mail ready":** the first build. *Measured, JVM in-process
(§2.1):* about 1 s at 10k, 2.6 s at 30k and 10 s at 100k; on an emulator 1.7 s at 10k; ⚠ on a phone 4 s at
10k, 15 s at 30k and about a minute at 100k (an upper bound, §2.1).

**Still owed:** search and an open conversation read as before (§6).

### 10.4 Verified

- `MailPagedListingTest` (common, over a real proxy with the maintainer installed):
  - Every rule case `MailThreadsTest` names is written as stored messages: a reply in Sent, drafts,
    Trash, unread elsewhere, ties at one time, an unknown folder, an attachment, Archive, a user
    folder, a deleted user folder, a label on one message, Starred, and a label on mail in Spam and
    Trash. Every folder and label view, read to its end through Paging, equals
    `MailThreads.conversations` / `labelConversations` over `messages()`.
  - The sidebar from the totals equals `MailThreads.folders` over every message.
  - 45 conversations page in as 20, 40, then 45, in rule order.
  - A message arriving while the folder is open moves its row to the top (the reactivity guard).
  - A change reloads 20 rows, not 60, at the reader's place; mail arriving in Spam leaves a
    reader on the Inbox's last row there (§10.2).
  - After that reload, scrolled back to the head, every row is there once: a conversation archived
    above a deep reader, and mail arriving while they are deep (§10.2).
  - Coming back to the mailbox after the shell stopped collecting keeps the 40 rows already
    loaded (the round trip, G3).
  - Every view-model test uses a repository whose `messages()` throws.
- **Mutation check**, each rule broken alone, and each test named went red:
  - M1, the window's tie-break flipped: the rules test.
  - M2, a first load of 60: the paging, reload and round-trip tests.
  - M3, `cachedIn` removed: the round trip alone.
  - M4, unknown folders dropped from `foldersFromTotals`: the sidebar test.
  - M5, the view model reading `messages()`: all four view-model tests.
  - M6, the view taking only its first generation: the arrival and reload tests.
- The three scroll-restoration guards (`FilesPagingReactivityUiTest`, `HistoryFeedReactivityTest`,
  `EventsFeedReactivityUiTest`) pass.
- `mail-shared-logic` `jvmTest` 118/118, `mail-shared-ui` `desktopTest` 73/73. `MailAppTest` and
  `MailLabelsAppTest` now read rows through `MailboxListBinding`.
- No stored or wire shape changed. The app only reads rows MR-1 added, and MR-1 already moved
  `:mail-service` to version 2 (§5.5), so HR #9 asks for nothing here. (§10.3 then moved it to 3.)

### 10.5 Not verified

- **The iOS lane and Swift: verified for MR-2.** `./gradlew iosKotlinCheck` and
  `scripts/ios-smoke.sh --build-only mail` were run on macOS on 2026-12-17, before MR-2 merged,
  and both passed. §10.3's changes to `MailboxListBinding`, `MailSurface` and
  `MailboxScreen.swift`, written in a Linux container, were then checked on macOS the same day: the
  iOS compile lane and `scripts/ios-smoke.sh --build-only mail` both passed.
- ⚠ **The first page on a phone.** §7's "not slower than today's first answer" cannot be measured
  in the cloud. That includes the keyset first load waiting for the observer's subscribe round
  trip (§5.4). In-process on a phone (§2.1) the first page is about 3× faster than the old first
  answer at 10k and 30k; over Binder, with the round trip, it is still owed (run B, §2.2).
- The Android smoke gate (`scripts/android-smoke.sh`) passed for §10.3 on an API 37 emulator on
  2026-12-17, the nine apps admitted with Mail at v4. It launches the apps; it does not open a
  mailbox mid-build, so "Getting your mail ready" has been seen only in tests.


## 11. A page reads only its own view (MR-5, proposed and built 2026-12-18)

**Why.** MR-0 on a phone (§2.1): a 20-row page costs what the whole index costs (0.8 s at 10k,
2.7 s at 30k), and every write anywhere in `listings` reloads the open page at that cost, a read
flag in Spam included (1.6 s at 30k). Both come from one fact: **every view's listings live in one
flat relation.** The fused window (`core-ordered-window-fusion.md` §9) walks the whole array to
find one view's rows, and the change stream watches the whole array, so it cannot tell views
apart (§10.2).

**The fix: one array per view.** The rows do not change; where they are kept does. This is
Drive's shape: a folder's page walks that folder's `files`, never the drive, and an upload into
another folder signals nothing to it (`drive-sorted-folder-paging.md` §10.6).

### 11.1 The shape

- **`MailView`**, a new local row type, one per view, keyed `viewKind|viewId` (`MailViewTotals.keyOf`).
  It has its key, kind and id, and one **list field, `listings`**: an array keyed
  `EntityFieldDataId(view, MailView.Field.LISTINGS)`, as a Drive folder's `files` are. Its members are today's
  `MailListing` rows, unchanged. The flat `LISTINGS` relation goes away.
- ⚠⚠ **A view row is never rewritten and never deleted.** The build makes every system
  folder's, user folder's and label's up front, a label coming into existence makes its own, and a
  view's first listing makes it if nothing did; it then stays, even empty. The `views` relation is
  what a page's key lookup reads
  (§11.2), so any write to a view row would reload every open page again: the defect this fixes.
  The counts stay on `MailViewTotals`, a separate relation that only the sidebar reads; a view
  with no rows still loses its totals row (§5.1), so the sidebar is unchanged. A new view (a new
  label, a first message in a folder) does signal every open page once: rare, and correct.
- **The maintainer** writes a thread's listings into each view's own array instead of the flat
  one: the same `Writes` batches, grouped by view, in the same per-thread transaction. Creating a
  missing view row joins that transaction. Nothing else in §5.2 changes: the rules, the digest,
  recompute-never-increment.

### 11.2 The read

```kotlin
mail.views
    .search { key equalTo MailViewTotals.keyOf(kind, view) }    // ⚠ not `find`: §11.6
    .ifEmptyError()
    .let { (it as Data as MailView).listings }                    // a plain row, typed as an entity
    .keysetPagingSource(
        window = { list, before -> list.filter { latestAt.inRange(Long.MIN_VALUE, before + 1) }
            .sortByDescending { latestAt }.thenBy { rowKey } },
        …                                  // mapper, cursor, config, projection as today (§10.1)
    )
```

The two `viewKind` / `viewId` filters leave the window. The walk is the view's own array, and the
change stream records exactly that array (`core-ordered-window-fusion.md` §9.3: the observer
records the arrays the walk reads), plus the `views` relation that `find` reads, which §11.1 keeps
quiet.

### 11.3 What it buys, and what it does not

- **A change reloads only the pages it lands in.** A read flag in Spam no longer touches the open
  Inbox; mail arriving in the Inbox reloads the Inbox, at the Inbox's cost.
- **A page costs its view, not the mailbox.** The Inbox, Sent and the labels get much cheaper.
  ⚠ **Archive does not**: in a Takeout mailbox it holds most of the mail (about half the
  messages in the 100k seed), so its page stays near today's cost. O(page) needs an ordered index
  in the store, `core-ordered-window-fusion.md`'s F3, which is core work for every app, not
  Mail's. MR-5 measures Archive before anyone decides that.
- **Not the first build** (15 s at 30k on a phone, §2.1). That is the digest scan and the writes;
  writing into per-view arrays does not change how many rows it writes. It is its own problem.

### 11.4 Must be checked first (MR-5a, a spike before the build)

1. ⚠⚠ **That `find { … }.listings` reaches the fused window at all.** Fusion's gate wants a raw
   `ArrayDatabaseReference` with an empty stack (§9.1). Drive reaches one through `navigateTo`,
   and the shared-folder read through a dedicated op (`ListSharedFolder`). If `find` then a
   property access leaves a stack behind, the page falls back to a full materialise, which is
   worse than today. The fallback design is a Mail op, `viewListings(kind, view)`, returning the
   view's array reference, as `ListSharedFolder` does.
2. ⚠⚠ **That a write into a view's array does not signal the `views` relation.** Drive's evidence
   says it does not (an upload into a subfolder signals only observers that read that subfolder's
   array, `drive-sorted-folder-paging.md` §10.6), but Mail's maintainer writes with
   `addAllToArray` / `notifyArrayMemberUpdated`, not Drive's path. A test: a page open on the
   Inbox, a read flag in Spam, no reload.
3. That `keysetPagingSource`'s rank-based refresh (§10.2) is untouched: it is, since the window
   still owns the order, but the five paging tests named in §10.2 must stay green unchanged.

### 11.5 House rules and phases

- **HR #9:** a new row type and a removed relation are a reshape. `:mail-service` 6 → 7 with an
  empty migration step (planned as 4 → 5; accounts took 5 and 6 first), and the index generation moves, so `deriveIfStale` clears the old flat
  listings and rebuilds into per-view arrays on first start (§5.3; the "Getting your mail ready"
  state covers it, §10.3). The baselines regenerate. A Mail app on 5 against a Control on 4 is
  fenced at connect, as every bump is.
- **Threat model:** nothing new. Local, derived, never synced, as §5.5.
- **MR-5a:** the spike in §11.4, as a failing-then-passing test pair in `mail-service-proxy`.
- **MR-5b:** the shape, the maintainer, the read, the bump. Done when MR-1's rebuild-and-compare
  test passes over per-view arrays, §11.4's no-reload test passes, and the bench's
  `change.readFlagInSpam.pageReload` reports **no reload** where it reports one today.
- **MR-5c:** the phone again (§2.2, run A at 10k and 30k): Inbox and Archive first page, and the
  Inbox reload after an Inbox change. That decides whether F3 is worth asking core for.

### 11.6 As built (MR-5a and MR-5b, 2026-12-18)

- **Where things are.** `MailView` and its id provider in `MailThreadIndex.kt`; DTO, request
  object and provider impl beside `MailViewTotals`' in `:mail-service-common`; the `views`
  relation in `MailService` (version 7, an empty migration step from 6; versions 5 and 6 went to accounts at other providers). The maintainer files each
  listing under `EntityFieldDataId(MailView(key), MailView.Field.LISTINGS)` (`viewListings`) and
  makes a missing view row in the same transaction (`ensureViews`); the build makes every system
  folder's, user folder's, label's and Starred's view up front, and a label coming into existence
  makes its own. `GENERATION` is 2.
- **Clearing a store from before MR-5.** The build clears the old flat relation by its id
  (`LEGACY_LISTINGS_RELATION`, no longer in the schema) and every view's own array; the view rows
  stay. Pinned by `aStoreWithTheFlatListingsOfGenerationOneIsClearedAndRebuiltPerView`, which went
  red with that clear removed.
- **§11.4 item 1, answered: the read is `search`, not `find`.** `find`'s client request is refused
  at dispatch (`unknown-parameter`) for any caller, so it is not usable at all from an app today.
  `search { key equalTo … }` takes Control's key fast path (`SearchByKeyFastPath`, one point read),
  and its answer's `listings` field is the view's array reference, which the fused window takes as
  a raw receiver, as Drive's `navigateTo(…).files` does. ⚠ `search` types its answer
  `Entity<MailView>`, but a view is a plain row and the client holds a `MailView` request object,
  so the repository casts; an `Entity` accessor fails at run time with a `ClassCastException`.
- **§11.4 item 2, answered: a write in another view reloads nothing.**
  `mail_arriving_in_spam_does_not_reload_the_open_inbox` (a Spam arrival and an Archive arrival
  beside a reader 60 rows deep in the Inbox, then 2 s of real time) was red before the change (the
  Inbox reloaded to 20 rows) and is green after it.
- ⚠⚠ **A view with no row is empty, not failed** (found while building). A deleted folder's id,
  or any view before the first build, has no `MailView` row, and a page over a missing row fails.
  The repository therefore opens the page only once the view's key is seen in `views` (a read of
  the key field alone, answered once and quiet after, because view rows are never rewritten), and
  shows an empty list with nothing to load until then. A failed `views` read opens the page anyway,
  so a failure still reads as failed (§10.3's ordering), never as an empty folder.
- ⚠⚠ **A state an older generation stamped reads as no state** (found in review). After the
  update an older store's state says generation 1, which read as built, while its views have no row:
  every folder read "empty" until Control claimed the rebuild, and with the old lease long gone it
  would then have read as a build that stopped. `threadIndexState()` now maps a generation from 1
  below `MailThreadIndex.GENERATION` to `null`, the moment before a claim, with its grace. Pinned by
  `a_state_an_older_generation_stamped_is_not_ready_and_not_stalled`.
- **What a page and a change cost now:** §11.7.

### 11.7 Measured: MR-5c on the phone (2026-12-19)

Run A (§2.2), the same phone and harness as §2.1 (OnePlus CPH2581, Android 16, 512 MB test heap,
debuggable test APK), master with MR-5, median of 3, ms. Before = §2.1's row, 2026-12-18.

| Metric | 10k before | 10k after | 30k before | 30k after |
|---|---|---|---|---|
| First page, Inbox (828 / 2,185 messages) | 817 | 188 | 2,735 | 300 |
| First page, Archive (4,562 / 14,115) | ≈ Inbox | 507 | ≈ Inbox | 1,153 |
| First page, a label | ≈ Inbox | 60 | ≈ Inbox | 128 |
| Inbox reload after a read flag in the Inbox | 758 | 599 | 1,564 | 756 |
| Inbox reload after a read flag in Spam | reloaded | none | 1,564 | none |
| First build | 4,236 | 4,413 | 15,086 | 15,291 |
| Totals | 12.5 | 8.1 | 11.4 | 4.8 |

- **A page costs its view.** The Inbox is 4× cheaper at 10k and 9× at 30k, and a label page is
  near-free. Archive still walks its whole array: 1.2 s at 30k for a view holding half the mail, so
  about 4 s at 100k if it stays linear. That is the case for `core-ordered-window-fusion.md`'s F3,
  worth asking core for before a 100k mailbox is a real user's, not before.
- ⚠ **A reload's floor is the paging debounce, not the index.** An Inbox reload is
  `INVALIDATION_COOLDOWN_MS` (400 ms, `PagingUtil.kt`: a burst of writes is one reload) plus the
  view's read: 599 ≈ 400 + 188 at 10k, 756 ≈ 400 + 300 at 30k. The maintainer's share is 25–50 ms.
  Making reloads faster means shortening that debounce, which every paged list shares.
- **A change elsewhere costs the open page nothing:** a read flag in Spam maps no row at either size.
- **The first build did not move**, as §11.3 said: 4.4 s at 10k, 15.3 s at 30k.
- **A label on the 200-message thread** still costs about 2.4 s of maintainer time at both sizes
  (it rewrites the thread's listings in every view it enters); the page's reload after it is the
  ordinary 0.7–0.8 s.

