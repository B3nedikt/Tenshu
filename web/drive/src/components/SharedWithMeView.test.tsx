import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

const connectedContacts = vi.fn()
const pollPendingGrants = vi.fn()
const acceptGrant = vi.fn()
const declineGrant = vi.fn()
const realmMembers = vi.fn()
const sharedWithMe = vi.fn()
const placeSharedFolder = vi.fn()
const removeSharedFolder = vi.fn()
const sharedFolders = vi.fn()
const details = vi.fn()
vi.mock('../lib/proxy', () => ({
  placeSharedFolder: (...args: unknown[]) => placeSharedFolder(...args),
  removeSharedFolder: (id: string) => removeSharedFolder(id),
  sharedFolders: () => sharedFolders(),
  details: (path: string) => details(path),
  connectedContacts: () => connectedContacts(),
  pollPendingGrants: () => pollPendingGrants(),
  acceptGrant: (fp: string) => acceptGrant(fp),
  declineGrant: (fp: string) => declineGrant(fp),
  realmMembers: (id: string) => realmMembers(id),
  sharedWithMe: () => sharedWithMe(),
  // SharedFolderBrowser pulls these via the same module; stub so its import resolves.
  browseSharedFolder: vi.fn(async () => []),
  readSharedFile: vi.fn(async () => ({ ok: true, bytes: null })),
}))

const { SharedWithMeView } = await import('./SharedWithMeView')

function renderView(onOpenFolder?: (path: string) => void) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  render(
    <QueryClientProvider client={queryClient}>
      <SharedWithMeView onOpenFolder={onOpenFolder} />
    </QueryClientProvider>,
  )
}

afterEach(() => {
  connectedContacts.mockReset()
  pollPendingGrants.mockReset()
  acceptGrant.mockReset()
  declineGrant.mockReset()
  realmMembers.mockReset()
  sharedWithMe.mockReset()
  placeSharedFolder.mockReset()
  removeSharedFolder.mockReset()
  sharedFolders.mockReset()
  details.mockReset()
})

beforeEach(() => {
  // Default: no joined realms unless a test overrides it.
  sharedWithMe.mockResolvedValue([])
  connectedContacts.mockResolvedValue([])
  pollPendingGrants.mockResolvedValue([])
  sharedFolders.mockResolvedValue([])
  // Nothing personal at any path.
  details.mockResolvedValue({ ok: true, row: null })
  placeSharedFolder.mockResolvedValue({ ok: true })
  removeSharedFolder.mockResolvedValue({ ok: true })
})

// A *Shared with me* row: not in Files unless `placement` says where.
function realm(
  sharedRealmId: string,
  name: string | null,
  placement: { parentPath: string; name: string } | null = null,
  placementKnown = true,
) {
  return {
    sharedRealmId,
    name,
    placement: placement && { sharedRealmId, ...placement },
    placementKnown,
  }
}

