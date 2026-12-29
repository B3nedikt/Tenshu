# Calendar on Android: the Calendar app holds and posts its reminders

**Status:** v0.2 (2026-12-26). **P0 to P3 built** (as-built: `calendar-app.md` §4.8 to §4.11,
and §12.5 to §12.7 here for where the code differs from §12.3 and §12.4). On Android the
Calendar app now holds and posts its reminders. **The device check was run on an emulator**
(§7.1), and so were P2 (§12.6) and P3 (§12.7). **P4's device pass is run**: a phone (§7.2) and the emulator
cases left over (§7.3). It found a reminder nobody shows once Calendar has confirmed and
can no longer post, which is accepted as it stands (§7.3). The texts §10 lists are corrected.
**P0 to P4 are done.** Supersedes `calendar-app.md` §4.4 and
its Q6 answer if accepted. §7's list is from documentation and memory; §7.1 is what a run showed. v0.2 follows an independent review of v0.1, which
found the signal's permission could not work between Play builds, several ways to post twice or
not at all, and a phase order that shipped a double-post window. §4.1 (signal), §4.3 (lease),
§4.4 (ledger), §4.5 (daily re-plan) and §10 are where it changed.

**Scope:** Android only. iOS and macOS already hand their reminders to the OS
(`calendar-app.md` §4.6) and do not change. Routines keep Control's punctual alarm and do not
change either.

---

## 1. The problem

On Android a calendar reminder is planned, armed and posted by **Control**
(`ReminderArmer`, `PunctualAlarmScheduler`, `DeliverDueRemindersImplementation`). That put the
alarm in the one app that cannot ask for it well:

- **The permission is in the wrong app.** `USE_EXACT_ALARM` is granted at install with no prompt,
  and Play reserves it for apps whose core function is alarms or calendars. Calendar is that app.
  Control is not, so it declares `SCHEDULE_EXACT_ALARM`, which is off by default for a new install
  on current Android and is granted on a system settings page, not in a dialog.
- **The ask for it was never built.** `ExactAlarmPermission` exists in `:app-notify` and has no
  caller. It also targets the calling app's own package, so called from Calendar it would open
  the wrong page.
- **So a fresh install gets inexact reminders, silently.** On the 2026-12-26 emulator run
  (`calendar-app.md` §4.7) an inexact alarm was delivered six minutes late, and
  `ReminderDrainCalculator.DEFAULT_CATCH_UP` is five minutes, so nothing was posted at all.
- **The notification belongs to Control.** Its channel, its on/off switch and its
  `POST_NOTIFICATIONS` grant sit under Control in system settings. A user who wants calendar
  reminders quieter has to know to look there.

What already works and stays: a tap opens Calendar (`AppAlert.targetApp`), Snooze and Dismiss
write a `ReminderState` without opening anything (`ReminderActionHandler`), and a dropped alarm is
set again after a reboot or a force-stop (`calendar-app.md` §4.7).

## 2. The idea in one paragraph

The reminder architecture already has two sides, made into types: a `NotificationPresenter` that
can only post now, and a `SchedulingNotificationPresenter` that takes the whole forward set and
holds it (`replaceScheduled`). Apple platforms are on the second side because the OS holds the
schedule. **Android moves to the second side too, with the Calendar app as the holder**: Control
keeps planning, Calendar keeps the next alerts as its own exact alarms and posts them itself.
Control's existing wake stays armed as the fallback and posts whatever Calendar does not currently
hold under a confirmed, unexpired lease.

## 3. Who does what

| Step | Today | Proposed |
|---|---|---|
| Decide what is due and when (`ReminderPlanner`) | Control | Control, unchanged |
| See a change that needs a re-plan (`ReminderRearmObserver`) | Control | Control, unchanged |
| Hold the wake | Control, one alarm for the next reminder | Calendar, one exact alarm per held alert. Control keeps its one alarm as the fallback |
| Post the notification | Control | Calendar. Control only for what Calendar does not hold |
| Snooze and Dismiss | Control's receiver, direct write | Calendar's receiver, through one new op that runs the same handler |
| Exact-alarm permission | `SCHEDULE_EXACT_ALARM` in Control, user-granted | `USE_EXACT_ALARM` in Calendar, granted at install (Android 13 and up; §6 for older) |
| Notification permission and channel | Control's | Calendar's |

