// The placement rules web shares with native Drive (`PlacementNames`, `placementsShownIn`):
// drive-shared-placements.md §4.1, §4.8, §8 Q1.
import { describe, expect, it, vi } from 'vitest'

vi.mock('./proxy', () => ({ details: vi.fn() }))

const { candidates, existingFolders, freeTopLevelName, placementPath, placementsShownIn } = await import('./placements')
const { details } = await import('./proxy')

const p = (sharedRealmId: string, parentPath: string, name: string) => ({ sharedRealmId, parentPath, name })

describe('placement names', () => {
  it('numbers from (2) to (99)', () => {
    const all = candidates('Trip')
    expect(all.slice(0, 3)).toEqual(['Trip', 'Trip (2)', 'Trip (3)'])
    expect(all.at(-1)).toBe('Trip (99)')
    expect(all).toHaveLength(99)
  })

  it('joins a parent and a name', () => {
    expect(placementPath('/', 'Trip')).toBe('/Trip')
    expect(placementPath('', 'Trip')).toBe('/Trip')
    expect(placementPath('/Work/', 'Trip')).toBe('/Work/Trip')
  })

  it('skips names a placement or a personal entry holds, and stops at the first free one', async () => {
    const entryAt = vi.fn(async (path: string) => path === '/Trip (2)')
    await expect(freeTopLevelName('Trip', new Set(['/Trip']), entryAt)).resolves.toBe('Trip (3)')
    // The placement's name is never asked about; the personal tree is asked once per candidate.
    expect(entryAt.mock.calls.map((c) => c[0])).toEqual(['/Trip (2)', '/Trip (3)'])
  })

  it('an unreadable name is not free', async () => {
    await expect(freeTopLevelName('Trip', new Set(), async () => null)).resolves.toBeNull()
  })

  it('gives up after (99)', async () => {
    await expect(freeTopLevelName('Trip', new Set(), async () => true)).resolves.toBeNull()
  })
})

describe('placementsShownIn', () => {
  const all = [p('a', '/', 'beta'), p('b', '/Work', 'Alpha'), p('c', '/Gone', 'gamma'), p('d', '/', 'Delta')]

  it('a folder draws the placements whose parent it is', async () => {
    const exists = vi.fn()
    expect(await placementsShownIn('/Work', all, exists)).toEqual([all[1]])
    expect(exists).not.toHaveBeenCalled()
  })

  it('the top level also draws placements whose folder is gone, by name', async () => {
    const shown = await placementsShownIn('/', all, async () => new Set(['/Work']))
    expect(shown.map((x) => x.sharedRealmId)).toEqual(['a', 'd', 'c'])
  })

  it('an unreadable answer draws an orphan nowhere rather than guessing', async () => {
    const shown = await placementsShownIn('/', all, async () => null)
    expect(shown.map((x) => x.sharedRealmId)).toEqual(['a', 'd'])
  })
})

describe('existingFolders', () => {
  const row = (isFolder: boolean) => ({ ok: true as const, row: { isFolder } })

  it('a file at a deleted folder\'s path is not a parent', async () => {
    vi.mocked(details).mockImplementation((async (path: string) =>
      path === '/Work' ? row(true) : path === '/Gone' ? row(false) : { ok: true, row: null }) as never)
    await expect(existingFolders(['/Work', '/Gone', '/Missing'])).resolves.toEqual(new Set(['/Work']))
  })

  it('a failed read is unknown, not absent', async () => {
    vi.mocked(details).mockResolvedValue({ ok: false, error: { kind: 'x' } } as never)
    await expect(existingFolders(['/Work'])).resolves.toBeNull()
  })
})
