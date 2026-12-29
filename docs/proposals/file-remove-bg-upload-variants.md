# Removing the four Bg upload operations

**Status:** BUILT (2026-12-25): R1, R2 and R3 (§8, §9, §10). The four ops are gone.
⚠ §2 and §3 describe the code **before** R1 and R2, §8's note on the cancel order is superseded
by §9, and §9's "the four Bg ops still exist" by §10.

**Why:** `UploadFileBg`, `ReplaceFileBg`, `UploadSourceFileBg` and `ReplaceSourceFileBg` are copies
of `UploadFile`, `ReplaceFile`, `UploadSourceFile` and `ReplaceSourceFile`: the same parameters,
the same implementation, a different trait. [`core-task-composite.md`](core-task-composite.md) §7
says the folder upload "would simplify to the generic surface once this lands"; the task surface
landed (TS-3 to TS-5) and the copies stayed. This doc says what they still do that the task
surface does not, and the order in which they can go.

## 1. What a Bg copy is

- It carries `BackgroundOperation` and no `IoOperation`, so `DefaultInteractorProvider` resolves
  it to a `CancellableTaskInteractor`: the call runs in `clientScope`, and the caller holds a
  `TaskHandle` with `await()` and `cancel()`.
- `TaskHandle.cancel()` sends the transport's out-of-band cancel (`TaskTransport.cancel(taskId)`),
  and `ProxyGateway.cancel` cancels the request's job in the proxy. That is the whole reason the
  copies exist: stop pressed during a 2 GiB file stops the proxy, not only the client's wait
  (`drive-folder-upload.md` §5c).
- Every caller wraps the handle the same way, `awaitOrWireCancel()`: await, and on the caller's
  cancellation send the cancel and rethrow.

## 2. Who calls them

| Caller | Op | In a task block? |
|---|---|---|
| Drive folder upload (`TenshuFilesRepository.attemptUpload` / `replaceExisting`) through `FilesRepositoryPlatformDelegate.*Cancellable` | desktop: all four; Android and iPhone: the two `Source…Bg` ops | yes, `withBulkUploadTask("drive/folder-upload")` |
| Backup and synced folders (`RealmBackupDataPlane`; Photos on the iPhone through `IosBackupUploadSource`) | `UploadSourceFileBg` | yes, `withBulkUploadTask("drive/synced-folders")` |

No other caller: none in `web/`, the JS SDK, Swift, Takeout, share-in or Control.

⚠ `withBulkWriteTask` runs its block **bare** when the task cannot be registered: an older
Control, a runtime with no sync client module, a proxy that is not reachable (`BulkWriteTask.kt`),
and `BackupDataPlane.withBulkUploadTask`'s default. A Bg op is cancellable there too; a plain one
is not.

The plain four serve single uploads from a screen, Control's bridges (`ControlFileBridge`,
`FolderWatcher`, the Linux and Explorer mounts), Photos' edited copy, the JS SDK, and Takeout's
photo import. A plain call is not stopped by its caller's cancellation, on purpose: a write
started from a closing screen relies on that (`DefaultInteractorProvider.buildTaskInteractor`).
⚠ `TakeoutPhotoImporter` calls plain `uploadFile` **inside** `withBulkWriteTask`: it is §3's
unstoppable case today, and R1 changes it.

## 3. What the task surface does today, read from the code

A plain `IoOperation` called inside `withTask` already rides the cancellable envelope with the
task's id (`executeAsyncCancellable(task, withTask.taskId)`), so the proxy registers it in
`ProxyGateway.inFlight` under `(clientId, taskId)` exactly as it registers a Bg call. What is
missing is the cancel:

- **Nobody sends it.** `UnixSocketTaskTransport.callCancellable` and
  `BinderTaskTransport.callCancellable` send nothing when their caller is cancelled; only
  `cancel(taskId)` does, and only a `TaskHandle` calls that.
