// The member's placement handlers (drive-shared-placements.md §4.5): forward a well-formed call to
// the SDK, and refuse a malformed one without calling it — a bad path never reaches `placeSharedRealm`.
import { beforeEach, describe, expect, it, vi } from 'vitest'

const { SharedFiles } = vi.hoisted(() => ({
  SharedFiles: {
    memberPlacements: vi.fn(async () => [{ sharedRealmId: 'r1', name: 'Trip', parentPath: '/' }]),
    placeSharedFolder: vi.fn(async (_r: string, _p: string, _n: string) => ({ ok: true })),
    removeSharedFolder: vi.fn(async (_r: string) => ({ ok: true })),
    readSharedThumbnail: vi.fn(async (_r: string, _f: string, _c: string) => ({ ok: true, bytes: null })),
  },
}))
vi.mock('@tenshu/sdk/sharedFiles', () => ({ SharedFiles }))

const { sharedFileGateway } = await import('./sharedFile')
const handler = (method: string) => sharedFileGateway.handlers[method]!

beforeEach(() => vi.clearAllMocks())

describe('shared-file placement gateway', () => {
  it('forwards well-formed calls', async () => {
    await expect(handler('sharedFile.memberPlacements')(undefined)).resolves.toEqual([
      { sharedRealmId: 'r1', name: 'Trip', parentPath: '/' },
    ])
    await handler('sharedFile.place')({ realmId: 'r1', parentPath: '/Work', name: 'Trip (2)' })
    expect(SharedFiles.placeSharedFolder).toHaveBeenCalledWith('r1', '/Work', 'Trip (2)')
    await handler('sharedFile.removePlacement')({ realmId: 'r1' })
    expect(SharedFiles.removeSharedFolder).toHaveBeenCalledWith('r1')
    await handler('sharedFile.readThumbnail')({ realmId: 'r1', fileId: 'f1', thumbnailClass: 'list' })
    expect(SharedFiles.readSharedThumbnail).toHaveBeenCalledWith('r1', 'f1', 'list')
  })

  it.each<[string, unknown]>([
    ['sharedFile.place', { parentPath: '/', name: 'Trip' }],
    ['sharedFile.place', { realmId: '', parentPath: '/', name: 'Trip' }],
    ['sharedFile.place', { realmId: 'r1', name: 'Trip' }],
    ['sharedFile.place', { realmId: 'r1', parentPath: 'Work', name: 'Trip' }],
    ['sharedFile.place', { realmId: 'r1', parentPath: '/', name: '' }],
    ['sharedFile.place', { realmId: 'r1', parentPath: '/', name: 'a/b' }],
    ['sharedFile.place', { realmId: 'r1', parentPath: '/', name: '..' }],
    ['sharedFile.place', { realmId: 'r1', parentPath: '/', name: '.' }],
    ['sharedFile.removePlacement', {}],
    ['sharedFile.removePlacement', undefined],
    ['sharedFile.readThumbnail', { realmId: 'r1', fileId: 'f1' }],
    ['sharedFile.readThumbnail', { realmId: 'r1', thumbnailClass: 'list' }],
  ])('%s refuses %j without calling the SDK', async (method, params) => {
    await expect(handler(method)(params)).rejects.toThrow(/requires/)
    expect(SharedFiles.placeSharedFolder).not.toHaveBeenCalled()
    expect(SharedFiles.removeSharedFolder).not.toHaveBeenCalled()
    expect(SharedFiles.readSharedThumbnail).not.toHaveBeenCalled()
  })
})