Control stays the only process that reads the calendar rows and the only one that sees a synced
change. Calendar never plans. That is the line `calendar-app.md` §4.4 worried about ("breaks the
*Control is the proxy* architecture"): the proxy still owns data, sync and network. What moves is
an OS facility, and the same file already says where those go: *OS data belongs to the app that
uses it, the network to Control* (the `READ_CALENDAR` comment in Calendar's manifest).

## 4. The handoff

### 4.1 Pull, not push

Control does not send reminder text to Calendar. It sends a contentless **"the plan changed"**
signal, and Calendar fetches the forward set through its ordinary Binder client:

1. Control re-plans, which on Android is a `DeliverDueReminders` run: a calendar row changed, a
   reminder fired, the daily re-plan ran (§4.5), the time zone changed (Q3). It computes a
   **revision**: a hash over the forward set's ids, text and instants. To Calendar the revision is
   an opaque token it compares and hands back.
2. If the revision Calendar last confirmed is not the current one, Control sends an explicit
   broadcast to Calendar's package. It carries nothing. ⚠ **Level-triggered**: it is sent on
   every run while the two differ, not once per change, so one lost broadcast is repaired by the
   next run.
3. Calendar's receiver enqueues expedited work (the `PunctualAlarmReceiver` precedent, no IPC
   inline). The work calls a new read op, `PlannedReminderAlerts`, and gets the forward set as
   schema types, the revision, and the instant it was served.
4. Calendar reconciles its alarms against what it already holds (`AlertReconciler.diff`, on
   content, so an unchanged alert is not set again) and writes its device-local record.
5. **If Calendar is able to deliver** (§4.3), it calls a second new op,
   `ConfirmReminderHandoff(revision)`. A `false` answer means the plan moved on: fetch again.
6. Control records, device-locally, which alerts Calendar holds and until when (§4.4).

Calendar also runs steps 3 to 5 on its own at process start, after a boot, and once a day.
Refreshes are single-flight in Calendar: a signal that arrives during one starts another only
after it.

⚠ **The broadcast is not protected by a permission, and cannot be.** Each first-party app has its
own Play signing key, so a `signature` permission is never granted between them
(`FirstPartySigning`). Control checks Calendar's package with `FirstPartySigning` before sending.
Calendar treats the broadcast as an unauthenticated hint: it carries nothing, and a forged one
costs one debounced fetch over the authenticated session.

Why pull:

- **No reminder text in a broadcast.** The text crosses the same authenticated session every
  other read uses.
- **The confirmation is honest.** It is sent after the alarms are set and only when Calendar can
  actually post.
- **An older Calendar never confirms**, so Control keeps posting. ⚠ The other direction needs
  care: a newer Calendar against an older Control. Session admission refuses a client that
  requires more than the proxy offers (`AnnounceSessionImplementation`), so Calendar must not
  raise the version it requires for these ops. It calls them, and treats "unknown operation" as
  "not held". How Calendar states its required version was not traced for this note and is the
  first thing P2 must settle.

### 4.2 What Calendar holds

- At most `ReminderPlanner.DEFAULT_LIMIT` (64) alerts, the same cap the Apple side uses, over the
  existing seven-day plan horizon. Android allows 500 alarms per app.
- A device-local record of each held alert, complete enough to rebuild it after a reboot: id,
  title, body, tap payload, instant, channel and buttons. The alarm's intent carries the id only.
- The text was redacted at plan time for a calendar marked sensitive, as on Apple platforms.
  ⚠ Unlike there, it can go **stale**: a calendar marked sensitive after the handoff keeps its
  old title in Calendar's record until the next refresh. The level-triggered signal and the lease
  (§4.3) bound that window. It is the same exposure an Apple device has between re-arms, and the
  threat-model sentence (§6) has to say so.
- **A reconcile never cancels an alert whose instant is at or before the plan's serve time.**
  Control's wake and Calendar's alarm are set for the same instant. Control's run serves a
  forward set that no longer contains the alert that is firing, and if Calendar's refresh ran
  before its own alarm receiver, a plain diff would cancel the alert nobody has posted yet.
- After a reboot or an app update Calendar sets its **future** alarms again from the record and
  refreshes. It does **not** post what came due while the alarms were gone: Control owns that
  (§4.3). Same decision as `PunctualAlarmLedger`, with its own record. That class lives in
  `:sync-service-proxy` and encodes an op to run, so it cannot be reused as it is.

### 4.3 Who posts: the lease and the skip rule

A confirmation is a **lease**, not a permanent claim.

**Calendar confirms only while it can deliver:** notifications enabled, its reminder channel not
blocked, exact alarms allowed, and not background-restricted. If any is false it does not
confirm, and Control posts as today. (For a user who turned Calendar's notifications off on
purpose, see Q5.)

**Control skips a due reminder only if all of these hold:**

1. Its ledger says Calendar holds this alert, **with this content**.
2. The confirmation is younger than the lease (proposed: 26 hours, against Calendar's daily
   refresh).
3. The device has not rebooted since the confirmation (boot count stored with it).
4. Calendar has not been updated since (its `lastUpdateTime` stored with it).
5. Calendar is not in Android's stopped state.

**Otherwise Control posts**, and records that it did (§4.4).

**Calendar posts a held alert only while its own last confirmation is younger than the lease.**
Past that it drops the alert, because Control has stopped skipping it.

What each condition is there for:

| Case | Without the rule | With it |
|---|---|---|
| Calendar absent, never opened, too old, or cannot post | none | never confirms, Control posts |
| Calendar force-stopped after confirming | none | condition 5 |
| Reboot, and the phone blocks Calendar's boot receiver | none | condition 3, until Calendar confirms again |
| Calendar updated, alarms possibly dropped | none | condition 4 |
| Calendar loses its alarms some other way and never runs | none, for ever | none for at most one lease, then Control posts |
| Signal lost, Calendar holds an old plan | stale or duplicate alerts, for ever | level-triggered signal, then condition 1, then the lease |
| A reminder synced in seconds before it is due | depends on the signal | Control's wake is armed in the same run and posts it |

⚠ **Still possible, and accepted:**

- **A double**, when Calendar holds a stale copy of an alert whose content changed and the signal
  has not got through: Calendar posts the old text, Control the new. Bounded by the next signal.
- **A double**, in the instant between Calendar setting an alarm and its confirmation landing.
- **A late fallback.** Control's own alarm is inexact without the user grant
  (`PunctualAlarmScheduler` falls back to `setAndAllowWhileIdle`), so a reminder Control posts
  as the fallback can be minutes late. §4.5 keeps it from being dropped.

### 4.4 Control remembers what was delivered

Today `DeliverDueReminders` keeps no record of what it has shown. It posts everything inside the
five-minute catch-up window on **every** run, and every calendar edit or synced row is a run. With
a short window that is mostly invisible. It stops being invisible the moment the window is widened
(P0) or Calendar starts posting (P2): a reminder the user already swiped away would come back on
the next edit, and a reminder Calendar posted on time would be posted again by Control's late
wake.

So Control keeps one device-local **delivery ledger**, keyed by alert, with two kinds of entry:

- **posted by Control**, written when it posts;
- **held by Calendar**, written when a confirmation arrives, with the content fingerprint, the
  boot count and Calendar's update time.

An entry stays until the alert can no longer be delivered late (§4.5), and ⚠ **a later revision
does not remove it**. That is what stops the double: Calendar posts alert *x* on time, the user
opens Calendar, it confirms a newer plan without *x*, and Control's late wake still finds *x*
marked as held.

A reminder is posted when it is due, inside the late bound, and has no valid entry of either kind.

### 4.5 Late is better than never, and a plan once a day

Both are defects today, independent of the handoff, and are P0.

**Late.** A reminder that arrives after the five-minute catch-up is dropped. Android may defer
an inexact alarm by ten minutes or more, so five minutes does not fit that case. Proposed bound:
**post while the occurrence has not ended**, with five minutes as the floor for an event with no
length. A fixed cap such as one hour would still drop reminders in Doze. `DueReminder` carries
the occurrence's start and not its end, so it gains a field. Needs §4.4's ledger, or every edit
inside the wider window re-posts.

**Daily.** If nothing is due inside the seven-day horizon, `ReminderArmer` arms nothing, and
nothing plans again until a calendar row changes. A reminder eight days out on an otherwise
quiet calendar appears never to be armed. Read from the code, not reproduced on a device.
Proposed: one periodic daily `DeliverDueReminders` through the existing scheduler. It also
renews the level-triggered signal.

## 5. Snooze, Dismiss, tap

- **Tap:** Calendar posts its own notification, so the tap is an ordinary launch of its own
  activity with the payload it already parses. `AppAlert.targetApp` stays for Control's fallback
  posts.
- **Snooze and Dismiss:** Calendar's `AlertActionReceiver` cannot write directly, it is not the
  proxy. One new op, `ActOnReminderAlert(tapPayload, actionId)`, runs the existing
  `ReminderActionHandler` in Control, so the rule "every reminder on the occurrence, not only the
  one that rang" stays in one place. The existing contract holds: the notification is cancelled
  only after the write succeeded.
- **Held service:** the handler already answers "ours, spent" when Calendar is held on this
  device and the state cannot be stored (`core-schema-fence-relaxation.md` §8.7). Nothing new.
- A Snooze writes a `ReminderState`, `ReminderRearmObserver` re-plans, the revision changes, the
  handoff runs again. The re-alert needs no special case.

⚠ A button press now needs Control to be reachable from a background receiver within the
receiver's ten seconds. Control is usually up (it hosts sync). When it is cold, its start time is
the budget, and that has not been measured for this path.

## 6. Permissions, versions, security

**Calendar's manifest gains:**

- `USE_EXACT_ALARM` (API 33 and up), and `SCHEDULE_EXACT_ALARM` with `maxSdkVersion="32"` for
  Android 12 and 12L, where it is granted at install but the user can revoke it. Below Android 12
  exact alarms need nothing.
- `POST_NOTIFICATIONS`, asked in Calendar with the normal system dialog **whenever Calendar is
  in the foreground, reminders exist, and it has not asked before**. Not only at the first
  reminder saved: an existing user, or one whose reminders sync in from another device, would
  otherwise never be asked. Until it is granted Calendar does not confirm and Control posts.
- A boot receiver (it already has `RECEIVE_BOOT_COMPLETED`), the alarm receiver, the signal
  receiver, and `AlertActionReceiver`.

**Control's manifest:** keeps `SCHEDULE_EXACT_ALARM` for routines, as its comment already says.
Calendar is already in its `<queries>`, which reading the stopped flag needs.
`ExactAlarmPermission`'s contextual ask is no longer needed for Calendar and should not be wired.

**House Rule 9:** three new ops and two types that exist only in an op's return. `apiVersion`
only, `apiFloor` unchanged, `version` untouched. The ledger and Calendar's held-alert record are
device-local files, not schema rows, like `tenshu_punctual_alarms`.

**Threat model:** no new party sees reminder text, Calendar can already read every event. New at
rest: the held alerts in Calendar's private storage, and they can be stale (§4.2), so a title
from before a calendar was marked sensitive can reach the lock screen until the next refresh.
The A5 calendar-reminder amendment gains that sentence **with P2**, not after it. The signal is
unauthenticated and contentless (§4.1). No change to A1 to A4, A9, the relay or the sync
protocol.

**Notification channel:** channels are per package, so Calendar creates its own
`tenshu_calendar_reminders`. ⚠ A user who silenced or tuned Control's channel starts from the
default in Calendar's. Control's channel remains for fallback posts.

**Play:** Calendar declaring `USE_EXACT_ALARM` is the case the policy names. Not yet submitted,
so not confirmed. Direct and F-Droid distribution are unaffected.

## 7. What has to be tried on a device before P2

This list was written before anything was run, from documentation and memory. §7.1 has what
the run showed.

1. An explicit broadcast from Control starts Calendar's receiver when Calendar is not running, on
   a stock emulator and on at least one phone with an aggressive battery manager.
2. The same when Calendar was installed and never opened, and after a force-stop. The default is
   that it is not delivered. A sender can ask to include stopped apps; the design does not, and
   does not depend on the answer.
3. Control can read Calendar's stopped flag (`ApplicationInfo.FLAG_STOPPED`, or
   `PackageManager.isPackageStopped` on API 35).