- **Cancelling the task does not either.** `BackgroundTaskHandle.cancel()` is
  `TransitionTask(CANCEL)`, and `TaskOpsImplementations` moves the task's row to `CANCELLED` and
  touches no in-flight call; a lease that expires marks the row `FAILED` and holds no job. ⚠ `core-task-composite.md`'s header says task-cancel "can cancel an
  in-flight constituent call": for a Bg call that is the handle's doing, and for a plain call it
  does not happen.
- **On Android the caller cannot even unwind.** `BinderTaskTransport.callCancellable` is one
  blocking binder call inside `withContext(Dispatchers.IO)`: a cancelled caller waits for the
  file to finish (the AIDL method is blocking; only `cancel` is `oneway`). The Bg path does not have this, because its call lives in `clientScope` and the
  caller only awaits a deferred.
- **In-process runtimes are fine.** `LocalTaskExecutor.executeAsyncCancellable` runs the op in a
  `supervisorScope` of the caller's coroutine, so the caller's cancellation is the op's
  (iPhone route 1, the JS SDK, the test harness).

On desktop a closed socket does stop the call; a cancelled caller closes nothing.

So today, replacing a Bg call with its plain twin inside a task block would bring back the bug
the copies were made for, on Android and on desktop. ⚠ Read from the code by two
readers; no test was written for it.

## 4. The change

**R1. A plain call inside `withTask` stops with its caller.** In
`DefaultInteractorProvider.buildTaskInteractor`, the `WithTaskElement` branch runs the call the
way the Bg interactor does (in `clientScope`, awaited), and on the caller's cancellation sends
`executor.cancel(taskId)` **and cancels the deferred** before rethrowing, as `TaskHandleImpl.cancel`
does: the desktop server sends no reply to a cancelled call, so a call left alive in `clientScope`
waits for ever, and in-process the deferred's cancellation is the only cancel there is.
`UserInitiatedElement` is captured from the caller's context before the hop, as `getInteractor`
does for a Bg op; the backup sets it. Outside `withTask` nothing changes: a plain call is
still not stopped by its caller.
- Test first, red before the change: over the socket transport (the harness of
  `PhaseL2CancellationTest.socket_cancel_frame_stops_the_server_side_coroutine`), a plain op
  inside `withTask`, the caller cancelled mid-call, the proxy's coroutine observed to stop. And
  its twin: the same call outside `withTask` is not stopped.
- ⚠⚠ It reaches every plain `IoOperation` in every `withTask` block, not uploads alone:
  `createFolder`, and the Fit, Timeline and Takeout imports. Each of those writes becomes
  stoppable mid-call by its caller's cancellation. Each block's cancel path is read before R1
  lands (what a half-done call leaves behind), or R1 is narrowed to ops that opt in: §6.
- ⚠ The in-flight registry is keyed `(clientId, taskId)` and overwrites on overlap, so calls
  under one task must be serial. The upload loops are; the other blocks were not checked, and R1
  checks them. A cancel that arrives with no call in flight is parked and
  kills the task's **next** call (`pendingCancels`: no expiry, a 256-entry cap): R1 must send it only while its own call is
  outstanding.
- No wire change and no schema change: the envelope and the cancel frame are the ones Bg calls use.

**R2. The callers move.** `FilesRepositoryPlatformDelegate.uploadPlatformFileCancellable` /
`replacePlatformFileCancellable` and the backup's data plane call the plain ops and return their
result; `awaitOrWireCancel` and the `TaskHandle` in those signatures go.
- ⚠ The bare fallback (§2) loses its cancel. Either the bulk loops refuse to run bare, or the
  loss is accepted and written down: §6.
- The iPhone's background upload session (`ios-drive-parity.md`) is not read for this doc; R2
  starts by reading it.

**R3. The four ops go.** Their schema entries (`FileServiceCommonModule`), the four RO classes
and their lines in `FileServiceClientModule`, the four `:file-service` files, the factory lines
(`FileServiceProxyImplementationFactory` and the JVM, Android and iPhone ones), `file-agent.md`'s
mention, the tests that call them (`JvmSourceFileUploadTest`, `AppIntegrationTestUtils`), and
their four `api` lines in `schema-shape-baseline.txt`, regenerated. No permission table names them.
- House Rule 9: an op removed is a reshape of the file service's interface. `apiVersion` goes
  up and `apiFloor` with it; `version` does not move (nothing stored or synced changes). An app
  built before R2 calls an op a newer Control no longer has, so R3 ships at least one release
  after R2, or with the floor raised in the same release and the clients in lockstep.

