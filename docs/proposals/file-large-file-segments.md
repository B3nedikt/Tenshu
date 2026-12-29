# Large files as segments: the quota is the only upload limit

**Status:** ACCEPTED (2026-12-24). Built: the read side and the upload itself (§11). ⚠ The upload limit still stands (`LargestUploadBytes`), so no device writes a segmented file yet: §11.4 lists what must hold first. The three questions in §9 are answered: every recommendation taken.

**Why:** an upload stops at `LargestUploadBytes`, a little under 8 GiB
([`file-streaming-upload.md`](file-streaming-upload.md) §6h). Nobody chose that number. The relay
takes one content object's references in one description of at most 4,096 (`MAX_REFS_PER_EDGE`),
and content never described can never be freed. The maintainer's rule (2026-12-24): **the quota is
the only limit a user should meet**, and the limit goes **on the client**, with no new relay
endpoint and no larger request.

---

## 1. The idea in one paragraph

A file over the limit is stored as several content objects, its **segments**. Each segment is an
ordinary content object: its own 2 MiB chunks, its own manifest, its own description, each under
the relay's cap. Their ids are derived from the file's content id and the segment's number, by
the function thumbnails already use (`deriveContentId`). The file row names every segment to the
relay as an edge, so the relay keeps them while the row lives and frees them when it goes. A small
**segment index** at the file's own content id says how many segments there are and what each must
hash to. A file at or under the limit is stored exactly as today.

A picture is already this shape: its original, each thumbnail size and its text are separate
content objects with ids derived from one content id, each named by the row. Segments are the same
mechanism with one difference: their number depends on the file's size, where thumbnails are a
fixed set the schema names.

## 2. Prior art

How systems that store one file as many encrypted or content-addressed pieces handle the list of
pieces outgrowing one object. Researched 2026-12-24; sources are the systems' own documentation.

| System | Shape | What it teaches |
|---|---|---|
| S3 multipart, Backblaze B2 large files | Flat parts, one "complete" naming every part in order | Parts first, the tying record last. B2's finish takes every part's hash "as a double-check that the right parts were uploaded in the right order, and that none were missed". S3 never expires an unfinished upload: orphans need a rule. |
| OpenStack Swift large objects | Flat segments under a manifest (1,000 segments, 8 MiB); manifests may nest | A manifest found by **listing** (DLO) is unsafe; the explicit list (SLO) replaced it. Deleting the manifest leaves the segments. A segment deleted under a live manifest breaks the download midway. |
| Proton Drive | Flat block list per revision, a signature over the block hashes | The list is authenticated as a whole, not block by block. |
| Tahoe-LAFS | Flat segments under a Merkle tree; the signed root covers the length and segment size | A reader can verify one segment without the rest. Old clients read only the old format, by an explicit format marker. |
| Dropbox | 4 MB blocks, a block list committed after the blocks; the server answers which it still needs | Resume is per piece, from a list. |
| Keybase KBFS, IPFS UnixFS | A **tree**: indirect blocks point to blocks | Trees appear where every stored object must be one bounded, content-addressed block. KBFS marks files of a newer tree shape with a data version so older readers refuse. KBFS has the client declare each reference so the server counts without reading. |
| restic, casync | One flat ordered list per file | No splitting at all where the list has no size bound. |
| borg | One archive object, capped at 20 MiB | The single index object became the next ceiling. |
| Syncthing | Grows the block (128 KiB to 16 MiB) to keep the list short | The other way out: fewer, larger pieces. |
| Cryptomator | Fixed chunks in one file; the chunk number and a per-file nonce in the AEAD's associated data | A piece is bound to its file and its position. Truncation is not covered by that alone. |

**What follows for us:**

- **Flat, two levels, no tree.** The mainstream answer where one small coordinating record is
  acceptable, and it keeps a seek to simple arithmetic. A tree buys nothing here: our objects are
  not uniform blocks.
- **Segments first, the index last**, and a reader starts at the index.
- **The index names every segment's hash**, with the count and the total size. A segment cannot
  be dropped, reordered or cut short without the index disagreeing.
- **A segment is bound to its file and position.** Here by its id: the id is derived from the
  file's content id and the segment number, and the chunk key wrap and every chunk's associated
  data already carry the id.
- **The row declares every segment to the relay.** The relay cannot read the index.
- **The index has its own bound.** At 80 bytes a segment, 4,096 segments are 330 KiB.
- **Older readers refuse.** The index is a new payload type.
- **Larger chunks are not the answer** (Syncthing). The relay's blob limit is 8 MiB, so the chunk
  could at most double, and the limit would move to 16 GiB.

## 3. The shape

### 3.1 Segment size and number

- A file of at most `LargestUploadBytes` (4,032 chunks) is one content object, as today.
- A larger file is cut at every 4,032nd chunk. Every segment is full but the last. A boundary is
  always a chunk boundary.
- Segment `k` (from 0) has the id `deriveContentId("tenshu/file-segment", contentId, "$k")`.
- The number of segments follows from `File.Size`, which already syncs and survives every row
  rebuild (`FileSliceSnapshotProducer`, `ConflictCopies`). No new slot on the row.

### 3.2 The segment index

At the file's own content id, where a small file has its manifest, a large file has a
`FileSegmentIndexPayload` (a new composite in the sync service):

