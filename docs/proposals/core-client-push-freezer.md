# Control's pushes into a frozen app

- **Status:** design only (2026-12-15). Nothing here is built. F0 (§6) is the next step, and it is
  a measurement, not code.
- **Scope:** Android, the Binder channel from Control **to** an app (`IClientInterface`,
  `AndroidClientConnection`). Desktop UDS, iOS route 1 and the JS bridge have no app freezer and
  are untouched.
- **Related:** [`core-client-resubscription.md`](core-client-resubscription.md) (R9 outcome classes
  and the token rule, §4.8), [`core-schema-evolution.md`](core-schema-evolution.md) §6 (the
  announce), `tech-debt.md` *Android freezer kills apps that Control pushes to* and *Synced Folders
  on WorkManager* item 1.

## 1. What happens

Android freezes a cached app's process. Two of its rules meet our IPC:

| | Kill reason in logcat | Cause | How we know |
|---|---|---|---|
| **A** | `Sync transaction while frozen` | A synchronous Binder call arrives at a frozen process. The caller sees a failed transaction; the callee is killed. | Reproduced: `adb shell am freeze --sticky app.tenshu.drive.android` with Drive's listings live; Control's next push killed Drive 0.7 s later. |
| **B** | `Kill app due to repeated failure to freeze binder`, `excessive binder traffic during cached` | The freezer cannot freeze a process with a Binder transaction outstanding; it retries, then kills. | Seen once in four `android-smoke.sh` runs (Drive, adj 910, 2026-12-15); not reproduced on demand. |

Every push from Control into an app is synchronous: `callback`, `callbackShared`, `receiveFile`
and `receiveSharedMemory` are plain AIDL methods. So every live subscription (a listing, storage
status, sync health) can trigger **A** in its app, and every push in progress while the freezer
runs can trigger **B**.

⚠ **Today a failed push makes it worse.** A push into a frozen app fails at Control as a
`DeadObjectException` with the binder still alive, so R9 classes it `Failed`, and `refuse` sends a
second synchronous call carrying the stream's typed `End`. If that fails too, `HeldEnds` retries
it on a timer, eight times over about two minutes: each retry is another **A**.

⚠ **The kill does not end it.** `AndroidClientConnection` binds each app with `BIND_AUTO_CREATE`.
That binding outlives the app's process, and Android restarts a bound service whose process died,
then calls `onServiceConnected` again. In the reproduction Drive was back under a new pid within
10 s. `tryRebind` is not the cause; against a live binding it does nothing. A cached app that keeps
receiving pushes can loop: started, cached, frozen, killed, started.

### 1.1 Which versions

- **Android.** Both kills were seen on Android 17 (API 37), the only version measured. The freezer
  exists from Android 11 but was off or device-dependent at first. "Android 14 and later" is the
  working assumption for where it is on by default, **not measured**: F0 pins the floor on one
  older emulator.
- **Our apps.** Every release so far: the push path has been synchronous from the start. F1 needs
  both sides updated (an app at revision 2 and a Control that asks). F2 is Control-only, so on API
  36 and later it narrows the problem for apps that have not updated too, which matters for apps
  updated separately from Control (F-Droid, direct APKs).

## 2. Why it is rare today

Control's binding lifts the app to Control's own priority. On the emulator a backgrounded Drive
moved between adj 200, 250 and 700 (`dumpsys activity processes`) and never reached the cached
band, even with eight other apps opened over it for three minutes. An app is frozen only once
**Control** itself is cached, so the kills cluster around Control going idle: a phone in a pocket,
or the end of a smoke run. That is why they read as flakes.

## 3. Goals

1. A push never kills a frozen app (**A**).
2. Control's pushes shorten **B**'s window rather than make it.
3. An app that is killed anyway is not restarted by Control just to receive pushes.
4. An app older than the Control it talks to keeps today's behaviour, never a silent loss.

Not a goal here: long synchronous calls from an app into Control (§5).

## 4. Design

### 4.1 One-way push methods, `IClientInterface` revision 2

Append `oneway` twins of the four push methods to `IClientInterface` (append-only: a method's
transaction code is its position). An app that implements them reports
`BinderIpc.CLIENT_REVISION = 2`. All four are void with `in` parameters only, so they are legal
one-way methods, and the app's guard (`requireControl`) reads only the calling uid, which one-way
calls carry.

- **All four, for stream pushes.** An element whose file token travelled through a synchronous
  `receiveFile` would still meet **A** on the carrier. One-way transactions from one thread to one
  Binder node are delivered in the order sent, so "carrier before element" holds when both are
  one-way.