## 5. What it buys and what it does not

- Four operations, four RO classes and about eighteen files fewer; one upload path per source
  kind instead of two; the next bulk feature gets cancellation from `withTask` and adds no op.
- It does not change what a user sees. It does not make a single upload from a screen
  cancellable: that stays a decision of its own.

## 6. Decided (2026-12-25)

1. **R1's reach:** every plain call inside `withTask` stops with its caller. One rule, and a bulk
   import the user cancels should stop. No opt-in trait.
2. **A bulk upload whose task could not be registered** (§2 lists when) keeps running bare, with
   a file in flight no longer stoppable once R2 lands: with clients and Control in lockstep it is
   the unreachable proxy, where the upload fails anyway.

## 7. Not verified

- §3 is read from code. R1's test is what proves it, in both directions.
- EPC (third-party apps, `EpcTaskTransport`): its `cancel` forwards to the inner transport, read
  only. ⚠ New with R1 and narrow: the cancelled caller's next call can seal on another thread
  while the abandoned call is still before its own seal (`EpcSession.seal` advances a plain
  counter).
- The iPhone background upload session's use of `UploadSourceFileBg`.

## 8. R1 as built

`DefaultInteractorProvider.stoppingWithCaller`: inside `withTask`, over a remote executor, a plain
call runs in `clientScope` and the caller awaits it; on the caller's cancellation, while the call
is outstanding, it sends `executor.cancel(taskId)` and cancels the deferred.
`TaskCallStopsWithCallerTest` pins it over a Binder-shaped transport (a call in flight that does
not answer cancellation): stopped inside a task, **not** stopped outside one, no cancel sent for a
call that ran to its end, the user-started mark still carried.

- **In-process executors are untouched** (iPhone route 1, the JS SDK, Control's own realm-data
  reset): the op already runs in the caller's coroutine there, and stays on the caller's dispatcher.
- **The task blocks were read** (§2 and the Fit, Timeline and Takeout imports): each makes its
  calls one after another, so the registry's one-call-per-task rule holds. What changes for them:
  a cancelled import now stops the write in flight in Control, as it already did on the iPhone.
- ⚠ **Two windows leave a parked cancel for the task's next call, and the Bg path has both:** a
  call that ends between the outstanding check and the cancel, and a call cancelled before its
  request is on the wire (still connecting, announcing or serialising). The caller is already
  cancelled, so that next call would have to come from a `NonCancellable` step inside the
  block; none of the blocks has one (their terminal transition runs outside `withTask`), and a
  task id is minted per registration.
- ⚠ The cancel goes out before the deferred is cancelled, the order `TaskHandleImpl.cancel` uses.
  On Android a stopped call is answered with nothing; were that answer parsed before the deferred
  is cancelled it would read as an unintelligible reply. It needs a whole round trip inside one
  line. Not changed, so both paths stay alike; R2 is the place to swap both.
- On Android the caller now unwinds at once, so the task's `CANCEL` transition can overlap the op
  still unwinding in Control, as it already did on desktop: a save after the lane closes takes
  the per-save path.
- Only the first test of `TaskCallStopsWithCallerTest` fails without R1; the other three guard
  what must not change. ⚠ Nothing pins the outstanding check itself (a caller cancelled after its
  call ended).
- ⚠ Not tried: the real socket and Binder transports end to end (the cancel frame itself is
  pinned by `PhaseL2CancellationTest.socket_cancel_frame_stops_the_server_side_coroutine`), and
  no device. Nothing a user can reach changes until R2: folder upload and backup still call the
  Bg ops.

## 9. R2 as built