- `fileId` (the content id), `propertyId`, `totalSize`, `wholeFileHash`, `segmentCount`,
- per segment: its size and its own hash (the chain over that segment's chunks, from zero).

It is encrypted and stored like a manifest, and described to the relay with one reference, itself.
⚠ The content id must hold a described object: an edge that names undescribed content pauses a
shared realm's byte drain (`SharedRealmReclaim`).

### 3.3 Each segment

An ordinary content object. Its manifest's `fileId` is the segment's id, its `totalSize` and
`wholeFileHash` are the segment's own. Its key is its own, wrapped under the realm key with the
segment's id in the associated data. So the emit, the resume record, the describe, the chunk
checks and the per-manifest size check apply to a segment unchanged, given a byte range of the
file to read.

### 3.4 The edges

The file row names, besides its eight edges of today, one edge per segment, with the property id
`"<File.Data id>/segment/<k>"`. The relay sees a property id only as an opaque tag, so it needs no
change. Segment edges are **not regenerable**: no device can remake them.

- ⚠ `ContentEdges` reads the row it is handed and nothing else. The segment edges are a function
  of the content id and `File.Size`, both on the row. A bare-composite save keeps only the content
  id (`StoredContentReferences`); it must keep the size beside it.
- ⚠ An edge left out of a push keeps its register. A save that replaces a larger file names the
  segments the old row had and the new one has not as `none`.
- `SharedFile` builds its edges by hand (`SharedFileContentEdges`) and carries the size only as an
  optional slot. A shared file over the limit must carry it.

### 3.5 Integrity

| Attack or fault | What catches it |
|---|---|
| A segment of another file served in place of this one | The segment's id is in its manifest (`ifManifestOf`), its key wrap and every chunk's associated data. |
| Two segments of one file swapped | The same: the number is in the id. |
| A segment missing, or the file cut short | The index states the count, the total and each segment's size. |
| A segment's content replaced by other valid content | The index states each segment's hash. |
| The index replaced by an older one | It carries the content id, which is fresh at every write. |
| A whole-file check | `wholeFileHash` in the index is the row's `File.ContentHash`, one chain over all chunks in order. A segment boundary is a chunk boundary, so one hasher folds across segments. |

## 4. What changes on the client

From a map of every place that takes a file's bytes for one content object (2026-12-24). One
helper, *the segments of (content id, size)*, is used by all of them.

1. **Edges.** `ContentDeclarations.edgesOf` and `declarationOf` learn the segment edges;
   `StoredContentReferences` keeps the size; `SharedFileContentEdges` likewise.
2. **Upload.** One pass over the bytes already hashes the file. The same pass folds each
   segment's chain. A fresh content id as today.
3. **Emit.** `ContentTarget` gets a byte range and the segment's hash. Segments are journalled as
   separate entries (the resume key already contains the content id) and emitted in order; the
   index is emitted when every segment is described.
   - ⚠ `drainOne` retires an entry whose content id the row does not name. It must count a
     segment of the row's content as named.
   - ⚠ Queued bytes are counted by path. N entries on one path must not count the file N times.
4. **Fetch.** `resolveContentManifest` meets an index and fetches segment after segment into
   **one** partial file at a running offset with one hasher, and promotes once, under the file's
   content id. Progress is one figure for the file.
5. **Streaming.** A segmented `ContentRangeSession`: offset to segment to chunk. The in-order
   whole-file gate takes the file's chain.
6. **Is it on the relay?** `contentResolvability` answers for the index **and every segment**.
   ⚠⚠ Two callers delete on that answer: `ReplacedCopies` removes the old local copy, and the
   offline keeper drops bytes. An answer for the index alone deletes the last good copy while
   segments are still uploading.
7. **Repair and revive.** `FreedContentResolver` treats content as repairable only under a
   `Primary` declaration, and otherwise **retires the row**. A segment edge must be repairable.
   `REPAIRABLE_PROPERTY_IDS`, `EmitGuard.currentContentOf`, `reuploadForRevive` and the two
   hand-written fallback walks (`ProxyLiveContentIds`, `ProxyDeclarableContent`) learn segments.
8. **Replaced content.** `discardSupersededContent` is told the old content's segments.
9. **Shared realms.** `copyContentToRealm`, `placeInRealm`, `readableUnderCurrentKey`,
   `reviveRealmContent`, `RealmRewrapPass.ensureCopy` and `ShareReconciler` loop over the
   segments. ⚠ A segment missed by a rewrap is unreadable to every member who joined after the
   key changed.
10. **The limit.** `LargestUploadBytes` stops being the upload's limit and becomes the segment
    size. The four checks that use it go (§5 for what replaces them).

Share links are unaffected: a link re-reads the local file and uploads it in its own format.

## 5. What the relay still bounds

No endpoint changes and no request grows. Two of the relay's constants still bound a file:

| Constant | Value | Effect on a segmented file |
|---|---|---|
| `MAX_PUSHED_EDGES` | 256 per row | 8 are the file's own, so **248 segments: 1.9 TiB a file**. The top plan is 2 TiB. |
| `MAX_TOTAL_REFS_PER_REQUEST` | 8,192 per push | ⚠ A **revive** must cover every freed content of the row in one push. A file over two full segments (16 GiB) whose content was freed cannot be revived: the push is refused every time. |

- The first is a limit only in name: a 2 TiB plan cannot hold a second file beside a 1.9 TiB one.
  The upload refuses over 248 segments with the same typed error as today.
- The second is real, and rare: content is freed when no row has named it for the grace period,
  and revived when a row then names it again (a device long offline restoring a file).
  ⚠⚠ **It is the one place where "no relay change" does not hold as it stands** (§9, question 2).

## 6. Older apps

An app that does not know segments must refuse, never misread. Three facts decide this:

- An older app that meets the index at the content id cannot decode it as a manifest. Stamped
  ahead of what the app knows, the read fails as *needs update*, the cleanest outcome. Stamped
  at the current version, the read is silently "not available".
- ⚠⚠ An older app that **renames** a segmented file pushes the new row with the eight edges it
  knows. The old row is tombstoned, the segments lose their only edge, and the relay frees them
  after the grace period. **That is data loss caused by an old app.**
- An older app that holds the bytes of a file whose content id resolves to nothing re-uploads the
  whole file under that id, over 4,096 references, never describable.

So this is a `FileService` **`version`** bump (House Rule 9), with `apiVersion` and `apiFloor`:
an older device is fenced from the realm's file rows as soon as one newer write lands, and can
neither rename nor repair what it cannot read. ⚠ The fence is the whole realm's, for every file,
not only the large ones. That is the cost of every stored-shape change here; the alternative
(§9, question 1) avoids the bump and pays for it elsewhere.

## 7. Failure and cleanup

- **An upload that stops halfway.** Its segments are described and named by no row yet: the row
  is pushed when the content is. The relay's existing rule for described content no row holds
  applies. ⚠ To verify before building: that a described segment is not freed while later
  segments of the same file are still uploading, for an upload that takes days.
- **Resume.** Per segment, from the journal, as one content object resumes today.
- **Two devices replace one large file at once**, with different segment counts. The row merges
  last-writer-wins; the loser's higher-numbered segment registers stay, since the winner did not
  know them. A leak of the loser's bytes, never a loss. Closed when any device that applied both
  rows pushes the row again and names them `none`; a reconcile pass can do that on purpose.
- **iPhone.** The background upload stages chunks and a describe "owes a wait for the background
  upload's completion". Segments multiply that debt; the iPhone ships after the others.
- **The web** stores a file as one array in IndexedDB. It can stream a segmented file and cannot
  hold one. Unchanged by this design.

## 8. Phases

1. **S1, the read side and the schema.** The index payload, the helper, the edges, the fetch, the
   stream, resolvability over all segments, the version bump. No device writes a segmented file
   yet. Tested with a segment size lowered in tests to a few chunks.
2. **S2, the write side.** Upload, emit, journal, drain, replaced content, repair. Desktop first.
3. **S3, shared realms.** Copy, place, rewrap, revive, reconcile.
4. **S4, the limit goes**, behind an opt-in run that uploads and fetches a file over two segments
   on the real desktop store, and one against the dev relay (`tenshu.xyz`): describe, push with
   the segment edges, delete, and see the bytes freed.

Each phase is its own pull request through the usual checks.

## 9. Questions for the maintainer (answered 2026-12-24: all three as recommended)

Nothing here is specific to a file type: segments are cut by size alone, below everything that
knows what the bytes are.

1. **Edges on the file row (this design) or a row per segment?**
   A hidden `FileSegment` row per segment would make each segment an ordinary row with one
   primary content: no edge limit, no revive limit, and no `version` bump. But the client would
   then own the segments' lifetime: delete them when the last file naming the content goes, across
   copies, moves and devices that sync late. That is the kind of sweep that has deleted live data
   here before. **Recommended: edges on the file row.** Lifetime is then the relay's, by
   construction.
2. **The revive limit.** Accept that a freed file over 16 GiB cannot be revived until the relay's
   per-push reference limit is raised for revives (one constant, one redeploy, no protocol
   change)? **Recommended: yes**, with the upload unaffected and the constant raised in the next
   relay deploy. The alternative is question 1's other answer.
3. **The 1.9 TiB a file** that 248 segments allow. Enough, with the top plan at 2 TiB?
   **Recommended: yes.**

## 10. Not verified

- Every statement in §4 to §7 is from reading the code, none from a run.
- Whether an older device fenced by a `version` bump can still push a rename of a row it applied
  before the bump. §6 rests on it not holding a segmented row at all.
- The relay's sweep of described content no row holds, and its timing against a long upload (§7).
- `MoveFileImplementation` was not read: that a move keeps the content id is from a comment.
- The prior art is from documentation, not from reading those systems' code.

## 11. As built

### 11.1 The cut and the edges (2026-12-24, first part of S1)

- `ContentSegments.kt` (`:core-common`): `contentSegmentsOf(contentId, size)`, the one helper.
  The cut is `ContentSegmentBytes` (= `LargestUploadBytes`), the namespace `"segment"`, the
  qualifier the segment's number in decimal. ⚠⚠ All three are part of the address and never move;
  `ContentSegmentEdgesTest` pins ids computed outside Kotlin.
- `ContentReferencing.CONTENT_SIZE`: a second, optional requirement. `File` binds it to
  `File.Size`. A type that binds none is never segmented (`Workout`, contacts, mail).
- `ContentDeclarations.edgesOf` names one edge per segment after the type's own, property id
  `"<property>/segment/<k>"`, not regenerable. A row of one content object has exactly the edges
  it had. `declarationOf` and `contentEdgeOf` answer for a segment's property id, under a primary
  property only.
- `StoredContentReferences` keeps the size with the content id across a bare save.
- `MaxContentSegments` = 248 and `LargestSegmentedContentBytes`; a test holds a full file's edges
  under the relay's 256 a push.
- ⚠⚠ **The count is total for any size.** A row is applied as a peer wrote it, and its edges are
  asked on the saving thread and inside a delete. A size no upload could have made (negative, or
  over 248 segments) is one content object and never throws.
- No version moves: traits and requirement bindings are code-side, and no honest writer makes a
  row over the cut while the upload refuses it.
- A bare save over **any** file now keeps its size, not only over a large one.
- ⚠ **Owed to the write side (S2):** the `none` edges for the segments a replaced row had and the
  new one has not. `edgesOf` reads only the row in hand and cannot know them.
- ⚠ A segment's declaration is `Derived`, and `FreedContentResolver` repairs only `Primary`
  content: until S2 changes that, a freed segment would retire its row. No such row exists yet.

### 11.2 The index and the fetch (2026-12-24, second part of S1)

- `FileSegmentIndexPayload` and `FileSegmentRef` (`:sync-service`), as §3.2 with one difference:
  no separate count, the list is the count.
- **The index is held to the cut** (`ifIndexOf`): it names the content id asked for, and its
  segment lengths are exactly those `contentSegmentsOf` gives for its total. An index of other
  lengths or of one content object is refused like a manifest naming other content: an
  unavailable file, never a missing one, so no repair starts.
  ⚠ A well-formed index of a **shorter** file is not refused by that: nothing compares the
  index's total or hash with the row's `File.Size` and content hash. It takes the realm key to
  write one, which T-R-09 already accepts for a manifest; holding the index to the row is open.
- **A segment's manifest is held to the index** (`ifSegment`): the segment's own id, the property,
  the stated length and the stated hash.
- **The fetch** (`SyncProcessor.resolveContentManifest`, `FileContentManifestApplier.applyContent`):
  every segment into one partial file at a running offset, one whole-file hasher, each segment's
  own hash checked as it ends, promoted once under the file's content id. Anything missing or
  wrong leaves the path as it was and no partial behind.
- ⚠⚠ **This is the `version` bump, and it is the sync service's, not the file service's**:
  `SyncService` 1 to 2 (`apiVersion` 4 to 5), with an empty step. A new type another device
  parses is a synced-shape change (House Rule 9), whoever's property it describes. The index is
  stamped with it, so an older app reads segmented content as *needs update*.
  ⚠⚠ **Every block names the sync service** (the payload wrapper is its type), so the first write
  of an updated device fences every older device from the whole realm, before anything writes a
  segmented file. That is the lockstep of any bump of this service, and S2 needs the fence
  anyway. The website is capped at 1 (`WebVersionCaps`): it writes no index. A native cap of the
  same kind would defer the fence to the first index written; not done, no native runtime has
  run under a cap.
- ⚠ **§6's rename hazard is not closed by this bump.** A file row holds no sync-service type, so
  an older app still receives a segmented file's row and can rename it, dropping the segment
  edges. The write side (S2) must make the row itself unreadable to an older app before any
  device writes one.
- ⚠ **Not segment-aware yet**, and each answers "not available" or "could not ask" for an
  index, never something wrong: `contentChunkRefs`, the upload path's `resolveContent` and
  `openPersonalContentOutcome` (the stream and `contentResolvability` are, §11.3).
  ⚠⚠ The last two read an index as *unknown* and as *gone* before this: unknown makes a device
  holding the bytes upload them again as one object over the index, gone drops a queued shared
  block. Both now withhold an answer.
  ⚠ `KeyScopedManifests.open` (`RealmRewrapPass`) reads an index as nothing: a rewrap over
  segmented content fails every pass and never completes. Not destructive; S3.
- ⚠ A verified-copy record keeps one digest per chunk: about 100 MB of them in memory for a file
  at the 1.9 TiB limit. To be bounded before S4.
- Tested (`SegmentedContentFetchTest`, the cut lowered to one chunk, each segment put on the relay
  by the real emit): fetched whole in order; no index, a missing segment, two segments swapped, a
  wrong segment hash, a wrong whole hash, an index of another cut, another content's index, a
  missing chunk and the retry after it.

### 11.3 The stream and the presence check (2026-12-24, last part of S1)

- **The stream** (`SegmentedContentSession`, opened by `openContentStreamByContentId` for an
  index): a read goes to the segment its offset falls in, which is an ordinary stream over that
  segment's content object, opened at first read and held to the index before it opens. At most
  two segment streams are held, so a seeking reader of a file of many segments keeps a bounded
  number of decrypted chunks.
  ⚠ A segment that is gone, swapped or shorter than stated fails the reads that touch it and no
  others; no read returns bytes shifted from the next segment.
  ⚠⚠ **The file's own whole-file hash is not checked by a stream**, only each segment's, and
  only for a reader that takes that segment in order. So no verified copy is kept from a
  segmented stream. The fetch (§11.2) checks both.
  ⚠ A segment written by a newer build fails its reads; it is not reported as *needs update*.
- **The presence check** (`SyncObserver.contentResolvability`): for an index, every segment's
  manifest held to the index, and every chunk of every segment, one segment at a time.
  ⚠⚠ For content that has its index it answers *resolvable* or *unknown*, never *absent*: while
  no device writes segmented content from its own bytes, no caller may read "absent" as a
  reason to upload or give up.
  ⚠⚠ **With no index blob it still answers *absent*, like any content with no manifest.** In S2
  that is the state of a file whose segments are uploading ahead of its index, and
  `ConflictCopies` deletes a row on *absent*: the write side must not let that state be read so.
  ⚠ A segment that is definitely gone reads as *unknown*, which `ReplacedCopies` takes as "the
  relay is not answering" for the rest of its pass. The safe direction; to be told apart in S2.
  The callers that delete local bytes need *resolvable*, so they now wait for every segment.
  ⚠ Cost: one presence request per chunk, about 4,000 per 8 GiB, 1,000,000 at the size limit.
- ⚠ **Sharing a folder that holds a segmented file** now passes the presence check and then
  fails at the copy (`openPersonalContentOutcome` cannot copy an index) with "could not be
  copied, try again", where it was refused as "not uploaded yet". Neither is right; S3.
- ⚠ A reader alternating over three or more segments reopens one on every read (its manifest
  again, its decrypted chunks lost). ⚠ Like the ordinary stream, the session is not safe for
  two reads at once on one handle; whether that can happen is not established.
- **Still withheld**: `resolveContent` on the upload path (`ensureContentOnRelay`) and
  `contentChunkRefs` (the sweep and the declaration backfill) give no answer for an index. Both
  belong to the write side, which decides how an index is described to the relay.
- Tested (`SegmentedContentFetchTest`): a read from the end, a read across both boundaries, a
  segment gone, a segment swapped, no index, another property; resolvable with every segment
  whole, unknown with a chunk gone, a segment manifest gone, a segment swapped, and an index
  stating other hashes.

### 11.4 The upload (2026-12-24, first part of S2)

- **Older apps.** Decided 2026-12-24: a large file appearing broken to an older app is enough.
  No marker is written on the row. The sync service bump (§11.2) already keeps an older app off
  the realm once an updated device has written anything, which is also what keeps it from
  renaming a segmented file's row. ⚠ Not verified here: that a fenced older app cannot push.
- **`SyncObserver.emitSegmented`**, reached from the one function every publish goes through
  (`emitFileContentNowUncounted`) when the file at the path is over the cut. So the inline
  upload, the drain, a repair and `ensureContentOnRelay` all publish segments, and **the journal
  keeps one entry for the file**, as for any content.
  1. **The file is hashed first, whole**: one local read that gives the whole-file hash and each
     segment's. If it is not the content the row names, nothing is sent.
  2. Each segment is published as its own content object by the ordinary publish, over a byte
     window, verified against its hash as it streams, and described under its own id.
     ⭐ A segment the relay already holds whole with these bytes is skipped (and described
     again): **an interrupted upload resumes at the first missing segment.**
  3. **The index last**, then its description: the index is the file content's one blob.
- ⚠ **Nothing resumes inside a segment**: a link that drops sends that segment again from its
  first chunk, up to 8 GiB. The journal's landed-chunk record is the file's and is not used.
- ⚠ **One more read of the file per attempt** than an ordinary upload, for the first pass: three
  in all for a drain or a repair, which hash the file themselves before they publish.
- ⚠⚠ **Declared only if every segment is.** A segment whose describe failed leaves the publish
  unmarked, so the next one describes every segment again and sends none. A segment the relay
  has **freed** stops the publish with no index: its chunks are being deleted.
- ⚠ A segment whose bytes changed under the upload, or that is replaced because the relay's
  differs, leaves its chunks on the relay undescribed: up to 8 GiB the relay never frees.
- ⚠ The upload banner shows no progress inside a segment.
- A revive by re-upload: §11.5.
- **`resolveContent` on the upload path** now answers for an index: resolvable when every
  segment is whole (and the index is described again for the asking holder), absent when the
  relay says a segment is not there, which publishes again and sends only what is missing. An
  index or a segment manifest that is not what was asked for gives no answer, as for a
  manifest: what the relay serves does not start an upload.
  ⚠ `contentResolvability` still never says absent for content whose index is there (§11.3).
- Tested (`SegmentedContentFetchTest`): uploaded as segments then the index, and fetched whole;
  a link dropping after the first segment leaves no index and a reader nothing, and the retry
  sends only the other segments; a failed describe is made good by the next publish with no
  segment sent; a freed segment stops the publish; bytes that are not the row's content send nothing; a segment
  lost on the relay is sent again alone; content exactly at the cut stays one object.
- ⚠⚠ **Before the limit is lifted (S4), still to do**, each a way to lose or strand a
  segmented file:
  - A test cut through the whole runtime (`initSyncService`), so the freed-content resolver, the
    drain and the edges can be tested together on segmented content (§11.5).
  - The first-pass failures (file not all there, not the row's content) arm no backoff.
  - The edges of segments an overwrite drops must be pushed as `none` (the test owed since §11.1).
  - `contentChunkRefs`, the declaration backfill, `discardSupersededContent`,
    `ProxyLiveContentIds` and `ProxyDeclarableContent` each take one content id per row.
  - The upload entry (`UploadFileImplementation`) and the iPhone background upload's describe.
  - Shared realms (S3).

### 11.5 Content the relay freed (2026-12-24, second part of S2)

- **A freed segment no longer retires the row.** `FreedContentResolver` took any freed id that is
  not a primary declaration's as "no bytes anywhere" and deleted the row with a notice; a
  segment's declaration is derived. A segment of primary content is now repairable like the
  content itself: its bytes are in the file on this device.
- **`reuploadForRevive`** takes a segment's property id (`<property>/segment/<k>`) and re-uploads
  that segment alone, or re-writes the index when the freed id is the file's own. Each is a
  content object of its own, freed and revived by its own id. The file is hashed whole first,
  as for any publish of segments, and nothing is sent unless it is the row's content.
- ⚠⚠ **More than two freed segments of one row are held, not revived** (§9, accepted): a
  revive's refs ride one push, the relay takes 8,192 a request, a segment is 4,033
  (`MAX_REVIVE_SEGMENTS`). The block stays queued and the row stays; nothing is uploaded for a
  push that cannot be made. A held block does not stop the blocks behind it. It needs the
  relay's constant **and** the client's `MAX_REVIVE_SEGMENTS` raised together. With no file on
  this device the row is retired as before: there is nothing to wait for.
  ⚠⚠ **In practice: only a file of exactly two segments (8 to 16 GiB) is revived.** The relay
  wants every freed id of a refused block revived in the same push, and a row whose edges all
  went has its index and every segment freed together. A larger freed file is always the held
  case: it shows as pending sync on that device, for good, until the constants move.
  ⚠ A third segment freed after two were revived and saved strands those two: held, their fresh
  chunks undescribed on the relay.
- ⚠ The file is hashed once per freed piece: three whole reads for an index and two segments.
  The index is re-written before the segments, which is harmless: no row holds the content yet.
- ⚠ A revive of segmented content needs the row's content hash; without one nothing is sent.
- Tested at the observer (`SegmentedContentFetchTest`): a freed segment re-uploaded alone and
  the index after it, then fetched whole; nothing sent for a segment the row does not name, a
  segment number past the file, or bytes that are not the content.
- ⚠ The test's port answers for any property id; production's file writer answers only for the
  property's own, which is why the path and the target are resolved under it and not under the
  segment's id. No test would catch that being undone.
- The resolver's branches are tested through the whole runtime: §11.7.

### 11.6 What the rest of S2 must change (mapped 2026-12-24, nothing built)

- A shrinking overwrite's dropped segments: built, §11.7.
- The declaration backfill and its guard: built, §11.8. ⚠ The JS fallback walk reads
  `File.ContentId` and lists no segments.
- **The upload entry** (`UploadFileImplementation.refuseOverTheLargestUpload`, and the same
  limit in `JvmSourceFileImplementations`, `DesktopFilesRepositoryPlatformDelegate`,
  `ControlFileBridge`): one content id and one whole-file hash, which suit segments. The quota
  preflight counts the file's size, not the extra manifests and the index.
- **iPhone background upload**: a chunk `PUT` is only staged, so a publish asking the relay
  about a segment gets "unknown" while its chunks are still on their way, and stages the
  segment again. To be held instead.
- **`liveContentIds`** lists no segments. No production caller today; a pass built on it would
  treat segments as dead.
- **Verified-copy record**: about a million digests, some 65 MB, for a file at the limit.
- Nothing to change: `discardSupersededContent` (one journal entry per file), deletes (the
  removed-content store is filled from `edgesOf`), `ContentRepair` (a lost segment is repaired
  through the file's own id).

### 11.7 A smaller overwrite names what it drops, and a cut a test can hold (2026-12-24, third part of S2)

- **The segments a save drops are pushed as `none`.** A row names a segment only while its
  content reaches it, and an edge left out of a push keeps its register on the relay, so the
  surplus of a replaced larger file would have stayed for good. The observer's pre-save hook
  already reads the row being replaced (for push ordering); it now also takes the segment edges
  that row named and the saved one does not, and the block built for the save names each with no
  content. Each block carries its own drops, so 3 → 2 → 0 segments clears all three. Blocks of
  one row may reach the relay out of order (a held block does not stop those behind it); the
  relay's per-register stamp rule lets the later write win, so a late `none` never clears a
  segment a later block names again.
  ⚠⚠ Never for a property whose content id the save keeps: a row saved without its size names no
  segments, and clearing them would free bytes it still names.
  ⚠⚠ **The drops live in the save's in-memory token, against the local row as the only baseline.**
  They are lost, and the segments leak on the relay, when the block is discarded (retired as
  freed, or dropped as stale by the freed-content resolver), when the emit fails or the process
  dies before the block is queued, and when a concurrent save moves the row between the hook and
  the write. The next save diffs against the already-smaller row. A durable per-row segment
  high-water mark would close it; not built.
  ⚠ A row's push names at most its declared properties plus the larger of the old and new
  segment counts: 8 + 248 = 256, exactly the relay's edge limit a push. Nothing on the client
  guards it but `ContentSegmentEdgesTest`.
  ⚠ Only a local save: an ingested row was already pushed by its writer, drops included.
- **`ContentSegmentCut`**: a context component that lowers the cut for everything built on one
  context (`TContext.contentSegmentBytes()`). The observer, the processor, the freed-content
  resolver and the declaration walk read it as their default. ⚠ Not a parameter of
  `initSyncService`: that function may not grow (`tech-debt.md`, the D8 entry). Production sets
  no such component.
  ⚠ `contentEdgeOf`, the per-property resolve the file writer answers with, still cuts at the
  constant: a lowered-cut test does not exercise it.
- `SegmentedRowsThroughTheRuntimeTest` (through `initSyncService`, cut of two chunks): a row over
  the cut names every segment; overwrites to two segments and then to one object name the
  dropped ones as `none`, under the tag the segment was registered with; a save keeping the
  content without a size drops nothing; a freed segment is revived from the file
  and the row stays; three freed segments are held with nothing uploaded; three freed segments
  with no file retire the row.

### 11.8 The declaration backfill on segmented content (2026-12-24, fourth part of S2)

- **The index is described by the backfill.** `contentChunkRefs` answered nothing for an index,
  so the pass filed it as unreadable and never described it: a leak whenever the publish's own
  describe had failed. It now answers "no chunks" and the pass adds the index's ref itself, as
  it adds any manifest's: the set the publish describes.
- **A segment's publish is stamped as an emit of the segment's content.** The pass reads a
  content's stamp to learn that a manifest it fetched was replaced under it. A segment is
  published under the file's key, so its own id carried no stamp, and the pass could describe a
  replaced segment's old chunks over the new ones (describe replaces the whole set), leaving the
  live chunks undescribed. Both the publish and the revive now hold the segment's id.
- **The pass's guard answers for a segment** from the row's own edges; the file writer answers
  nothing for a segment's id, so after a detected race the pass never completed.
- ⚠ **An absent segment under a present index is declined by the pass's repair** (its property
  id is not a repairable one) and counted as without refs; the pass still completes. Nothing is
  retired. Only a reader's repair, through the file's own id, re-sends it.
- ⚠ The guard reads the schema's edges, not a shared file's (`SharedFileContentEdges`): S3.
- Tested: `segmentedContent_namesNoChunksOfItsOwn_andASegmentItsOwn`,
  `theBackfillsGuard_answersForASegment_fromTheRow`. ⚠ Not tested: a whole backfill pass over a
  segmented row, and the stamp.

### 11.9 The iPhone background upload and segments (mapped 2026-12-24, nothing built)

On the iPhone `putChunk` only stages a blob as a file for the system to send; `hasChunk` answers
"present" for a staged one; the describe goes to the relay at once.

- ⚠⚠ **A staged segment is staged again** whenever the publish runs again before its manifest
  landed: the relay is asked, the manifest fetch fails, the answer is "unknown", and the segment
  is published under a fresh key. That happens after a later chunk or the index failed to stage
  (disk full), after a failed describe, after the app was killed mid-publish, and on a repair
  while anything is pending. Ordinary content resumes from its journal; a segment has none.
  Each re-stage leaves the earlier chunks to upload and lose their description: undescribed
  orphans, up to a segment each.
- ⚠⚠ **Staging has no bound**: every chunk is a file until its 2xx, and `putChunk` returns at
  once, so a file is staged whole at disk speed. A transfer that fails with anything but 401/403
  stays pending for good, and `hasChunk` keeps answering "present" for it.
- Options, neither built: treat a pending segment manifest as held (cannot re-describe or check
  it, and writes the index over segments that may never land), or hold the publish until the
  segment lands (re-hashes the file on each wake, and holds for ever on a transfer that never
  settles). Either needs the phone to verify. **The limit is not lifted on the iPhone before
  this is settled.**

### 11.10 Shared realms: what is there, and the edges (2026-12-24, first part of S3)

**Mapped.** Only the owner writes a shared realm, and always by copying from the personal realm:
chunk ciphertext is copied by ref, the key re-wrapped under the realm's, the manifest rebuilt.
A segment is an ordinary content object, so that copy already works for one; only the index is
not handled. Reading a shared file goes through the realm's own `SyncProcessor`, which is
segment-aware. Today, with a segmented file:

- ⚠⚠ Sharing a folder holding one fails on every attempt ("could not be copied"); a live
  folder's reconciler holds the row and retries every pass; a realm still in its backfill never
  completes its describe-all and stays `OFF`. Nothing is written, nothing is lost.
- A key rotation's re-wrap pass reads an index as nothing and never completes.

**Built: the edges.** `SharedFileContentEdges.of` names one edge per segment from the row's size
(`SharedFile.Size`), under `<SharedFile data>/segment/<k>`; and the pre-save hook names the
segments a shared row drops as `none`, by the same rule as a personal row (never for content the
row keeps). ⚠⚠ A row with no size names no segment: a bare composite carries no slots, and a
`none` would free bytes the row still means. A row that pushes no edge at all (a folder, a realm
not yet emitting) pushes no dropped segment either. Inert until the copy is built: no shared row
is over the cut.

⚠⚠ **What the copy must guarantee, or members lose the file:** a row naming content over the cut
is never saved without its size. Its segments are then never named by an edge, and the relay
frees them after the grace period while the data edge still names the index. Sizeless sources
exist today: a personal child that is not an entity (`ShareFolderIntoRealm`), a personal row
whose size cannot be read (`SharedFileMetadata.ofPersonal`), the reconciler reading the content
id and the size at separate moments. So the size comes from the index the copy just read, and an
absent size is a mismatch.
⚠ Leaks, not losses: a sizeless save erases the baseline, so a later change of content clears no
segment; and the realm's marker is read at the save and again at the emit.

**To build, in order:**
1. The copy: read an index, place each segment through the existing path, write the rebuilt
   index last (it must carry the shared property id, so it is rebuilt, never byte-copied);
   describe and name N+1 contents where one is carried today (`Placed.Refs`,
   `RealmContentDescribe`, `RealmContentCopy`); refuse a row whose size is not the index's,
   absent included. `SharedRealmFiles.restore` pairs a caller's content id with the deleted
   row's old size and copies one id: it takes the size from the index too. The shared revive
   (`reviveRealmContent`, `SharedRealmFiles.reviveFor`) puts every freed id into one revive with
   no hold: a restored segmented file past two segments needs the personal path's hold.
2. Rotation: the re-wrap pass, `readableUnderCurrentKey`, `redescribeAfterRotation`.
3. End to end: a cut seam in `TestSystemBuilder`; a member reads and streams a segmented file.
   ⚠ Unverified until then: that a member's ingest admits a segment's manifest and the index
   (`RealmWriteBoundary.admitsManifest`).

No schema or wire change is needed. ⚠ The threat model owes a line with the copy: a realm's
index is rebuilt by the owner.

### 11.11 The copy into a shared realm (2026-12-24, second part of S3)

- **Sharing a folder that holds a segmented file works.** `placeInRealm` reads the personal
  index, places each segment through the path any content takes (chunks by ref, key re-wrapped,
  manifest rebuilt under the shared property), then writes the **rebuilt** index, last. Nothing
  is rewritten on a second run. A segment gone from the personal relay fails the copy and no
  index is written.
- The index is written once, as a manifest is (SL-3): under a retired key only, it stays and
  the current key gets a key-scoped copy (`KeyScopedManifests.openIndex`).
- **`RealmContentCopy` carries the segments' copies and `segmentedSize`.** `admitRealmRows`
  describes the index and each segment, N + 1 contents in its one request.
- ⚠⚠ **Only `copyContentOrSegmentsToRealm` answers for segmented content**, and its caller
  writes the row with `segmentedSize` (§11.10's rule). `ShareFolderIntoRealm` does. Every other
  caller of the placement still gets "failed" for segmented content, **before anything is
  copied**: the live folder's reconciler, `SharedRealmFiles.restore`, the realm backfill's
  describe, the shared revive. So a segmented file added to an already-shared live folder is
  still held, and a realm in backfill holding one still does not complete.
- Threat model: a paragraph on segments, with the copy.
- Tested: `segmentedContent_isCopiedIntoASharedRealm_segmentBySegment_withARebuiltIndexLast`,
  `aSegmentGoneFromThePersonalRelay_failsTheCopy_andNoIndexIsWritten`
  (`SegmentedContentFetchTest`), `aSegmentedFilesRow_carriesTheIndexsSize`
  (`ShareFolderIntoRealmOperationTest`). ⚠ **Not tested: a member reading the copy**, the
  retired-key branch, and the whole share through the real emitter.
- **After review.**
  - The size rule holds both ways: a row whose copy is one object never carries a size over the
    cut (`ShareFolderIntoRealm` drops it), since that size would name segments nobody placed.
  - `ShareReconciler.rowMetadata`: the live folder's reconciler keeps a row's size while the row
    names the same content and either size is over the cut, and never takes a personal size
    over the cut. Before, a rename rewrote the row with the personal size, or none.
  - Each personal segment is held to the index (`ifSegment`) before anything is copied.
  - `readableUnderCurrentKey` answers for segmented content: its index and every segment. So a
    segmented file shared **after** a rotation can be unshared and renamed. ⚠ Shared **before**
    a rotation it reads as unreadable until the rotation step re-seals it, and stays held.
  - `hasPersonalSource` answers "could not ask" for segmented content, as before this step.
  - An index that is not the content's is "could not ask", not "gone".
  - Under a retired key, the current key's copy of the index is written only when absent or
    different.
- ⚠ **States that do not finish until the steps below land**, none of which frees anything: a
  realm whose rows push no edges yet and is not new never completes its backfill while it
  holds a segmented file; in a realm that does push edges, the reconciler holds that file's
  row, so a rename of it does not reach members; a freed index is not revived.
- ⚠ Not tested: `rowMetadata`, and the dropped size in `ShareFolderIntoRealm`.

### 11.12 The other shared-realm paths (2026-12-24, third part of S3)

Every path that places content into a shared realm now takes segmented content. Section 11.11's
"still gets failed" list is closed except for rotation.

- **`RealmContentDescribe.Described` / `Freed` carry `segments` and `segmentedSize`**;
  `contentsOf(contentId)` is the content and each segment, to describe in one request.
- **Live folder** (`ShareReconciler`): a segmented file added to a shared folder is copied,
  described with its segments, and its row written with the index's size (`placedMetadata`).
  Content placed as one object never gets a size over the cut. A later rename or date keeps the
  size (`rowMetadata`, §11.11).
- **Restore** (`SharedRealmFiles.restore`): describes the segments too; the row's size is the
  index's, and a size over the cut is dropped when the restored content is one object.
- **Backfill** (`describeAll`, `pushEdges`) and **`redescribeAfterRotation`**: describe the
  segments. ⚠ The last is unreachable for a realm holding segmented content: `RealmRewrapPass`
  fails on an index on every poll, so `RealmRewrap` is never recorded and the redescribe never
  runs **for the whole realm**; ordinary files' key-scoped copies then never join their
  descriptions (a leak, not a loss). ⚠ A file of three or more segments is described over
  several requests (`batchedForDescribe` splits at 8,192 refs), so "one request" no longer
  holds for it: a failure in between leaves some described and no edge. These passes keep the
  row's own size and do not compare it with the index's. `hasPersonalSource` answers from the index alone; the place step that follows holds
  each segment to it.
- **Revive** (`reviveRealmContent`): for a freed index, only the index is put back. A freed
  segment is content the relay names by its own id, and is revived as any content is.
  The index's revive places no segment, also when the sweep took a segment's manifest.
  ⚠ The relay takes 8,192 refs per push, so more than two freed segments of one file cannot be
  revived in one push (decision 2, §9). `reviveFor` stops at that count, answers "not now" and
  does not copy that set again in this process; the block stays queued. ⚠ The first try, and
  the first after each restart, still re-sends up to three segments before it stops.
- **Rotation: built in §11.13.** Before it, `RealmRewrapPass` did not re-seal an index or its
  segments, so in a realm whose backfill is complete a segmented file shared before a member's removal
  stays unreadable to members on the new key and its row is held (§11.11). Where a copy does
  run (a realm still in backfill, or a row whose content changed), the copy itself writes the
  current key's index and segment manifests.
- `SharedRealmFiles.restore` has no production caller today.
- Tested: `aSegmentedFile_isDescribedWithItsSegments_andItsRowCarriesTheIndexsSize_throughARename`,
  `aFileCopiedAsOneObject_neverCarriesASizeOverTheCut`,
  `aRestore_writesTheIndexsSize_andNeverKeepsASizeOverTheCutForOneObject` (`ShareReconcilerTest`,
  with a fake copy), `theBackfillsPlaceStep_answersWithEverySegment_andARevivePutsOnlyTheIndexBack`
  (`SegmentedContentFetchTest`, the real copy). ⚠ Not tested: a member reading the copy, the
  backfill and `pushEdges` passes as a whole over a segmented row, more than two freed segments.

### 11.13 Rotation (2026-12-24, fourth part of S3)

- **`KeyScopedManifests.ensureCopy` takes an index.** For content whose index a retired key
  opens: each segment's manifest gets its key-scoped copy as any manifest does, then the index
  is re-sealed under the current key at its key-scoped ref, **last**. The original is never
  written. A segment that cannot be copied fails the content and no index copy is written. A
  second run writes nothing, but asks each segment again.
- So `RealmRewrapPass` finishes for a realm holding segmented content, `RealmRewrap` is
  recorded, and `redescribeAfterRotation` runs (§11.12's "unreachable" is closed). The
  redescribe's place step finds the copies and names them with the content, ⚠ while the
  personal source exists: with one personal segment gone the content is unsourced and its
  index copy and segment copies stay undescribed, as a manifest's copy does, but up to 249
  blobs of them.
- **A segment is held to the index** (`ifSegment`) before it is copied and when a copy is
  already there, and an index at a segment's id is not followed: a file its readers would
  refuse fails the pass instead of being re-emitted. `readableUnderCurrentKey` holds segments
  to the index the same way.
- ⚠ The copies carry what the retired key opened, as a manifest's copy does: a forgery by a
  former member travels to the new key (T-R-09).
- The cut is the context's (`contentSegmentBytes()`).
- Tested: `aRotation_copiesEverySegmentsManifest_thenTheIndex_underTheNewKey`
  (`SegmentedContentFetchTest`), on `ensureCopy` alone. ⚠ Not tested: the pass as a whole over
  a segmented row, the redescribe after it, `readableUnderCurrentKey` on the copies, and a
  member on the new key reading the file.
- ⚠ Cost: serial, about three requests per segment in the first pass (some 745 for the
  largest file), and a `GET` or two per segment on every later pass. A segment that keeps
  failing re-reads the ones before it on every poll. The pass's log counts a segmented file as
  one manifest.

### 11.14 End to end (2026-12-24, last part of S3)

- **A member reads a segmented shared file whole**, through two real runtimes and the real
  relay: `control_withoutEnforcement_aMemberReadsASegmentedSharedFile`
  (`SharedFolderMemberContentSystemTest`). The cut is two chunks, so a file of a little over
  8 MiB is three segments: uploaded segment by segment, copied into the realm with a rebuilt
  index, its row carrying the index's size, and read back by the member. The relay is asked
  too: the file's own description is its index alone, and each of the three segments is
  described in the realm. And for edges: the index and each segment are held by exactly one
  row in the realm and one in the owner's personal realm, and a fourth segment by none.
- The seam: `TestSystem.client(contentSegmentBytes = …)` binds a `ContentSegmentCut` on that
  device's context. ⚠ The same value on every device of a system.
- This closes "a member reading the copy" from §11.11 to §11.13 and §11.10's question about
  `RealmWriteBoundary.admitsManifest`.
- **A member streams one too**: `aSegmentedFile_isStreamedInOrder_acrossASegmentBoundary_andFromItsEnd`
  (`SharedFileVerifiedCopySystemTest`, the cut at one chunk): in order through three segments,
  one read served from two segments, and the end first.
- ⚠ Still not tested end to end: a rotation followed by a member on the new key reading, a
  segmented file added to a live folder, a revive, the realm backfill, and anything with relay
  enforcement on. Nothing has run against a deployed relay or on a phone.

**S3 is built and checked end to end** with this. What remains before the limit can go is S4, and §11.9 for
the iPhone.

### 11.15 Before the limit goes: what a code audit found (2026-12-24, first part of S4)

A read of the code against §11's open notes, before any limit moves. Three things had to change;
the rest is recorded as limits.

**Built:**

- ⚠⚠ **An interrupted upload resumes inside a segment.** Before this a segment was sent whole or
  not at all, under a fresh key each time: a drop in segment 12 of 13 sent that segment's landed
  chunks again under another key, and the first copies stayed on the relay with no description,
  counted against the plan and freed by nothing but an operator. Now the file's journal entry
  carries the in-flight segment's wrapped key and landed chunks. The entry's hash stays the
  file's; what says which segment the chunks are of is the wrapped key, whose AAD is the
  segment's id, so another segment's does not unwrap and starts fresh. A segment that lands, or
  is found held, drops its own progress from the entry and leaves another's. A revive parks
  nothing.
  ⚠ As for any content, parked chunks are not asked for again before a manifest names them.
- ⚠⚠ **"Could not ask" is never "absent".** One failed presence request among a segment's 4,032
  made the answer *unknown*, and unknown was sent again like absent: a whole held segment, under
  a new key, the first copy orphaned. Now each unanswered request is asked once more, and an
  answer still unknown stops the publish with a backoff.
  ⚠ Every pass asks about every held segment again and hashes the file first: on a poor link a
  very large file can take many passes. Not measured.
  ⚠ A segment id whose manifest opens under no key also reads unknown, and so now waits for
  ever where it was overwritten before; only the relay can put one there.
- **The first-pass failures make the entry wait** (file not all there, not the row's content;
  also a freed segment): each had read the whole file, on
  every tick. The wait is the entry's alone and does not count towards holding the content plane.
- **A limit per context** (`LargestUpload`, `largestUploadBytes()`): what `UploadFile`, the
  desktop's by-path upload and the segmented publish go by, `LargestUploadBytes` where unset.
  Nothing sets it yet, so nothing changes. It is how the limit goes on the desktop alone: the
  iPhone streams too, so lifting the common check would have lifted it there, and a device that
  only *fetched* a large file would publish it on a repair (§11.9's unbounded staging).
  Such content is not journalled either, so nothing waits or counts as queued for it.
  ⚠ A revive of one freed segment does not read the limit, on purpose: it sends one segment,
  which is no more than the largest file such a device uploads anyway, and refusing it would
  hold the device's push for good.
- Tested (`SegmentedContentFetchTest`): a drop inside a segment resumes it and leaves nothing on
  the relay that no manifest names; progress parked for one segment is not used for another and
  outlives the other landing; a segment that landed keeps no progress, so a later loss is sent
  whole; with presence unanswered no segment is sent (red without the guard); content over a
  device's limit is not published and at it is. ⚠ Not tested: a failed revive parking nothing. ⚠ Not tested: the two upload entries reading a limit that is set.

**Not built, and why the limit can still go on the desktop:**

- ⚠ **Android cannot upload a large file at all**: its upload reads the whole descriptor into
  one array. The lift there waits for the streaming upload (`file-streaming-upload.md` P4).
- ⚠ **A fetch never resumes**: a failed download of a large file starts again from zero.
- ⚠ A desktop Drive upload reads the file four times and holds two copies beside the source
  while it runs; nothing checks free disk first.
- ⚠ **A freed file over two segments is not revived** (§9 decision 2): a device that still
  holds the bytes keeps the row and its push waits, until the relay's constant is raised.
- ⚠ The declaration backfill lists no segments: a segment whose describe failed and whose
  publish was then marked done stays undescribed. Quota, not data.
- ⚠ The quota preflight counts the file's bytes, not its manifests and index: megabytes at
  100 GiB. A refusal mid-file leaves the finished segments described; they go with the row.
- ⚠ A conflict copy is deleted when the relay says its content is absent for 30 days, and
  segmented content has no index until its upload ends: an upload that takes over 30 days.
- A verified copy's digests: about 6 MB at 100 GiB, 110 MB at the 1.9 TiB limit. Left.
- Older apps: a build before the sync version bump is fenced from the realm whole once a newer
  block arrives, so it never holds a segmented row. It can still rename or delete a path it
  knew, as for any file.

**Still to do before the desktop's limit goes:** an opt-in run at the real cut, and one against
the dev relay (§8): nothing has run at 8 GiB segments or against a deployed relay.

### 11.16 A run over HTTP against a relay process (2026-12-25, second part of S4)

`SegmentedContentOnADeployedRelayRun` (`:system-test-utils`, opt-in): two devices of one new realm
over a real HTTP client, the cut at two chunks, a file of 8,389,385 bytes in three segments.

- ⚠⚠ **Not against the dev relay**: `tenshu.xyz` has no DNS records any more, so §8's run there
  could not be made. It ran against `:sync-relay-server` started on this machine with a SQLite
  store, a directory for blobs, the sweep armed, T = 60 s. No commerce and no enforcement.
- **Passed**: the realm was made, the second device paired, the index and three segment manifests
  were on the relay, the second device read the file whole and equal, the delete reached it, and
  the relay then answered "not here" for all four. ⚠ That answer is the relay no longer serving
  them; that the bytes went was read by hand from its log (`candidates=11 freed=11`, then
  `deleted=9 bytes=8393808 remaining=0`) and its empty blob directory.
- The run takes a commerce and a mail endpoint too, for a plane with enforcement on: that path
  (register, code, verify, token) is written and **has never run**.
- ⚠ A relay with no `DATABASE_URL` frees in its books and keeps the bytes: the first two tries
  read as "never freed". And Gradle's configuration cache replays the environment of the run
  before: the second try went to the first relay. Both are in the run's header.

**Not run here (run since on Windows, §11.17):** the real cut (segments of 4,032 chunks; about 50 GiB of disk for a file over
two segments), a relay behind TLS and a proxy, enforcement on, an interrupted upload over HTTP.

### 11.17 The desktop's limit is lifted (2026-12-25, third part of S4)

Decided by the maintainer: lift on desktop now, the run at the real cut after it, on a machine
with the disk for it.

- **Desktop (macOS, Windows, Linux: one JVM code path)** binds `LargestUpload` to
  `LargestSegmentedContentBytes` in its proxy module, and Drive's and the Finder bridge's own
  checks read the same constant. A desktop upload therefore takes any file a row can name
  (248 segments, about 1.9 TiB), bounded by the owner's quota and the disk.
- **Android and iPhone stay at one segment** (a little under 8 GiB). Android's upload holds the
  whole file in memory until `file-streaming-upload.md` P4. ⚠ Neither repairs or re-sends a
  larger file it only fetched: that falls to a desktop of the realm. The iPhone's background upload does
  not publish segments (§11.9); decided: it stays there, and what it would take is three
  changes, none built: a dead background transfer no longer counts as in flight; a segment in
  flight answers "on its way" instead of being staged again under a new key; staging holds one
  segment at a time.
- Content a device does not publish is not journalled on it (§11.15).
- **Run at the real cut on Windows (2026-12-25, NTFS, master with the lift):** 16 GiB went out
  as 3 segments (8,197 objects for 8,193 chunks) and 24 GiB as 4 (12,294 for 12,289), each
  fetched and equal by hash, the run directory empty after. ⚠ The machine slept 58 minutes
  inside the 24 GiB fetch and the fetch went on after the wake: seen once, not a designed test.
  Before that, everything segmented had run at a lowered cut only. `ContentAboveTwoGibRun`
  covers it: a size over 7.875 GiB goes out as segments
  (`TENSHU_LARGE_CONTENT_GIB=16` is three) through the real emit and fetch on the real desktop
  store. Tried here at 2.2 GiB with the cut at 256 chunks: five segments, 1,133 objects for
  1,127 chunks, fetched and equal by hash. ⚠ No test reaches the desktop's own binding: the
  run sets the limit on its context directly. ⚠ Its relay is a directory: the relay's limits on
  references per push are not in it at any size, and are held by the constants' tests alone.