4. Calendar's background work can bind Control and complete a read when Control is cold or
   cached. ⚠ `core-client-push-freezer.md` records what synchronous Binder traffic into a frozen
   process costs; read it before choosing how Calendar calls. A manifest receiver's own context
   cannot bind a service, the application context must (`CalendarWidgetReceiver` is the
   precedent).
5. Exact alarms set with `USE_EXACT_ALARM` fire on time in Doze. ⚠ `setExactAndAllowWhileIdle`
   is rate-limited per app while the device is idle, so two reminders a few minutes apart may see
   the second one late. Control has the same limit today.
6. What clears or defers Calendar's alarms other than reboot, update and force-stop: revoking
   exact alarms on Android 12, "Restricted" battery use. The lease bounds each to a day; find out
   whether any deserves its own condition.

### 7.1 As run, 2026-12-26

One emulator, API 37, Play image, debug builds of Control and Calendar at the P1 commit. Two
throwaway receivers did the work and were not committed. Control's called the shipped
`AndroidCalendarHolderState` and `AndroidReminderPlanSignal`. Calendar's received the signal,
called `PlannedReminderAlerts` through the app's own client, and set exact alarms.

⚠ **No phone.** Item 1's "aggressive battery manager" half is not answered. Nothing below says
what ColorOS, MIUI or OneUI do to the broadcast or to the alarms.

| # | Tried | Seen |
|---|-------|------|
| 1 | Signal with both processes dead, neither app stopped | Delivered. Calendar's process started and had the receiver 0.5 s after Control sent. |
| 2 | Signal to a Calendar installed and never opened | Not delivered. `FLAG_STOPPED` and `isPackageStopped` both true, `canHold()` false. |
| 2 | Signal to a Calendar force-stopped **while Control was not running** | Not delivered. Flag true, `canHold()` false. |
| 2 | Calendar force-stopped **while Control was running** | ⚠⚠ Calendar's process was started again 11 ms later, for `ClientCallbackService`, and the stopped flag was false from then on. See below. |
| 3 | Control reading the flag | Both readings agree in every case above. Package visibility was already declared. |
| 4 | The read from the receiver, Control's process dead | Answered in about 80 ms, bind included. With both warm, 3 ms. |
| 5 | Five exact alarms a minute apart, device forced into deep idle | All five within 25 ms of their time. No rate limit seen at that spacing. |
| 5 | Two alarms, both processes dead, not idle | Both on time. The first started the process and was 0.4 s late. |
| 6 | Two alarms, then a force-stop | Neither fired. A force-stop clears them, as documented. |
| 6 | Battery use *Restricted*, Calendar's process dead | ⚠⚠ Neither alarm fired while the restriction stood. Both fired the moment it was lifted, 35 s and 80 s late. |
| 6 | Battery use *Restricted*, Calendar's process alive | Both on time. |
| 6 | Signal to a *Restricted* Calendar, process dead | Delivered, and the read answered. |

Not tried: a reboot, a Calendar update, a frozen (not dead) Control, a revoked exact-alarm
grant on Android 12 or 13 (no such image here, and `USE_EXACT_ALARM` cannot be revoked),
battery saver, and alarms closer together than a minute.

**What this changes for P2.**

- ⚠⚠ **A force-stop is invisible to Control while Control is running.** Control binds back to
  every client's `ClientCallbackService`. When the client dies the system starts it again for
  that binding, and starting a component clears the stopped flag. So after a force-stop
  Calendar has no alarms, is not stopped, and its confirmation still stands. `canHold()` covers
  a force-stop only when Control was not running at the time, and §4.3's third condition does
  not hold as written.
  The same restart is the way out: Calendar's process starts again at once, so
  **Calendar must set its alarms again from Control on every process start**, not only on the
  signal. A process start is the one event every loss has in common (reboot, update,
  force-stop). What is still open is the window between the force-stop and that re-arm, and a
  Calendar whose `Application.onCreate` cannot reach Control. If P2 wants Control to see the
  loss, Calendar can report its process start time with each confirmation, and Control can
  treat a confirmation older than the newest start it has seen as lost.
- ⚠⚠ **A *Restricted* Calendar must not confirm.** Its alarms wait until something else brings
  its process up. The signal still reaches it and the read still works, so nothing on Control's
  side shows the difference. Calendar can ask (`ActivityManager.isBackgroundRestricted`), and
  P2 should make that a condition of confirming, next to the notification permission. The
  lease does not bound this one: Calendar keeps refreshing and confirming while its alarms do
  not fire.