- ⚠⚠ **Not for the call-reply path.** `tokenize` has a second caller: `ProxyGateway.call` puts
  file tokens into the **reply** to the app's own call on `IProxyInterface`. That reply travels on
  a different node from the carrier, and one-way ordering says nothing across nodes, so the app
  could read the reply before the descriptor arrives: exactly the "descriptor not in cache"
  failure R9's token rule exists to prevent. The reply path keeps the synchronous carriers. It
  does not need one-way: the app is blocked in its own call, so it cannot be frozen. `tokenize`
  gains a mode.
- **The inline limit drops.** One-way transactions share the receiver's async buffer, half of its
  ~1 MB transaction buffer, with every other one-way caller. `CALLBACK_INLINE_LIMIT_BYTES`
  (128 KiB) for the one-way path should sit well under that; anything larger goes through the
  shared-memory twin, as today.
- ⚠ **Carriers pinned while queued.** Below API 36 nothing stops Control sending to a frozen app,
  and each queued one-way `callbackShared`, `receiveSharedMemory` or `receiveFile` keeps its
  memory region (up to 64 MiB, charged to Control) or file open in the kernel until the app
  thaws. The async buffer bounds the transactions, not what they carry. F1 needs a per-connection
  bound on outstanding one-way carriers, by count and bytes.
- **What `Delivered` means changes.** Over one-way it means "queued in the kernel", not "the app
  took it". The comments that rely on the synchronous meaning (the token rule in `tokenize`, the
  close-after-return in `SharedMemoryCarrier`) must be reworded; closing stays safe because the
  kernel holds its own reference.
- **What one-way loses: the guard's refusals.** Control still sees a dead binder and a refused
  allocation. It no longer sees the app's stub throw. The stub throws only from its guard: a
  `SecurityException` for a caller that is not Control, an oversize region (Control caps that
  before sending), or a region it cannot map. Over one-way those are logged in the app and
  nothing else. For a genuine Control they do not occur. A frame the app cannot parse was never
  reported back: the app parses later, in its push lane, and drops a bad frame with a log line
  (`RemoteBinaryTaskExecutor`). The app cannot end a subscription on a refused frame either: it
  cannot attribute unparsed bytes to a subscription, and acting on a stranger's frame would be a
  denial-of-service hole. ⚠ The comment in `AndroidClientConnection.transact` that names "a parse
  failure Binder carried back" is wrong today and should be fixed with F1.

### 4.2 The gate is `ipcRevision()`, asked once per connection

The app side exists: every app answers `ipcRevision()` (`BinderIpc.CLIENT_REVISION`, today 1).
Control has never asked, because nothing past revision 1 existed. `AndroidClientConnection` asks
in `onServiceConnected`, keeps the answer with that binder, and uses the one-way methods only at
2 or above. Anything below 2 takes today's synchronous path, including a throw or an older stub's
empty reply (which parses as 0; no shipped app is that old).

