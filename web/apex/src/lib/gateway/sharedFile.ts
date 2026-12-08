// `sharedFile.*` — Mode-B shared-folder reads and the owner's outbound share.
import { SharedFiles } from '@tenshu/sdk/sharedFiles'
import type { GatewayModule } from './module'
import { asRecord, readId } from './params'

export const sharedFileGateway: GatewayModule = {
  handlers: {
    // MB-3 — Mode-B file read. Membership-driven inbound: `sharedWithMe` lists
    // the realms you're a member of; `browse` walks a realm's tree;
    // `readFile` fetches a file's bytes lazily on open (chunks AEAD'd under the
    // realm keys, fetched via the realm runtime's OnDemand resolver).
    'sharedFile.sharedWithMe': async () => {
      return SharedFiles.sharedWithMe()
    },
    'sharedFile.browse': async (params) => {
      const b = readBrowse(params)
      return SharedFiles.browseSharedFolder(b.realmId, b.parentFileId)
    },
    'sharedFile.readFile': async (params) => {
      const r = readSharedFileParams(params)
      return SharedFiles.readSharedFile(r.realmId, r.fileId)
    },
    // drive-shared-placements.md §11.4: one of an entry's `thumbnails`, fetched on demand. ⚠ Never
    // the file's own bytes; an unknown or unlisted class answers `bytes: null`.
    'sharedFile.readThumbnail': async (params) => {
      const r = readSharedFileParams(params, 'sharedFile.readThumbnail')
      return SharedFiles.readSharedThumbnail(
        r.realmId,
        r.fileId,
        readId(params, 'thumbnailClass', 'sharedFile.readThumbnail'),
      )
    },

    // MB-4 outbound — share a folder out (create + populate + self-mount a
    // realm) and list the folders this owner shares.
    'sharedFile.shareFolder': async (params) => {
      return SharedFiles.shareFolder(readFolderPath(params))
    },
    'sharedFile.sharedFolders': async () => {
      return SharedFiles.sharedFolders()
    },

    // drive-shared-placements.md §4.2/§4.5 — a member puts a share in their own Files (a
    // `Placement`), moves or renames it there, or takes it out. Only the member's own row changes;
    // `placeSharedRealm` refuses an owned realm, so this can never re-point an owner's live folder.
    'sharedFile.memberPlacements': async () => {
      return SharedFiles.memberPlacements()
    },
    'sharedFile.place': async (params) => {
      const p = readPlaceParams(params)
      return SharedFiles.placeSharedFolder(p.realmId, p.parentPath, p.name)
    },
    'sharedFile.removePlacement': async (params) => {
      return SharedFiles.removeSharedFolder(readId(params, 'realmId', 'sharedFile.removePlacement'))
    },
  },
}

// MB-3 shared-file read validators.
function readBrowse(params: unknown): { realmId: string; parentFileId: string } {
  const r = asRecord(params)
  if (typeof r.realmId !== 'string') {
    throw new Error('sharedFile.browse requires { realmId }')
  }
  // '' is the realm root (SharedFile.ROOT_PARENT).
  return { realmId: r.realmId, parentFileId: typeof r.parentFileId === 'string' ? r.parentFileId : '' }
}

function readSharedFileParams(
  params: unknown,
  method = 'sharedFile.readFile',
): { realmId: string; fileId: string } {
  const r = asRecord(params)
  if (typeof r.realmId !== 'string' || typeof r.fileId !== 'string') {
    throw new Error(`${method} requires { realmId, fileId }`)
  }
  return { realmId: r.realmId, fileId: r.fileId }
}

function readFolderPath(params: unknown): string {
  const v = asRecord(params).folderPath
  if (typeof v !== 'string') throw new Error('sharedFile.shareFolder requires { folderPath }')
  return v
}

// A placement goes at `parentPath/name`: an absolute folder path and one path segment. Refused here
// rather than handed to the op, so a malformed call fails loudly instead of as an untyped refusal.
function readPlaceParams(params: unknown): { realmId: string; parentPath: string; name: string } {
  const op = 'sharedFile.place'
  const realmId = readId(params, 'realmId', op)
  const { parentPath, name } = asRecord(params)
  if (typeof parentPath !== 'string' || !parentPath.startsWith('/')) {
    throw new Error(`${op} requires { parentPath } (an absolute folder path)`)
  }
  if (typeof name !== 'string' || name.trim() === '' || name.includes('/') || name === '.' || name === '..') {
    throw new Error(`${op} requires { name } (one path segment)`)
  }
  return { realmId, parentPath, name }
}