- **The signal is cheap enough to be the only wake.** Half a second from a dead process, and
  the read is not slowed by a dead Control. The debounce §12.5 asks of the receiver is about
  bursts, not about cost.
- **`PlannedReminderAlerts` answered Calendar with no `BundledAppManifestSource` entry**, and
  that is how the platform stands, not a fault here: nothing reads an app's declared
  operations as a gate. They are what Control's Apps screen shows. P2's entries are owed for
  that screen to be true. They restrict nothing, so "only Calendar may confirm" (§12.5) stays
  unenforced until the platform enforces declarations at all.

### 7.2 On a phone, 2026-12-26

OnePlus CPH2581, Android 16 (ColorOS), debug builds of master, the real realm, on USB. Events
were seeded by a throwaway receiver in a Calendar build that was replaced by clean master
afterwards. Every reminder was set one minute before an event a few minutes out. Who posted
was read from `dumpsys notification`, who held which alarm from `dumpsys alarm`.

| Tried | Seen |
|---|---|
| Calendar without the notification permission (the state after the update) | Calendar held the alert and confirmed nothing. Control posted it, 228 ms after its time. |
| Calendar opened while holding a reminder | The system's notification dialog came up. After Allow, Calendar confirmed within seconds. |
| A reminder with Calendar able to deliver | Calendar posted it 28 ms after its time. Control posted nothing. |
| The phone forced into deep idle, battery reported unplugged | Calendar posted 34 ms after its time. Control posted nothing. |
| Calendar force-stopped after confirming | Its process was back within seconds, not marked stopped, the alarm was set again, and it posted 16 ms after its time. |
| Control force-stopped after Calendar confirmed | Control was running again within three seconds. Calendar posted 25 ms after its time. |
| Snooze | The notification went, Calendar held the re-alert ten minutes out and posted it 20 ms after its time. |
| Dismiss | The notification went. |
| A floating event, then the zone set from Berlin to Helsinki and back | Calendar's alarm moved an hour earlier within eight seconds and Calendar confirmed again; it moved back the same way. |
| Calendar swiped away from recents by hand after confirming | The task went, the process and its alarm stayed. Calendar posted 37 ms after its time. |
| "Allow background activity" turned off for Calendar after confirming | Calendar posted 31 ms after its time. ⚠ Its process lived throughout and Android's own restriction flag stayed unset, so this shows only that the ColorOS switch does not stop an exact alarm in a live process within five minutes. |
| ⚠⚠ The "Event reminders" channel turned off after Calendar confirmed | **Nobody showed the reminder.** Calendar's alarm fired and the post was dropped; Control had left it to Calendar. This is the window §12.6 describes, seen on a device. |
| A restart with a confirmed reminder due five minutes later, the phone first unlocked 18 minutes after it was due | Nothing was shown while the phone sat locked. Both apps started 15 s after the unlock and **Control** showed the reminder 10 s later; Calendar showed nothing. One notification, 18 minutes late. |

⚠⚠ **Control's own alarm is inexact on this phone**, because Control does not hold the
exact-alarm permission. Its window was about a minute for a reminder two minutes out and
**45 minutes for one an hour out**. So where Control is the one that shows a reminder
(Calendar never opened, no notification permission, a lapsed lease), it can be that late.
Calendar's alarms were exact every time (`policy_permission`).

⚠ **Control cannot be kept down on a phone with its client apps installed**: they bind it
again at once. "Snooze and Dismiss with Control cold" could therefore not be set up.

⚠ The seeded notifications showed a title and no second line.

**Not established on the phone.**

- **Android's own Restricted battery mode.** `adb` may not set it on a user build and the
  ColorOS switch did not set it. On stock Android it holds an app's alarms back, which would
  be the same window as the channel turned off. An emulator can set it.
- **Before the first unlock after a restart nobody can show a reminder**: neither app runs
  then. Whether that is acceptable is a product question, not a defect of the handoff.
- **A reminder synced from a second device**, and **a calendar marked sensitive**.
- A phone left alone for hours, off USB. Every case here ran within minutes of the seed.

- **A held alert the restart took over stays in Calendar's record** with no alarm behind it
  until its time plus the lease has passed, when `restore` prunes it. Seen; harmless.

### 7.3 On an emulator again, 2026-12-26

API 37 (`Medium_Phone`), airplane mode, Control and Calendar from master, the same seeding
receiver. These are the cases §12.6 left unchecked.

| Tried | Seen |
|---|---|
| Fresh install, Calendar never opened, no notification permission | Calendar held the alert and confirmed nothing. Control posted it, 0.9 s after its time. |
| Two reminders at the same minute | Calendar held two alarms and posted both, 26 ms and 48 ms after their time. Control posted nothing. |
| ⚠⚠ Android's Restricted mode set on Calendar after it confirmed (`RUN_ANY_IN_BACKGROUND` ignore, restricted bucket) | **Nobody showed the reminder at its time.** The system held Calendar's alarm back. Calendar posted it when it was next opened, a minute late here because that is when I opened it. From then on Calendar reported that it cannot deliver, so it stops confirming. |
| Both apps updated in place with a confirmed reminder pending | Both processes restarted, Calendar's alarm stood, and Calendar posted 27 ms after its time. |
| A restart with a confirmed reminder due after the boot | Calendar set its alarm again after the boot and posted 41 ms after its time. Control posted nothing. |
| ⚠ A floating event whose reminder a zone change moved 30 minutes into the past | **Nobody showed it.** Calendar dropped its alarm within 15 seconds and Control did not show it late. The gap §12.7 records, seen on a device. |

Control could not be kept down here either: a force-stop was undone within a second by
Calendar's binding. And Control's own alarm is inexact on the emulator too, with a window
of one to two minutes for a reminder a few minutes out and 22 minutes for one half an hour
out.

**A Calendar that confirmed and then cannot post** (channel off, seen on the phone;
Restricted mode, seen here) leaves a reminder that nobody shows at its time.
**Accepted 2026-12-26, no withdraw op for now.** Both switches are the user's own. Turning
the channel off says "no reminders from Calendar", and nobody showing one is then right. A
restricted Calendar loses only what it had confirmed, for 26 hours at most, after which
Control shows everything again. Two questions stay open with it:

- Some vendors restrict apps on their own (Samsung puts unused apps to sleep by default).
  Whether that holds back an exact alarm is not tested. The 26 hours bound it either way.
- For reminders created after the channel is turned off, Calendar does not confirm and
  **Control shows them**, to a user who switched them off. The code cannot tell "never
  granted" from "turned off".

**What else the two passes leave open:** the reminder a
zone change moves into the past, Control's inexact alarm where Control is the one that
shows, a phone left alone for hours with a restricted Calendar, a reminder from a second
device, and a calendar marked sensitive.

## 8. Open questions

- **Q1** The late bound in §4.5. **Built as proposed**, with a one-day look-back: until the
  occurrence ends, five-minute floor. Still the maintainer's to change.
  ⚠ P0 added one thing §4.4 does not describe: the ledger also records the firings a run sees
  ahead of it, and only those are shown late (`calendar-app.md` §4.8). P1's *served* entries
  should be read against that. The
  original design argued for five minutes flat (`ReminderDrainCalculator`: a reminder for a
  meeting that started twelve minutes ago "trains you to distrust the ones that arrive on time").
  That argument assumed alarms arrive on time.