describe('SharedWithMeView', () => {
  it('empty state when nothing is shared', async () => {
    connectedContacts.mockResolvedValue([])
    pollPendingGrants.mockResolvedValue([])
    renderView()
    expect(await screen.findByText(/Nothing shared with you yet/i)).toBeInTheDocument()
  })

  it('lists joined shared folders and opens the browser', async () => {
    connectedContacts.mockResolvedValue([])
    pollPendingGrants.mockResolvedValue([])
    sharedWithMe.mockResolvedValue([{ sharedRealmId: 'realm-1', name: 'Holiday Photos' }])
    renderView()

    await userEvent.click(await screen.findByText('Holiday Photos'))
    // The browser takes over — its breadcrumb shows the realm name + a back link.
    expect(await screen.findByRole('button', { name: 'Shared with me' })).toBeInTheDocument()
  })

  it('falls back to a label when the wrapper name has not synced', async () => {
    connectedContacts.mockResolvedValue([])
    pollPendingGrants.mockResolvedValue([])
    sharedWithMe.mockResolvedValue([{ sharedRealmId: 'realm-2', name: null }])
    renderView()
    expect(await screen.findByText('Shared folder')).toBeInTheDocument()
  })

  it('renders a pending grant with the grantor petname resolved from contacts', async () => {
    connectedContacts.mockResolvedValue([
      { personId: 'p1', displayName: 'Alice', fingerprint: 'fp-1', grantable: true },
    ])
    pollPendingGrants.mockResolvedValue([
      { grantorFingerprint: 'fp-1', discoveredAtMillis: Date.UTC(2024, 0, 1) },
    ])
    renderView()
    expect(await screen.findByText('Alice shared a folder with you')).toBeInTheDocument()
  })

  it('accepts a grant and shows the joined realm members', async () => {
    connectedContacts.mockResolvedValue([
      { personId: 'p1', displayName: 'Alice', fingerprint: 'fp-1', grantable: true },
    ])
    pollPendingGrants.mockResolvedValue([
      { grantorFingerprint: 'fp-1', discoveredAtMillis: Date.UTC(2024, 0, 1) },
    ])
    acceptGrant.mockResolvedValueOnce('realm-1')
    realmMembers.mockResolvedValue([
      { memberId: 'm1', displayName: 'Alice', contactFingerprint: 'fp-1', role: 'owner' },
    ])
    renderView()

    await userEvent.click(await screen.findByRole('button', { name: 'Accept' }))
    await waitFor(() => expect(acceptGrant).toHaveBeenCalledWith('fp-1'))
    expect(await screen.findByText(/You joined the folder/i)).toBeInTheDocument()
    await waitFor(() => expect(realmMembers).toHaveBeenCalledWith('realm-1'))
  })

  it('declines a grant', async () => {
    connectedContacts.mockResolvedValue([])
    pollPendingGrants.mockResolvedValue([
      { grantorFingerprint: 'fp-9', discoveredAtMillis: Date.UTC(2024, 0, 1) },
    ])
    declineGrant.mockResolvedValueOnce(true)
    renderView()

    await userEvent.click(await screen.findByRole('button', { name: 'Decline' }))
    await waitFor(() => expect(declineGrant).toHaveBeenCalledWith('fp-9'))
  })

  // ── drive-shared-placements.md §4.2: putting a share in Files ──────────────────────────────────

  it('adds a share to Files at the top level under its own name', async () => {
    sharedWithMe.mockResolvedValue([realm('realm-1', 'Trip')])
    renderView()
    await userEvent.click(await screen.findByRole('button', { name: 'Add to My files' }))
    await waitFor(() => expect(placeSharedFolder).toHaveBeenCalledWith('realm-1', '/', 'Trip'))
    expect(details).toHaveBeenCalledWith('/Trip')
  })

  it('numbers the name past a placement and a personal entry that hold it', async () => {
    sharedWithMe.mockResolvedValue([
      realm('realm-1', 'Trip'),
      realm('realm-0', 'Other', { parentPath: '/', name: 'Trip' }),
    ])
    details.mockImplementation(async (path: string) => ({
      ok: true,
      row: path === '/Trip (2)' ? { path } : null,
    }))
    renderView()
    await userEvent.click(await screen.findByRole('button', { name: 'Add to My files' }))
    await waitFor(() => expect(placeSharedFolder).toHaveBeenCalledWith('realm-1', '/', 'Trip (3)'))
  })

  it('places nothing when a name cannot be checked, and says so', async () => {
    sharedWithMe.mockResolvedValue([realm('realm-1', 'Trip')])
    details.mockResolvedValue({ ok: false, error: { kind: 'read' } })
    renderView()
    await userEvent.click(await screen.findByRole('button', { name: 'Add to My files' }))
    expect(await screen.findByRole('alert')).toHaveTextContent("Couldn't change My files.")
    expect(placeSharedFolder).not.toHaveBeenCalled()
  })

  it('adds two shares of one name one after the other, so each gets its own name', async () => {
    const placed = new Map<string, string>()
    sharedWithMe.mockImplementation(async () =>
      ['r1', 'r2'].map((id) => realm(id, 'Trip', placed.has(id) ? { parentPath: '/', name: placed.get(id)! } : null)),
    )
    // The first placement is slow to land: the second add is tapped while it is still in flight.
    let landFirst = () => {}
    const firstLanded = new Promise<void>((resolve) => (landFirst = resolve))
    placeSharedFolder.mockImplementation(async (id: string, _parent: string, name: string) => {
      if (id === 'r1') await firstLanded
      placed.set(id, name)
      return { ok: true }
    })
    renderView()
    const [first, second] = await screen.findAllByRole('button', { name: 'Add to My files' })
    await userEvent.click(first!)
    await waitFor(() => expect(placeSharedFolder).toHaveBeenCalledTimes(1))
    await userEvent.click(second!)
    // The second waits for the first, rather than choosing its name from a read the first has not landed in.
    await new Promise((resolve) => setTimeout(resolve, 50))
    expect(placeSharedFolder).toHaveBeenCalledTimes(1)
    landFirst()
    await waitFor(() => expect(placeSharedFolder).toHaveBeenCalledTimes(2))
    expect(placeSharedFolder).toHaveBeenNthCalledWith(1, 'r1', '/', 'Trip')
    expect(placeSharedFolder).toHaveBeenNthCalledWith(2, 'r2', '/', 'Trip (2)')
  })

  it('shows a refused add', async () => {
    sharedWithMe.mockResolvedValue([realm('realm-1', 'Trip')])
    placeSharedFolder.mockResolvedValue({ ok: false, error: { kind: 'place', message: 'refused' } })
    renderView()
    await userEvent.click(await screen.findByRole('button', { name: 'Add to My files' }))
    expect(await screen.findByRole('alert')).toHaveTextContent("Couldn't change My files.")
  })

  it('offers neither Add nor Remove while the placements cannot be read', async () => {
    sharedWithMe.mockResolvedValue([realm('realm-1', 'Trip', null, false)])
    renderView()
    expect(await screen.findByText('Trip')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Add to My files' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: 'Remove from My files' })).not.toBeInTheDocument()
  })

  it('a placed share offers Show in Files, which opens its folder, and Remove from Files', async () => {
    sharedWithMe.mockResolvedValue([realm('realm-1', 'Trip', { parentPath: '/Work', name: 'Trip' })])
    details.mockImplementation(async (path: string) => ({ ok: true, row: path === '/Work' ? { path } : null }))
    const onOpenFolder = vi.fn()
    renderView(onOpenFolder)
    expect(screen.queryByRole('button', { name: 'Add to My files' })).not.toBeInTheDocument()
    await userEvent.click(await screen.findByRole('button', { name: 'Show in My files' }))
    await waitFor(() => expect(onOpenFolder).toHaveBeenCalledWith('/Work'))
    await userEvent.click(screen.getByRole('button', { name: 'Remove from My files' }))
    await waitFor(() => expect(removeSharedFolder).toHaveBeenCalledWith('realm-1'))
  })

  it('Show in Files opens the top level for a share whose folder is gone', async () => {
    sharedWithMe.mockResolvedValue([realm('realm-1', 'Trip', { parentPath: '/Gone', name: 'Trip' })])
    const onOpenFolder = vi.fn()
    renderView(onOpenFolder)
    await userEvent.click(await screen.findByRole('button', { name: 'Show in My files' }))
    await waitFor(() => expect(onOpenFolder).toHaveBeenCalledWith('/'))
  })

  it('after accepting, asks to add the share to Files', async () => {
    pollPendingGrants.mockResolvedValue([{ grantorFingerprint: 'fp-1', discoveredAtMillis: 0 }])
    acceptGrant.mockResolvedValueOnce('realm-1')
    realmMembers.mockResolvedValue([])
    sharedWithMe.mockResolvedValue([realm('realm-1', 'Trip')])
    renderView()
    await userEvent.click(await screen.findByRole('button', { name: 'Accept' }))
    expect(await screen.findByText('Add Trip to My files?')).toBeInTheDocument()
    await userEvent.click(screen.getByRole('button', { name: 'Add' }))
    await waitFor(() => expect(placeSharedFolder).toHaveBeenCalledWith('realm-1', '/', 'Trip'))
    expect(screen.queryByText('Add Trip to My files?')).not.toBeInTheDocument()
  })

  it('Not now keeps Add to Files on the row and places nothing', async () => {
    pollPendingGrants.mockResolvedValue([{ grantorFingerprint: 'fp-1', discoveredAtMillis: 0 }])
    acceptGrant.mockResolvedValueOnce('realm-1')
    realmMembers.mockResolvedValue([])
    sharedWithMe.mockResolvedValue([realm('realm-1', 'Trip')])
    renderView()
    await userEvent.click(await screen.findByRole('button', { name: 'Accept' }))
    await userEvent.click(await screen.findByRole('button', { name: 'Not now' }))
    expect(screen.queryByText('Add Trip to My files?')).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Add to My files' })).toBeInTheDocument()
    expect(placeSharedFolder).not.toHaveBeenCalled()
  })

  it('does not ask about a share already in Files', async () => {
    pollPendingGrants.mockResolvedValue([{ grantorFingerprint: 'fp-1', discoveredAtMillis: 0 }])
    acceptGrant.mockResolvedValueOnce('realm-1')
    realmMembers.mockResolvedValue([])
    sharedWithMe.mockResolvedValue([realm('realm-1', 'Trip', { parentPath: '/', name: 'Trip' })])
    renderView()
    await screen.findByRole('button', { name: 'Show in My files' })
    await userEvent.click(screen.getByRole('button', { name: 'Accept' }))
    await waitFor(() => expect(acceptGrant).toHaveBeenCalled())
    expect(screen.queryByText('Add Trip to My files?')).not.toBeInTheDocument()
  })

  it('waits for an unnamed share to get its name before adding it', async () => {
    let named = false
    sharedWithMe.mockImplementation(async () => [realm('realm-1', named ? 'Trip' : null)])
    renderView()
    await userEvent.click(await screen.findByRole('button', { name: 'Add to My files' }))
    expect(await screen.findByText('Adding to My files…')).toBeInTheDocument()
    expect(placeSharedFolder).not.toHaveBeenCalled()
    named = true
    // The list is read again every few seconds while an add waits.
    await waitFor(() => expect(placeSharedFolder).toHaveBeenCalledWith('realm-1', '/', 'Trip'), {
      timeout: 5_000,
    })
  }, 10_000)
})
