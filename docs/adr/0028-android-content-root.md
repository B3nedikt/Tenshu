# ADR 0028 — Android file content lives in its own directory

- **Status:** Accepted.
- **Date:** 2026-11-22
- **Relates to:** [threat model](../sync/threat-model.md) T-C-20 and the shared-realm storage line,
  [`file-content-addressing.md`](../proposals/file-content-addressing.md),
  [House Rule 9](../../AGENTS.md) (after release, losing a store is data loss).

## Context

`AndroidFileDatabaseImpl` resolved logical paths under `context.filesDir`, and Control keeps its own
state in that directory: `objects.db`, its `-wal`, `-shm` and `.lock` sidecars, the trace logs beside
them, `.previews/`, and a library's `profileInstalled`. Keeping every path inside `filesDir` is
therefore not a sufficient boundary, because that directory holds Control's state as well as file
content.

The store needs two rules:

- A logical path can name file content only, never Control's own state.
- A reply across IPC opens a host file only for a handle the store created.

## Decision

**1. Content lives in `<dataDir>/content`, beside `filesDir`.** Logical paths resolve under that
directory, and `getFile` opens nothing outside it. Desktop (`<data-dir>/content`) and iOS (a content
subdirectory) already have this shape. Readers that need a host path, such as the model locators, ask
`AndroidFileDatabase.contentRootLocation()`.

The root is beside `filesDir` rather than inside it because no earlier path can already be there.
Inside, a user folder called `content` would be indistinguishable from the finished root, and its
files would answer for paths at the root of Drive.

**2. Existing content moves once, at process start, as a throwaway migration.** While the root does
not exist, `AndroidContentRoot` renames every entry that is not Control's own into a temporary
directory beside `filesDir`, then renames that directory to the root. A process death resumes the
same steps. A move that cannot finish, including one whose directory listing failed, raises from the
file store instead of reading as "no such file".

With few users, losing local bytes is acceptable, because synced files are fetched again. The move
therefore carries no marker, durability ordering or conflict handling. It renames instead of deleting
because it runs on the main thread at startup: a rename costs one call per top-level entry, while
deleting a library costs one per file.

**3. The inventory of Control's state is frozen.** `isControlState` lists what earlier builds kept in
`filesDir` and needs no further entries, because the move finishes before dependency injection
starts and never runs again once the root exists. An unrecognised entry counts as content.

**4. A reply opens only a handle this store minted.** `tokenize` delivers a `FileByteArrayDto` and
refuses any other `FileByteArray`, because that one was parsed from a client's request and its
`fileId` is whatever the client wrote. Nothing legitimate depends on this: a client that re-sends a
value it received serializes the content there, never a path.

## Alternatives

**Reserve Control's file names and keep the root at `filesDir`.** This needs no move, and was
rejected for how it fails. The list would have to grow with every file Control or a library ever
adds, and one forgotten name silently reopens this problem. It would also tell users they cannot
keep a file called `objects.db` or a folder called `datastore` at the root of Drive. With a separate
root, the list exists once, for the move, and a mistake in it cannot expose anything later.

## Consequences

- **A downgrade does not see moved content.** An older build looks in `filesDir`, finds nothing, and
  treats synced files as not downloaded. Bytes it then writes at the old location are not picked up
  by a later upgrade, because the root already exists.
- **A power loss during the move can lose local bytes.** Entries it strands are fetched again, their
  old copies stay on disk unused, and a file that had not been uploaded yet is lost.
- **A user file whose name is exactly one of Control's** stays where it is and is no longer
  reachable. On disk it cannot be told apart from Control's file of that name, and for the store
  files it could not have coexisted with a working store.
- Side-loaded models now go under `<dataDir>/content/inference/models/`. Their locators read the root's
  location, which never raises, so a stuck move shows models as not installed instead of failing
  unrelated operations.
- `MoveFile` asks the store for the source before its first mutation, so a store that cannot answer
  refuses the move with the row still in its folder.
- `FileByteArrayDto` handles are not persisted. They live for one process, and the move runs before
  the first one is minted, so no handle from before the move can be presented afterwards.

## Verification

- `AndroidContentRootTest` kills the move before every rename and requires the same result. It also
  pins a failed listing and that a finished move never runs again.
  `AndroidFileDatabaseConfinementTest` and `AndroidClientConnectionTest` pin the boundary and the
  reply rule. Each check was removed in turn and its test went red.
- Upgrade on an emulator, from a build with the old layout to this one: seeded content stayed
  readable at its logical paths, Control's state was out of reach through the file store and across
  IPC, and Control restarted cleanly.