- **Q2** The lease length. 26 hours against a daily refresh is a first guess.
- **Q3** Time-zone change. A floating event's reminder moves with the zone, and today nothing
  re-plans until a row changes (`calendar-app.md` §4.7). Calendar would hold absolute instants,
  which makes the gap more visible. Proposed: Control re-plans on `ACTION_TIMEZONE_CHANGED`, as
  its own small item.
- **Q4** Whether Control's fallback channel should be renamed so a user who sees both in system
  settings can tell them apart.
- **Q5** A user who turns Calendar's notifications off on purpose. By §4.3 Calendar stops
  confirming and Control posts, which routes around what the user just did. Proposed: once
  Calendar has asked and been answered, "off" is the user's choice, Calendar keeps confirming and
  stays silent. Needs Calendar to remember that it asked.

## 9. Alternatives considered

- **Keep the alarm in Control and wire the contextual ask (Q6 as decided).** Smallest change.
  Leaves a settings-page trip worded about Control for a calendar feature, and leaves ownership
  of the notification where it is.
- **Declare `USE_EXACT_ALARM` in Control.** No prompt, no new moving parts. It is the claim
  `calendar-app.md` §4.4 rejected: made by the app that cannot justify it, with the whole listing
  at risk.
- **Calendar plans for itself.** Calendar would read events and reminders through Binder and run
  `ReminderPlanner` in its own process. It is not running when a change syncs in, so it would
  still need a signal from Control, and there would be two planners to keep in step.
- **Push the forward set inside the broadcast.** One step fewer. Puts reminder text in a
  broadcast, bypasses the session's version checks, and gives no honest confirmation.

## 10. Phases

Each is its own PR. ⚠ Calendar and Control are separate APKs that update independently, so the
order is built on one invariant: **a Control that serves `ConfirmReminderHandoff` already
skips.** No released pair can post twice because one half arrived first.

- **P0. Control alone, no handoff.** The delivery ledger with its *posted* entries (§4.4), the
  late bound and `DueReminder`'s end (§4.5), the daily re-plan (§4.5). Fixes three defects that
  exist today. Worth shipping even if the rest is declined. **Built** (`calendar-app.md` §4.8).
- **P1. Control's whole side, inert.** The three ops and two types, the *held* entries, the skip
  rule, the revision, the level-triggered signal. `apiVersion` bump. Nothing confirms yet, so
  nothing is skipped and the signal has no receiver. **Built** (§12.5).
- **Device check** (§7), on throwaway builds.
- **P2. Calendar holds and posts.** Manifest, the held-alert record and its restore, the
  receivers, Calendar's presenter and channel, the `POST_NOTIFICATIONS` ask, the lease on its own
  side, the action handler over `ActOnReminderAlert`, how it states its required version (§4.1),
  and the threat-model sentence. **Built** (§12.6).
- **P3. Time-zone re-plan** (Q3). Independent of P1 and P2. **Built** (§12.7).
- **P4. Device pass and the paperwork.** A stock emulator and a real phone: fresh install,
  Calendar never opened, force-stop of each app, reboot, an update of each app, notifications
  off in Calendar, Snooze and Dismiss with Control cold, a reminder synced from a second device,
  a calendar marked sensitive after the handoff. Then the text that will have become false:
  `calendar-app.md` §4.3, §4.4, §4.7 and the Q6 row, both manifest comments, and the KDocs on
  `ExactAlarmPermission`, `AndroidNotificationPresenter`, `SchedulingNotificationPresenter`,
  `ReminderActionHandler`, `AppAlert.targetApp` and `ReminderPlanner.DEFAULT_LIMIT`.
  **Done** (§7.2, §7.3). Not run: a reminder from a second device, a calendar marked sensitive,
  and Snooze with Control down, which no device stays in.

## 11. What this does not change

- iOS, macOS, web.
- Routines, and `PunctualAlarmScheduler`'s restore.
- The planner, the reminder rows, sync, the relay.
- A reminder on a phone with Control and no Calendar app: Control posts it, as today.

## 12. Declarations

§12.1 to §12.3 are built as P1, with the differences in §12.5. §12.4 is proposed. Imports and the `Field` / `Params` objects follow the neighbouring files
(`QueryOccurrences`, `ResolvedEventOccurrence`, `SetReminderState`) and are left out here.

### 12.1 Schema: two API types (`:calendar-service`)

Neither is stored, synced or part of a service relation. They exist only in an op's return, so
they are API shape (House Rule 9, second bullet).

```kotlin
/** One alert Calendar may hold: what to show, and when. */
interface PlannedReminderAlert : Composite {
    override val schema: CompositeSchema get() = Schema

    /** `DueReminder.key`: stable across re-plans, so a changed alert replaces its own copy. */
    val alertId: TString get() = getField(Field.ALERT_ID)
    /** Final text. Already redacted at plan time for a sensitive calendar. */
    val title: TString get() = getField(Field.TITLE)
    val body: TString get() = getField(Field.BODY)
    /** Names the occurrence. Handed back on a tap and to `ActOnReminderAlert`. */
    val tapPayload: TString get() = getField(Field.TAP_PAYLOAD)
    val fireAtEpochMs: TInteger get() = getField(Field.FIRE_AT_EPOCH_MS)

    companion object {
        const val ID = "tenshu/calendar/plannedReminderAlert"
        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            fields = {
                string(Field.ALERT_ID)
                string(Field.TITLE)
                string(Field.BODY)
                string(Field.TAP_PAYLOAD)
                int(Field.FIRE_AT_EPOCH_MS)
            },
        )
    }
}

/** The forward set, and the revision a confirmation must name. */
interface ReminderAlertPlan : Composite {
    override val schema: CompositeSchema get() = Schema

    /**
     * Opaque. A caller compares it for equality and hands it back, nothing else.
     * How Control derives it is not part of the contract (§12.3).
     */
    val revision: TString get() = getField(Field.REVISION)
    /** When Control produced this plan. An alert due at or before it is never cancelled (§4.2). */
    val servedAtEpochMs: TInteger get() = getField(Field.SERVED_AT_EPOCH_MS)
    val alerts: TList<PlannedReminderAlert> get() = getField(Field.ALERTS)

    companion object {
        const val ID = "tenshu/calendar/reminderAlertPlan"
        val Schema: CompositeSchema = composite(
            id = ID,
            parent = Composite.Schema,
            fields = {
                string(Field.REVISION)
                int(Field.SERVED_AT_EPOCH_MS)
                list(Field.ALERTS, of = PlannedReminderAlert.Schema)
            },
        )
    }
}
```

The channel and the Snooze and Dismiss buttons are not on the wire: both sides read
`CalendarAlerts.Channel` and `CalendarAlerts.ACTIONS` from `:calendar-service-common`. Calendar
writes them into its own record with each alert, so a restore after a reboot needs no fetch.