Folder upload and the backup call the plain ops. `FilesRepositoryPlatformDelegate` lost
`uploadPlatformFileCancellable` / `replacePlatformFileCancellable`, `BackupUploadSource.startUpload`
became `upload` returning a `TResult`, and `awaitOrWireCancel` is gone with its test. The desktop
delegate's second staging path (`stagedInBackground`) went with them: one `staged`, whose
`finally` removes the copy for a cancelled upload too.

- **The iPhone's background upload session does not see the difference.** It swaps the chunk store
  under the op (`ios-drive-parity.md` §16), below anything that knows which op ran. In-process, a
  plain call inside the task already ran in the caller's coroutine (§8).
- **The cancel order is swapped in both paths**, `stoppingWithCaller` and `TaskHandleImpl.cancel`:
  the client-side wait is cancelled, then the cancel is sent. §8's Android note no longer applies.
- ⚠ **Outside a task a file in flight is no longer stoppable** (§6.2): the bulk loops when their
  task could not be registered. That includes the iPhone, where a plain call outside `withTask`
  runs in the session's scope and not the caller's. ⚠ On Android the bare case loses more than
  that, read from code and not run: the call is one blocking transaction, so a cancelled caller
  does not unwind until the file is done; it is parented to the client's session, so an unbind
  cancels it; and it is not counted for the foreground-service promotion (a Bg call minted its
  own id and was). §6.2 reasoned from the unreachable proxy; a registration that fails while
  Control is reachable gets all three.
- ⚠ On desktop a cancelled caller's `finally` removes the staged copy at once. Inside a task
  Control has been told to stop. Outside one (the bare bulk case, and a single upload from a
  closing screen, which predates R2) Control is still reading the copy; what its upload does
  then was not traced.
- ⚠ The four Bg ops still exist and still work: an older Drive against a newer Control calls
  them. `TaskHandleImpl` keeps two production users, `AwaitInviteAck` and `AwaitPairing`, so the
  swapped order is also pairing's cancel.
- What pins it: `UploadSourceReadFailureTest`'s `*_cancellationPropagates` cases now run through
  the plain delegate methods (a stop is rethrown, never reported as a failed file), R1's
  `TaskCallStopsWithCallerTest` for the stop in the proxy, and
  `DesktopStagedUploadIntegrationTest.aCancelledUpload_leavesNothingStaged` for the staged copy.
  ⚠ That last one cancels outside a task and does not choose where the cancel lands. No test
  runs a staged upload cancelled inside a task through a real proxy.
- **Run on an Android emulator (2026-12-25), over the real Binder transport:** a folder with a
  1.4 GiB file and a small one, cancelled from Drive's progress card about two seconds in.
  Control had received about 1.0 GiB; within a quarter of a second of the cancel its incoming
  directory was empty, nothing was stored, the small file was never sent, and neither app died.
  The folder itself, created before the file, stays. ⚠ No realm on that emulator, so nothing was
  in flight to a relay. Not run: the backup's Stop, desktop, an iPhone.

## 10. R3 as built

The four ops are removed: their schema entries, the four op files and four RO classes, the client
module's registrations, and the factory lines on every platform. The file service declares
`apiVersion = 8` and `apiFloor = 8`; `version` stays 7 and no migration step is added, since
nothing stored or synced moved. `schema-shape-baseline.txt` lost the four `api` lines and pins
`7|8|8`.

- ⚠⚠ **The floor cuts off every older app that registers the file service, not Drive alone:**
  Drive, Photos and Timeline, and on the iPhone's remote-Control path the Drive, Fit and Timeline
  clients. Such an app is told it needs updating and every op of its session is refused.
  Timeline never called a Bg op and is cut off all the same: the floor is the service's, and
  `SchemaShapeBaselineEnforcementTest` accepts no lower one for a removal. An app that does not
  register the service (Fit, Maps, Mia, Mail, Home, Calendar, Contacts on Android and desktop) is
  still served. Apps and Control ship together (House Rule 9's lockstep).
- `BackgroundOperation`, `TaskHandle` and the cancellable interactor stay: `AwaitInviteAck` and
  `AwaitPairing` use them.
- The browser is not affected: it runs the proxy in-process and never called a Bg op, and
  `scripts/check-web-schema-versions.py` reads data versions, which did not move.