⚠⚠ **It must ask.** A transaction code an older stub does not know is answered with an empty
reply that reads as success, so an ungated one-way call to an old app loses the message without a
trace (`deliver`'s KDoc already warns about this).

The query is itself a synchronous call into the app, on Control's main thread. The app has usually
just run when `onServiceConnected` fires, but not always: a second bind of the same intent gets
the cached binder without an `onBind`. On API 36 and later, skip the query while the app is
frozen (§4.3) and ask on thaw.

**Why not the announce, or the fence.** E1's announce is the version negotiation we already have,
and its floors are what fence an app. It is the wrong carrier here:

- It negotiates **schema** service versions and is transport-agnostic on purpose
  (`core-schema-evolution.md` §6.1); this is one Binder interface's method set, which desktop UDS
  and iOS route 1 do not have.
- Its envelope is frozen (§6.2 there): since the Play build a new field means a new operation id.
- It travels on the app's binding to Control (`IProxyInterface`). The pushes use Control's own
  binding to the app, and `ipcRevision()` on that binder answers the question directly.
- Fencing, i.e. raising a floor, would refuse an old app outright and tell the user to update, for
  a change whose fallback works. Fence for incompatibility, not for an optimisation.

### 4.3 Hold pushes while the app is frozen (API 36)

API 36 adds `IBinder.addFrozenStateChangeCallback`. It also needs the kernel's binder freeze
notifications, so a registration that throws is treated as "below 36". Where it works,
`AndroidClientConnection` registers it on the app's binder and, while the app is frozen:

- sends nothing: no element, no carrier, no `HeldEnds` retry (its timer must check the state too);
- holds outgoing messages as `Data`, **before** serializing: `tokenize` sends carriers during
  serialization, so holding bytes would already have sent them. The bound is in estimated bytes;
- on overflow, drops the held elements of the streams involved and holds **one typed `End`** per
  stream instead (the existing `HeldEnds`). The app's subscription sees a failure on thaw and
  resubscribes through R1b's retry. ⚠ Never coalesce elements by value: stream elements are
  deltas, and "latest per id" is right only for some streams;
- on thaw, sends held ends first, then the held messages in order.

The callback arrives after the freeze, not with it, so a synchronous push in that gap still meets
**A**. For revision-1 apps F2 therefore **narrows** **A**; only F1 removes it.

Below API 36 there is no signal. One-way messages queue in the kernel while the app is frozen; if
the async buffer fills, the send fails, which is R9's `Failed` and ends that stream with a typed
error. Revision-1 apps below API 36 keep today's exposure.

### 4.4 Let a killed app stay down

Two changes, both in `AndroidClientConnection`:

1. **Unbind on death**, in the death recipient and in `onServiceDisconnected`, instead of
   `tryRebind`. Only dropping the binding stops Android restarting the app's service (§1).
2. **Stop queuing for a dead binder.** Today `send` queues every element without tokens while the
   binder is gone, with no bound, and `drainQueue` delivers it into the restarted process: the old
   session's deltas, plus any queued cross-app `OpenTargetRequest`. Once the restart stops, that
   queue would grow until the app returns. Queue only before the first `onServiceConnected`.

Nothing else is needed for the return: when the app's next process makes its first call,
`ClientRegistry.getSessionContext` sees a new pid, destroys the old session (which unbinds and
clears the queue) and mints a new connection that binds in `init()`. The new process subscribes
afresh. Launch tickets do not depend on the restart: `sendLaunchTicket` never queues, and target
delivery pushes only while connected.

⚠ A queued `OpenTargetRequest` for a killed app is lost by this. Today it reaches the restarted
process; F3 must decide whether that delivery matters (§8 Q2).

## 5. The other half: long calls from an app into Control

**B** also comes from an app's own synchronous calls into Control. A read over Binder is a
blocking transaction the client awaits as a `Deferred` (`core-background-processing.md`,
`awaitBlockingCallOrCancelRemotely`), so an upload or a long read keeps a transaction outstanding
for its whole length. That can block the freezer on either side, and **Control** is the costlier
victim, because every app loses its proxy. `tech-debt.md` *Synced Folders on WorkManager* item 1
measured exactly that: Drive's backup loop uploading after its job ended, and **Control**, cached
with the call outstanding, killed. One-way pushes do not touch it. It needs the backup loop to stop
draining in the background, and possibly a cap on how long a background app may hold a call. F0
decides which side the smoke kill was on.

## 6. Phases

| Phase | What | Done when |
|---|---|---|
| **F0** | Measure. Reproduce **B** on the emulator by letting Control go cached with an app subscribed, and record which transaction was outstanding (a debug log in `deliverTo` and in the app's transport; the kernel's binder debugfs needs root). Repeat **A** on one pre-Android-14 emulator. | Each kill path has a named call, and the Android floor in §1.1 is measured. |
| **F1** | Revision 2: the one-way twins for stream pushes, the `ipcRevision()` query, the lower one-way inline limit, the bound on outstanding carriers, `tokenize`'s two modes. | §7's freeze test passes for a revision-2 app; a revision-1 stub keeps the synchronous path; the reply path still uses synchronous carriers. |
| **F2** | §4.3, behind an API-36 check and a registration that may throw. | On API 36, a frozen app receives no transaction from Control until it thaws, including `HeldEnds` retries. |
| **F3** | §4.4. | A killed app stays down until it next calls Control; nothing is queued for a dead binder. |

F1 changes no schema and no stored or wire composite, so House Rule 9 does not apply; the AIDL's
append-only rule does. No threat-model asset moves.

## 7. Verification

- **Host tests** (`AndroidClientConnectionTest`): an app answering 1, answering 2, answering 0, and
  throwing on `ipcRevision()`; the one-way path used only at 2; a call reply's tokens still on
  the synchronous carriers. Mutation-check the gate: with the query removed, the revision-1 test
  must go red.
- **Emulator:** `adb shell am freeze --sticky <app>` with a listing open, push for 30 s, then
  `am unfreeze`. Today the app dies; after F1 (revision-2 app) it must survive and the listing
  must catch up. For F3: kill the app (`am kill` while cached) and check it stays down.
- **Smoke:** `android-smoke.sh` already fails on the kill, but only about one run in four.

## 8. Open questions

- **Q1.** What bounds for §4.1's outstanding carriers and §4.3's held messages? Start from the
  largest listing page, measure in F1/F2.
- **Q2.** Does a cross-app `OpenTargetRequest` queued for a killed app need to survive (§4.4)? If
  so, it needs its own path, not the stream queue.
- **Q3.** Do the inline and shared-memory twins keep their relative order? Both are one-way calls
  from one thread to one node, so they should; F1's tests must pin it.