### 12.2 Schema: three ops (`:calendar-service`)

```kotlin
/** The alerts due from now over the plan horizon, at most `ReminderPlanner.DEFAULT_LIMIT`. */
interface PlannedReminderAlerts : Operation {
    override val schema: OperationSchema get() = Schema
    fun plannedReminderAlerts(): RequestObject

    companion object {
        const val ID = "tenshu/calendar/service/plannedReminderAlerts"
        val Schema = operation(
            id = ID,
            receiver = CalendarService.Schema.toType(),
            returnType = ReminderAlertPlan.Schema.toType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }
}

/**
 * Says the caller has set its alarms for every alert of [revision] and can deliver them.
 * Starts or renews the lease (§4.3).
 * True when that revision is the one last served, false when the plan has moved on.
 */
interface ConfirmReminderHandoff : Operation {
    override val schema: OperationSchema get() = Schema
    fun confirmReminderHandoff(revision: String): RequestObject

    companion object {
        const val ID = "tenshu/calendar/service/confirmReminderHandoff"
        val Schema = operation(
            id = ID,
            receiver = CalendarService.Schema.toType(),
            params = { string(id = Params.REVISION) },
            returnType = TBoolean.Schema.toType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }
}

/**
 * A Snooze or Dismiss pressed on an alert the caller posted.
 * True when the alert is spent and may be removed, false when the caller should leave it showing.
 */
interface ActOnReminderAlert : Operation {
    override val schema: OperationSchema get() = Schema
    fun actOnReminderAlert(tapPayload: String, actionId: String): RequestObject

    companion object {
        const val ID = "tenshu/calendar/service/actOnReminderAlert"
        val Schema = operation(
            id = ID,
            receiver = CalendarService.Schema.toType(),
            params = {
                string(id = Params.TAP_PAYLOAD)
                string(id = Params.ACTION_ID)
            },
            returnType = TBoolean.Schema.toType(),
            traits = listOf(IoOperation.Schema, TerminalOperation.Schema),
        )
    }
}
```

Each gets the usual `CalendarService` extension, for example:

```kotlin
suspend fun CalendarService.plannedReminderAlerts(): TResult<ReminderAlertPlan> =
    findOperation<PlannedReminderAlerts>(PlannedReminderAlerts.ID)
        .plannedReminderAlerts()
        .asTaskInteractor<ReminderAlertPlan>()
        .execute()
```

And the service declaration states the API version for the first time (it defaults to `version`
today):

```kotlin
val Schema: ServiceSchema = service(
    id = ID,
    version = 2,        // unchanged: nothing stored or synced moved
    apiVersion = 3,     // the two types and three ops above
    fenceScope = FenceScope.SERVICE,
    ...
)
```

`apiFloor` stays at its default of 1: these are additions, an older Calendar app still works and
simply never confirms.

⚠ None of the three is `HeadlessSafe` or `Punctual`. Nothing schedules them, a client calls them.
⚠ `ConfirmReminderHandoff` writes no schema row, so a hold on the Calendar service does not refuse
it. `ActOnReminderAlert` keeps the handler's existing answer under a hold.

### 12.3 Control's side (`:calendar-service-proxy`, `commonMain`)

Three seams, each bound explicitly on every platform. No default implementations on the
interfaces, so a platform that forgets one does not compile its DI graph.

```kotlin
/** Tells the app that holds alerts on this device that it should fetch the plan. */
fun interface ReminderPlanSignal {
    fun planChanged()
}

/** What Control can see of the holder from outside. */
interface ReminderHolderState {
    /** False when the holder is absent, not first-party, or in the OS's stopped state. */
    fun canHold(): Boolean
    /** Changes when the device reboots or the holder is updated. Stored with a confirmation. */
    fun generation(): String
}

/** What was delivered, and by whom. Device-local, never synced (§4.4). */
interface ReminderDeliveryLedger {
    /** Control posted [deliveryKey]. Kept until [keepUntil]. */
    fun posted(deliveryKey: String, keepUntil: Instant)
    fun wasPosted(deliveryKey: String): Boolean

    /** Remembers what was served under [revision]: delivery key to content fingerprint and expiry. */
    fun served(revision: String, alerts: List<ServedAlert>)
    /**
     * The holder confirmed [revision]. Marks each alert served under it as held, stamped with
     * [generation] and [now]. False when [revision] is not the one last served.
     * ⚠ Entries from earlier confirmations stay until their own expiry.
     */
    fun confirm(revision: String, generation: String, now: Instant): Boolean
    /** True when [deliveryKey] is held with exactly [fingerprint], under [generation], within [lease]. */
    fun isHeld(deliveryKey: String, fingerprint: String, generation: String, now: Instant, lease: Duration): Boolean
    /** The revision last confirmed, to decide whether to signal. */
    fun confirmedRevision(): String?
}

data class ServedAlert(val deliveryKey: String, val fingerprint: String, val keepUntil: Instant)
```

Bindings: Android binds a broadcast sender, a `PackageManager` reader and a preferences-backed
ledger (in `:control-shared-proxy`, `androidMain`). Every other platform binds
`NoReminderPlanSignal` and `NoReminderHolder` by name. ⚠ The ledger's *posted* half is used
wherever the presenter is not a `SchedulingNotificationPresenter`, so a platform in that position
needs a real one.

The pure parts sit beside `ReminderPlanner` in `:calendar-service-common`. Only Control calls
them:

```kotlin
object ReminderAlertPlans {
    /** Which firing this is: the alert's key and its instant. A text edit does not change it. */
    fun deliveryKey(due: DueReminder): String
    /** Everything the holder shows: id, title, body, tap payload, instant. */
    fun fingerprint(due: DueReminder): String
    /**
     * The revision Control hands out for [planned]: today an order-independent hash over the
     * fingerprints, so an unchanged plan keeps its revision and sends no signal.
     * Control's own choice. Calendar never computes or parses one.
     */
    fun revisionOf(planned: List<DueReminder>): String
}
```

`DeliverDueRemindersImplementation` changes in four places:

```kotlin
// 1. Post what is due and neither posted already nor validly held (§4.3, §4.4).
val toPost = drain.deliver.filterNot { due ->
    val key = ReminderAlertPlans.deliveryKey(due)
    ledger.wasPosted(key) ||
        (holder.canHold() && ledger.isHeld(key, ReminderAlertPlans.fingerprint(due), holder.generation(), now, LEASE))
}
toPost.forEach { due ->
    presenter.post(CalendarAlerts.scheduledAlert(due).alert)
    ledger.posted(ReminderAlertPlans.deliveryKey(due), keepUntil = lateBound(due))
}

// 2. Remember what a fetch would be served now.   3. Signal while the holder is behind.
val revision = ReminderAlertPlans.revisionOf(forward)
ledger.served(revision, forward.map(::servedAlert))
if (holder.canHold() && ledger.confirmedRevision() != revision) signal.planChanged()

// 4. Arm the next wake, as today.
```

