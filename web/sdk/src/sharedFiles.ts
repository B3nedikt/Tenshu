// SharedFiles entry point: the Mode-B file read path
// (`docs/proposals/drive-web-mode-b-sharing.md` MB-3). Backed by `SharedFiles`
// on the Kotlin side (`:tenshu-sdk-js`) — the same IdentityService /
// FileSystem read ops the native apps run, dispatched through the apex runtime.

import * as bundle from './_bundle'

// A realm shared *with* this member (`sharedWithMe()`). `name` is the wrapper-
// root folder's name, or null until it syncs in (show a fallback label).
// `placement` is where this member put it in their Files (drive-shared-placements.md §4.2), or
// null. ⚠ `placementKnown: false` means the placements could not be read: offer neither *Add* nor
// *Remove* then, since offering *Add* for a share already added would place it twice.
export interface InboundRealmItem {
  readonly sharedRealmId: string
  readonly name: string | null
  readonly placement: SharedFolderItem | null
  readonly placementKnown: boolean
}

// An entry in a shared folder listing (`browseSharedFolder(...)`).
export interface SharedEntryItem {
  readonly fileId: string
  readonly name: string
  readonly isFolder: boolean
  // Bytes and the file's own "Modified" date (epoch ms), copied from the owner's file
  // (`drive-shared-placements.md` §4.3). Null for a folder, and for a file its owner has not
  // written them on yet. Optional: a gateway from before they existed sends neither.
  readonly size?: number | null
  readonly modified?: number | null
  // The thumbnail classes ('list' | 'large' | 'xlarge') its owner placed in the realm, smallest
  // first (`drive-shared-placements.md` §11.3), each read with `readSharedThumbnail`. Optional: a
  // gateway from before they existed sends none.
  readonly thumbnails?: readonly string[]
}

// A placement: a folder this owner shares *out* (`shareFolder(...)` result / `sharedFolders()`), or
// a share a member put in their Files (`memberPlacements()`), drawn at `parentPath/name`.
// `sharedRealmId` is the `Membership.grant` target + the browse key.
export interface SharedFolderItem {
  readonly sharedRealmId: string
  readonly name: string
  readonly parentPath: string
}

// Operation surface: Promise-returning, safe as a TanStack Query `queryFn`.
// `readSharedFile` fetches the decrypted bytes lazily on open and resolves
// result-shaped: `{ ok: true, bytes }` — `bytes` null when there is nothing to
// hand back yet — or `{ ok: false, error }` when the read failed.
// `placeSharedFolder` / `removeSharedFolder` resolve `{ ok: true }` or `{ ok: false, error }`.
export const SharedFiles = bundle.SharedFiles.getInstance()
