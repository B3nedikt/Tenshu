// `SharedFiles` — the Mode-B shared-folder read path.
// A fragment of `../native.d.ts` (see there for the bundle's shape and the type mapping).

// SharedFiles: the Mode-B file read path (drive-web-mode-b-sharing.md MB-3).
// Backed by IdentityService.getSharedRealmMemberships + FileSystem.listSharedFolder
// / readSharedFile, dispatched through the apex in-process runtime.
interface NativeInboundRealmItem {
  readonly sharedRealmId: string
  // The wrapper-root folder's name, or null until it syncs in.
  readonly name: string | null
  // Where this member put the share in their Files, or null (drive-shared-placements.md §4.2).
  readonly placement: NativeSharedFolderItem | null
  // ⚠ false = the placements could not be read: `placement` is then UNKNOWN, never "not in Files".
  readonly placementKnown: boolean
}

interface NativeSharedEntryItem {
  readonly fileId: string
  readonly name: string
  readonly isFolder: boolean
  // Bytes and the file's own "Modified" date (epoch ms); null for a folder, and for a file
  // its owner has not written them on yet.
  readonly size: number | null
  readonly modified: number | null
  // The thumbnail classes ('list' | 'large' | 'xlarge') its owner placed in the realm, smallest first.
  readonly thumbnails: string[]
}

interface NativeSharedFolderItem {
  readonly sharedRealmId: string
  readonly name: string
  readonly parentPath: string
}

interface SharedFilesInstance {
  sharedWithMe(): Promise<NativeInboundRealmItem[]>
  browseSharedFolder(realmId: string, parentFileId: string): Promise<NativeSharedEntryItem[]>
  // Bytes fetched lazily on open (no proactive push).
  // ⚠ `bytes` null = nothing to hand back; `ok: false` = the read failed. On a shared realm the
  // other side's permissions are the likeliest cause, so the reason matters here most of all.
  readSharedFile(realmId: string, fileId: string): Promise<NativeFileBytes>
  // One of an entry's `thumbnails`, fetched on demand (drive-shared-placements.md §11.4); `bytes`
  // null while it has not arrived. ⚠ Never the file's own bytes.
  readSharedThumbnail(realmId: string, fileId: string, thumbnailClass: string): Promise<NativeFileBytes>
  // MB-4 outbound: share a folder out (creates + populates + self-mounts a realm), resolving
  // `{ ok: true, item }` or `{ ok: false, error }`; `sharedFolders` lists what this owner
  // shares out.
  // ⚠⚠ `error.kind` names WHICH STEP failed — 'realm' | 'share' | 'mount'. This is a multi-step
  // write whose steps are not undone, so a failure after the first leaves a shared realm on the
  // relay; naming the step is what stops that partial state being invisible.
  shareFolder(folderPath: string): Promise<{ readonly ok: true; readonly item: NativeSharedFolderItem } | NativeFailure>
  sharedFolders(): Promise<NativeSharedFolderItem[]>
  // drive-shared-placements.md §4.1/§4.5: the member placements Files draws (member role, share not
  // ended; rejects when unreadable), and the member's own write through `placeSharedRealm`:
  // place / move / rename, or take out of Files. `{ ok: true }` or `{ ok: false, error }` with
  // `error.kind` 'place' | 'remove'.
  memberPlacements(): Promise<NativeSharedFolderItem[]>
  placeSharedFolder(realmId: string, parentPath: string, name: string): Promise<{ readonly ok: true } | NativeFailure>
  removeSharedFolder(realmId: string): Promise<{ readonly ok: true } | NativeFailure>
}

declare module '*/productionExecutable/tenshu-sdk-js.js' {
  export const SharedFiles: { getInstance(): SharedFilesInstance }
}