Owed with the ops, as for every neighbour: a DTO and registration in
`CalendarServiceCommonModule`, client protocol registration, the proxy factory entries, and (with
the caller, in P2) Calendar's `BundledAppManifestSource` entries. `ReminderActionHandler.handle`
is `suspend`, so `ActOnReminderAlert` needs an asynchronous implementation, not a
`SyncOperationImplementation`.

### 12.4 Calendar's side (Android)

The holder is app-agnostic and belongs in `:app-notify` (`androidMain`), next to
`AndroidNotificationPresenter`. It is the Android implementation of the seam Apple platforms
already use:

```kotlin
/**
 * Holds scheduled alerts as this app's own exact alarms and posts each when it fires.
 * Keeps a device-local record, complete enough to rebuild each alert, so the alarms can be set
 * again after a boot or an update.
 */
class AndroidHeldAlertPresenter(
    context: Context,
    smallIconRes: Int,
) : SchedulingNotificationPresenter {
    override fun canPost(): Boolean
    override fun post(alert: AppAlert)
    override fun cancel(ids: Collection<String>)
    /** Reconciles alarms and record against [alerts] with `AlertReconciler.diff`. */
    override fun replaceScheduled(alerts: List<ScheduledAlert>)
    /** As above, and never cancels an alert due at or before [servedAt] (§4.2). */
    fun replaceScheduled(alerts: List<ScheduledAlert>, servedAt: Instant)
    /** Sets future alarms again from the record. Posts nothing that is overdue (§4.2). */
    fun restore(now: Instant)
    /** Whether this app can deliver at all: notifications, channel, exact alarms, not restricted. */
    fun canDeliver(): Boolean
}
```

Receivers, declared in Calendar's manifest. Each enqueues work and returns:

| Receiver | Woken by | Does |
|---|---|---|
| `ReminderPlanChangedReceiver` | Control's broadcast | the refresh below, debounced |
| `HeldAlertReceiver` | the alert's alarm | posts the alert from the record if the lease is current, removes its entry. No IPC |
| `HeldAlertBootReceiver` | boot, app update | `restore`, then the refresh below |
| `AlertActionReceiver` (existing class) | a Snooze or Dismiss press | calls the bound `AlertActionHandler` |

The refresh, in `:calendar-shared-logic` so it is testable without Android. Single-flight:

```kotlin
class ReminderHandoffRefresh(
    private val calendar: CalendarService,
    private val holder: HeldAlerts,
) {
    /**
     * Fetch the plan, hold it, and confirm it if this app can deliver. Fetches again while the
     * confirmation answers that the plan moved on, a bounded number of times.
     * False when it ends unconfirmed: Control then posts.
     */
    suspend fun run(): Boolean
}

/** What the refresh needs from the platform. `AndroidHeldAlertPresenter` implements it. */
interface HeldAlerts {
    fun replaceScheduled(alerts: List<ScheduledAlert>, servedAt: Instant)
    fun canDeliver(): Boolean
    /** Records a successful confirmation, which starts this side's lease. */
    fun confirmed(at: Instant)
}
```

And the handler Calendar binds for its buttons, over the new op:

```kotlin
class RemoteReminderActionHandler(
    private val calendar: CalendarService,
) : AlertActionHandler {
    override suspend fun handle(tapPayload: String, actionId: String): Boolean
}
```

### 12.5 P1 as built: where it differs from §12.3

- **No `generation()` string.** `ReminderHolderState` has `canHold()` and `alarmsLostAt()`: the
  later of the device's boot and the holder's last update. A confirmation from before that
  instant never holds (`ReminderAlertPlans.isHeld`).
- **Control remembers a firing it has left to the holder**, by claiming it in the ledger as if
  it had posted it. The decision is made once, at the first run after the firing came due. That
  is what keeps a late wake from showing again what Calendar showed on time, after a reboot, a
  force-stop, an update or an edit to the event's text.
  ⚠⚠ The tempting shortcut is wrong: "the firing came due before the alarms were lost, so the
  alarm was live". A phone that was off over the firing also booted after it, and there
  Calendar showed nothing. Treating that as held shows the reminder to nobody.
- **The lease is measured at the firing, not at now.** What matters is whether Calendar still
  stood by its confirmation when the firing came due.
- **The ledger stores, the rule decides.** The ledger has `served`, `confirm`, `held` and
  `confirmedRevision`, and no `isHeld`: both implementations would otherwise carry the rule.
- **`PlannedReminderAlerts` records what it serves**, as well as each `DeliverDueReminders` run.
  A fetch plans at the moment of the call, and without this its revision could be one the ledger
  has never seen, so the confirmation that follows would be refused.
- **The ledger also has P0's expected and claimed entries** (`calendar-app.md` §4.8).
- **The web runtime maps none of the three ops.** A confirmation from a browser tab would claim
  alerts nothing there can show.

⚠ Accepted, and not in §4.3's list:

- **A double**, when Calendar showed an alert on time, Control did not run until later, and in
  between the phone rebooted, Calendar was stopped or updated, or the event's text was edited.
  Control's first run then finds nothing it can trust and shows the reminder.
- **`ConfirmReminderHandoff` does not check who calls.** Nothing restricts which installed
  first-party app may call an op (`AppPermission` is declared, not enforced).

⚠ Found reviewing P1, owed by P2:

- **§4.1's older-Control case cannot happen as written.** A client announces the API version it
  was built with as the one it requires (`currentApiRequirement`), so a Calendar built at API 3
  is refused its whole session by a Control at API 2. It never reaches "unknown operation". That
  is the ordinary lockstep of House Rule 9. Either accept it, or have Calendar require less
  than it was built with, which nothing does today.
- **A confirmation Control recorded and Calendar did not.** If Calendar is killed after the op
  answered true and before it stored that, it has no lease of its own, drops the alert, and
  Control skips it. No signal follows, because the revisions match. Calendar must store its
  intent before it calls, or treat an unknown outcome as confirmed.
- **The signal is sent on every run while Calendar is behind**, including each row of a sync
  burst and for ever to a Calendar that cannot deliver. The receiver must debounce. Whether the
  sender should also throttle is open.
- **A clock set back after a reboot** by more than the time between the confirmation and the
  boot makes an old confirmation read as newer than the boot. Rare, and it self-corrects at
  Calendar's next confirmation.

### 12.6 P2 as built: where it differs from §12.4, and what was checked

**Differences.**

- **`HeldAlerts` lives in `:app-notify`**, not in `:calendar-shared-logic`: the Android holder
  implements it, and that module cannot depend on an app's. It has `leaseStart()` and
  `startLease(at)` in place of `confirmed(at)`, for the next point.
- **The lease is noted before Control is asked**, and put back if Control answers that the plan
  moved on. This is §12.5's "store the intent first". With no answer at all the lease stands:
  Control may have recorded the confirmation, and both showing a reminder is the better error.
  The holder's test has a one-minute margin for the gap between the two notes.
- **The holder's lease also ends at a boot or an update**, by the instant Control computes for
  the same package (§12.5). §4.3 only gave it the 26 hours. Without this, restored alarms would
  post under a lease Control no longer honours, a double on every boot.
