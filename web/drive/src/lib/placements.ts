// A member's placements: a folder shared WITH this user that they put in their own Files
// (drive-shared-placements.md §4). Pure rules plus the two reads they need, mirroring native
// Drive's `PlacementNames` and `placementsShownIn` (drive-shared-logic), so web and native agree on
// where a placement is drawn and what it may be called.
import type { SharedFolderItem } from '@tenshu/sdk/sharedFiles'
import { details } from './proxy'

// The top level of Files, where *Add* places a share.
export const ROOT = '/'

const MAX_NUMBERED = 99

// `name`, then `name (2)` … `name (99)`, in the order *Add* tries them (§8 Q1).
export function candidates(name: string): string[] {
  const out = [name]
  for (let n = 2; n <= MAX_NUMBERED; n++) out.push(`${name} (${n})`)
  return out
}

// Where a placement is drawn: `parentPath/name`.
export function placementPath(parentPath: string, name: string): string {
  if (parentPath === ROOT || parentPath === '') return `/${name}`
  return `${parentPath.replace(/\/+$/, '')}/${name}`
}

export function normalisePath(path: string): string {
  return '/' + path.replace(/^\/+|\/+$/g, '')
}

// Whether something is at `path` in the personal tree: `true` / `false`, or `null` when the read
// failed. ⚠ Unknown is never "free": guessing would hand the op a name it then refuses (or, at a
// placement's own path, let a personal entry and a placement share a path, §4.8).
export async function personalEntryAt(path: string): Promise<boolean | null> {
  try {
    const r = await details(path)
    return r.ok ? r.row !== null : null
  } catch {
    return null
  }
}

// Which of the given paths still hold a FOLDER; `null` when that could not be told. ⚠ A file now at a
// deleted folder's path is not a parent: counting it would hide the placement from the top level,
// and a file cannot be opened to reach it.
export async function existingFolders(paths: readonly string[]): Promise<Set<string> | null> {
  const found = new Set<string>()
  for (const path of paths) {
    try {
      const r = await details(path)
      if (!r.ok) return null
      if (r.row?.isFolder) found.add(path)
    } catch {
      return null
    }
  }
  return found
}

// Which placements the folder at `folderPath` shows (§4.1, §4.8): those whose parent is that
// folder, and, at the top level, those whose parent no longer exists (moved to Trash or deleted), so
// a share is never lost. `exists` answering `null` shows an orphan nowhere rather than guessing it
// into the top level. Sorted by name, case-insensitively.
export async function placementsShownIn(
  folderPath: string,
  placements: readonly SharedFolderItem[],
  exists: (parents: readonly string[]) => Promise<Set<string> | null> = existingFolders,
): Promise<SharedFolderItem[]> {
  const folder = normalisePath(folderPath)
  const byName = (list: SharedFolderItem[]) =>
    list.sort((a, b) => a.name.localeCompare(b.name, undefined, { sensitivity: 'base' }))
  const direct = placements.filter((p) => normalisePath(p.parentPath) === folder)
  if (folder !== ROOT) return byName(direct)
  const elsewhere = placements.filter((p) => normalisePath(p.parentPath) !== ROOT)
  if (elsewhere.length === 0) return byName(direct)
  const parents = [...new Set(elsewhere.map((p) => normalisePath(p.parentPath)))]
  const existing = await exists(parents)
  if (existing === null) return byName(direct)
  return byName([...direct, ...elsewhere.filter((p) => !existing.has(normalisePath(p.parentPath)))])
}

// The first of `name`, `name (2)` … that neither a placement (`taken`, as `placementPath`s) nor a
// personal entry uses at the top level, or `null` when a personal entry could not be read. Asks one
// name at a time and stops at the first free one, so the usual case is one read.
export async function freeTopLevelName(
  name: string,
  taken: ReadonlySet<string>,
  entryAt: (path: string) => Promise<boolean | null> = personalEntryAt,
): Promise<string | null> {
  for (const candidate of candidates(name)) {
    const path = placementPath(ROOT, candidate)
    if (taken.has(path)) continue
    const there = await entryAt(path)
    if (there === null) return null
    if (!there) return candidate
  }
  return null
}