- **`restore` takes no time argument and runs at every process start**, not only from the boot
  receiver (§7.1). It never touches an entry that is already due: the process may have been
  started by that entry's own alarm, whose receiver runs afterwards.
- **Receivers do not enqueue work.** The signal and boot receivers use `goAsync` with an
  eight-second budget. Calendar has no WorkManager, the read measured 80 ms against a dead
  Control (§7.1), and a refresh that is cut short is repaired by the next signal.
- **The periodic refresh is every twelve hours**, not daily, against the 26-hour lease.
- **An alarm that fires late is still posted**, however late. Calendar does not know when the
  occurrence ends, and Control has already left this alert to it.
- **Every write of the holder's record is on disk before it returns** (`commit`), and a
  reconcile writes the record before it sets an alarm. The record is then told to Control,
  which acts on it; an alarm whose record was lost with the process would fire into nothing.
- **An alert that fired is remembered**, by id and instant, for the length of the lease. A plan
  fetched just before its time and applied just after still lists it, and would set it again.
- **Control drops a held firing that is still ahead as soon as it serves a plan without it**,
  and a confirmation of another plan then no longer counts as current. P1 kept every earlier
  entry until its expiry, which is right only for a firing already due. Calendar cancels what
  leaves the plan once it has fetched it, confirmed or not; had the firing come back unchanged,
  Control would have left it to a holder with no alarm for it. At the serve and not at the
  confirmation, because the confirmation may never arrive. The served plan's ledger entries
  carry the fire time for this.
- **A firing already due when its plan is confirmed does not become held**, unless it was held
  before. Calendar's alarm for it fired outside any lease and was dropped.
- **A refresh that is cancelled passes the cancellation on** and leaves its request owed, so
  the caller's time limit does not eat a request a second caller left behind.
- **A post that throws loses that alert.** The entry is forgotten either way, because nothing
  fires an entry twice, and Control has already left it.
- **Version lockstep is accepted** (§12.5's first open item). A Calendar built at API 3 needs a
  Control at API 3, like any other API bump. Nothing was added to let Calendar require less.

**Checked on an emulator, 2026-12-26** (API 37, debug builds, airplane mode so nothing reached
a relay; events seeded by a throwaway receiver that was not committed):

| Tried | Seen |
|---|---|
| An event saved with a reminder two minutes out | Control signalled, Calendar fetched and confirmed, and held one exact alarm for the reminder's minute. |
| The reminder's time | Calendar posted it, with Snooze and Dismiss. Control posted nothing. |
| Dismiss pressed in the shade | The notification went, which happens only after Control answered that it wrote. |
| Calendar's notification permission revoked, next reminder | Calendar held the alert and did not confirm. Control posted it. |
| Calendar force-stopped after confirming, Control running | Calendar's process came back, its alarm was set again, and it posted at the reminder's time. Control posted nothing. |

Snooze, a reboot, an update of either app, Doze, a restricted Calendar after confirming, two
reminders at the same minute and a phone were not checked here. §7.2 and §7.3 have them.

**Open after P2.**

- **A Calendar that stops being able to deliver after it confirmed** keeps Control skipping
  what it already confirmed, for up to the lease, because a refresh that cannot deliver never
  renews. The cases: notifications turned off, battery use set to restricted, Calendar's
  storage cleared (record and lease gone, Control's entries still stand), and on API 31 and 32
  the exact-alarm permission revoked (the OS kills the app and cancels its alarms without
  marking it stopped). Nothing lets Calendar withdraw a confirmation. A fourth op would
  (`apiVersion` 4, additive). Seen on devices and accepted as it stands, §7.3.
- ⚠ **Not bounded by the lease:** a phone that holds back a cold app's alarms while reporting
  it unrestricted. Calendar keeps confirming and posts late every time. Delivery moved from
  Control's process, which a foreground service keeps alive, to a cold app. Only the phone
  pass (P4) can say whether a shipping OEM does this.
- **A confirmation Control records more than a minute after Calendar noted its lease** leaves
  a sliver at the lease's far edge that neither shows. The margin is one minute and the call
  measured 80 ms.
- **Tests that do not exist.** `HandoffRulesAgreeTest` pins the two rules against each other
  over a grid. Nothing tests the refresh when Control answers "the plan moved on" or does not
  answer, two refreshes at once, or a cancelled one: the harness cannot change a row between
  the fetch and the confirmation.
- **An exact-alarm permission granted later** does not upgrade alarms already set inexact
  until the next process start.
- **A frozen Control.** Calendar now calls Control from the background at every process start
  and signal. `core-client-push-freezer.md` records that a call into a frozen Control can kill
  it. Not seen in this run, and not looked for.
- **The manifest in Control's Apps screen is per app**, so iOS and desktop Calendar now list
  three operations they never call.

### 12.7 P3 as built

Q3 as proposed: Control plans again on `ACTION_TIMEZONE_CHANGED`. `ReminderZoneChangeReceiver`
queues one run of `DeliverDueReminders` as expedited work. Nothing else was needed: the op
already reads the device's zone on every run, a moved reminder is a new firing (the instant is
part of its delivery key) that no confirmation holds, and the changed revision is what signals
Calendar. Calendar listens for nothing new.

**Tests.** A floating event's reminder moves by the zones' difference and the holder is
signalled; Control shows the moved reminder until the holder confirms again; an event with its
own zone does not move and causes no signal; the receiver queues one run for a zone change and
none for another broadcast.

**Checked on an emulator, 2026-12-26** (API 37, airplane mode, no events). With Control
running, a zone change queued the run and it finished within about 150 ms. ⚠ With Control
killed or force-stopped its process was running again after the change, but the log did not
show whether the run came from this receiver, so those two cases are not established. A
force-stopped app is not sent broadcasts; there the next process start and the daily plan
(§4.5) are what plan again.

**Open.**

- ⚠⚠ **A reminder the change moves more than five minutes into the past is shown by nobody.**
  The moved firing is new, so this device was never waiting for it, and §4.5's late rule shows
  a late reminder only if it was. Calendar drops its old alarm on the signal. A floating 10:00
  event with a 30-minute reminder, the zone going from Berlin to Helsinki at 08:45: the
  reminder is now 09:30, fifteen minutes ago, the event is still ahead, and nothing is posted.
  Any eastward change loses the floating reminders in the skipped stretch. A test pins this.
  Closing it means telling a firing the zone moved from one the user moved, which the late
  rule deliberately leaves out.
- **Shown twice across a change** (by reading, not tried). A reminder shown in the old zone,
  whose instant the change moves ahead of now, comes back in the plan as a new firing. Whoever
  is answerable for it then shows it again: Calendar if it confirms the new plan, Control
  otherwise.
- **The new zone being used was not seen on a device.** The emulator run had no events. Android
  resets a live process's zone by a call of its own, not ordered against the broadcast; the
  hop through queued work makes reading the old zone unlikely, not impossible.
- **Android only.** iOS hands the OS absolute triggers and desktop plans from its own loop;
  neither was looked at here.
- **A clock change** (`ACTION_TIME_CHANGED`) is not listened for. Reminders are absolute
  instants and the alarms follow the wall clock.

