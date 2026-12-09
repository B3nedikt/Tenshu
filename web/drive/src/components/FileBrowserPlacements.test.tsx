// Folders shared with you, placed in Files (drive-shared-placements.md §4.1, §4.4, §4.5, §4.8): drawn
// above the listing and never inside it, opened read-only, renamed / moved / removed through the
// member's own placement op only.
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

const listFiles = vi.fn()
const details = vi.fn()
const memberPlacements = vi.fn()
const placeSharedFolder = vi.fn()
const removeSharedFolder = vi.fn()
const browseSharedFolder = vi.fn()
const rename = vi.fn()
const move = vi.fn()
const sharedFolders = vi.fn()
vi.mock('../lib/proxy', () => ({
  sharedFolders: () => sharedFolders(),
  driveSettings: async () => ({ ok: false, error: { kind: 'no_device' } }),
  setDriveListing: async () => ({ ok: true }),
  setDriveDetailsPane: async () => ({ ok: true }),
  listFiles: (path: string) => listFiles(path),
  details: (path: string) => details(path),
  memberPlacements: () => memberPlacements(),
  placeSharedFolder: (...args: unknown[]) => placeSharedFolder(...args),
  removeSharedFolder: (id: string) => removeSharedFolder(id),
  browseSharedFolder: (...args: unknown[]) => browseSharedFolder(...args),
  readSharedFile: async () => ({ ok: true, bytes: null }),
  rename: (...args: unknown[]) => rename(...args),
  move: (...args: unknown[]) => move(...args),
  deleteEntry: vi.fn(),
  getPreview: async () => ({ ok: true, bytes: null }),
  hasLocalData: async () => false,
}))

const { FileBrowser } = await import('./FileBrowser')

const folder = (path: string) => ({ path, size: 0, lastModified: 0, createdAt: 0, isFolder: true, itemCount: 0 })
const file = (path: string) => ({ path, size: 10, lastModified: 0, createdAt: 0, isFolder: false, itemCount: 0 })
const placement = (sharedRealmId: string, parentPath: string, name: string) => ({ sharedRealmId, parentPath, name })

function renderBrowser(path = '/') {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  return render(
    <QueryClientProvider client={queryClient}>
      <FileBrowser path={path} onPathChange={() => undefined} />
    </QueryClientProvider>,
  )
}

beforeEach(() => {
  listFiles.mockResolvedValue([folder('/Work'), file('/a.txt')])
  // Only /Work exists as a personal entry.
  details.mockImplementation(async (path: string) => ({ ok: true, row: path === '/Work' ? folder('/Work') : null }))
  placeSharedFolder.mockResolvedValue({ ok: true })
  removeSharedFolder.mockResolvedValue({ ok: true })
  browseSharedFolder.mockResolvedValue([])
  sharedFolders.mockResolvedValue([])
})

afterEach(() => vi.clearAllMocks())

async function placementList() {
  return screen.findByRole('list', { name: 'Folders shared with you' })
}

async function openMenu(name: string) {
  await userEvent.click(await screen.findByRole('button', { name: `Actions for ${name}` }))
}

async function rename_(from: string, to: string) {
  await openMenu(from)
  await userEvent.click(screen.getByRole('menuitem', { name: 'Rename' }))
  const input = screen.getByLabelText('New name')
  await userEvent.clear(input)
  await userEvent.type(input, to)
  await userEvent.click(screen.getByRole('button', { name: 'Rename' }))
}

describe('placements in Files', () => {
  it('draws the folder’s placements above the listing, marked as shared, never as listing rows', async () => {
    memberPlacements.mockResolvedValue([placement('r1', '/', 'Trip'), placement('r2', '/Work', 'Deep')])
    renderBrowser()
    const list = await placementList()
    expect(within(list).getByText('Trip')).toBeInTheDocument()
    expect(within(list).getByText('Shared with you')).toBeInTheDocument()
    // A placement whose folder exists is drawn in that folder, not here.
    expect(within(list).queryByText('Deep')).not.toBeInTheDocument()
    // The personal listing is untouched: its own rows, no placement among them.
    const listing = screen.getByRole('list', { name: 'Files' })
    expect(within(listing).getByText('a.txt')).toBeInTheDocument()
    expect(within(listing).queryByText('Trip')).not.toBeInTheDocument()
    // Above the listing, in document order.
    expect(list.compareDocumentPosition(listing) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  })

  it('draws a placement in its own folder', async () => {
    listFiles.mockResolvedValue([])
    memberPlacements.mockResolvedValue([placement('r2', '/Work', 'Deep')])
    renderBrowser('/Work')
    expect(within(await placementList()).getByText('Deep')).toBeInTheDocument()
    // A folder that draws placements shows no empty-state text (as native).
    expect(screen.queryByText('This folder is empty.')).not.toBeInTheDocument()
  })

  it('an empty folder with no placements still says it is empty', async () => {
    listFiles.mockResolvedValue([])
    memberPlacements.mockResolvedValue([placement('r1', '/', 'Trip')])
    renderBrowser('/Work')
    expect(await screen.findByText('This folder is empty.')).toBeInTheDocument()
    expect(screen.queryByRole('list', { name: 'Folders shared with you' })).not.toBeInTheDocument()
  })

  it('draws a placement whose folder is gone at the top level', async () => {
    memberPlacements.mockResolvedValue([placement('r3', '/Gone', 'Orphan')])
    renderBrowser()
    expect(within(await placementList()).getByText('Orphan')).toBeInTheDocument()
  })

  it('draws nothing when the placements cannot be read', async () => {
    memberPlacements.mockRejectedValue(new Error('unreadable'))
    renderBrowser()
    await screen.findByText('a.txt')
    expect(screen.queryByRole('list', { name: 'Folders shared with you' })).not.toBeInTheDocument()
  })

  it('opens a placement read-only in the shared-folder browser', async () => {
    memberPlacements.mockResolvedValue([placement('r1', '/', 'Trip')])
    renderBrowser()
    await userEvent.click(within(await placementList()).getByText('Trip'))
    await waitFor(() => expect(browseSharedFolder).toHaveBeenCalledWith('r1', ''))
    // Back names where it goes: Files.
    expect(screen.getByRole('button', { name: 'My files' })).toBeInTheDocument()
  })

  it('an open share gives way when the user goes to another folder', async () => {
    memberPlacements.mockResolvedValue([placement('r1', '/', 'Trip')])
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
    const tree = (path: string) => (
      <QueryClientProvider client={queryClient}>
        <FileBrowser path={path} onPathChange={() => undefined} />
      </QueryClientProvider>
    )
    const { rerender } = render(tree('/'))
    await userEvent.click(within(await placementList()).getByText('Trip'))
    expect(await screen.findByRole('button', { name: 'My files' })).toBeInTheDocument()

    // Browser Back, the sidebar or a search result moves the URL; the share must not stay on screen.
    rerender(tree('/Work'))
    await waitFor(() => expect(screen.queryByRole('button', { name: 'My files' })).not.toBeInTheDocument())
    expect(listFiles).toHaveBeenCalledWith('/Work')
  })

  it('renames a placement at its own folder, through the placement op only', async () => {
    memberPlacements.mockResolvedValue([placement('r1', '/', 'Trip')])
    renderBrowser()
    await placementList()
    await rename_('Trip', 'Holiday')
    await waitFor(() => expect(placeSharedFolder).toHaveBeenCalledWith('r1', '/', 'Holiday'))
    expect(rename).not.toHaveBeenCalled()
  })

  it('renames an orphan at the top level, where it is drawn', async () => {
    memberPlacements.mockResolvedValue([placement('r3', '/Gone', 'Orphan')])
    renderBrowser()
    await placementList()
    await rename_('Orphan', 'Found')
    await waitFor(() => expect(placeSharedFolder).toHaveBeenCalledWith('r3', '/', 'Found'))
  })

  it.each([
    ['a/b', 'A name can’t contain “/”.'],
    ['..', '“.” and “..” can’t be used as names.'],
    ['Work', 'An item with this name already exists here.'],
    ['Other', 'An item with this name already exists here.'],
  ])('refuses the name %s without calling the op', async (name, message) => {
    memberPlacements.mockResolvedValue([placement('r1', '/', 'Trip'), placement('r9', '/', 'Other')])
    renderBrowser()
    await placementList()
    await rename_('Trip', name)
    expect(await screen.findByText(message)).toBeInTheDocument()
    expect(placeSharedFolder).not.toHaveBeenCalled()
  })

  it('an unchanged name changes nothing', async () => {
    memberPlacements.mockResolvedValue([placement('r1', '/', 'Trip')])
    renderBrowser()
    await placementList()
    await rename_('Trip', 'Trip')
    await waitFor(() => expect(screen.queryByLabelText('New name')).not.toBeInTheDocument())
    expect(placeSharedFolder).not.toHaveBeenCalled()
  })

  it('shows a refused rename', async () => {
    memberPlacements.mockResolvedValue([placement('r1', '/', 'Trip')])
    placeSharedFolder.mockResolvedValue({ ok: false, error: { kind: 'place' } })
    renderBrowser()
    await placementList()
    await rename_('Trip', 'Holiday')
    expect(await screen.findByText("Couldn't change My files.")).toBeInTheDocument()
  })

  it.each([
    ['ended', 'You no longer have access to this shared folder.'],
    ['inside_share', 'A shared folder can\'t go inside another shared folder.'],
    ['name_taken', 'An item with this name already exists here.'],
  ])('words a %s refusal (§16)', async (refusal, message) => {
    memberPlacements.mockResolvedValue([placement('r1', '/', 'Trip')])
    placeSharedFolder.mockResolvedValue({ ok: false, error: { kind: 'place', refusal } })
    renderBrowser()
    await placementList()
    await rename_('Trip', 'Holiday')
    expect(await screen.findByText(message)).toBeInTheDocument()
  })

  it('marks the folders this account shares, and only those (§16)', async () => {
    listFiles.mockResolvedValue([folder('/Work'), folder('/Home'), file('/a.txt')])
    memberPlacements.mockResolvedValue([])
    sharedFolders.mockResolvedValue([placement('o1', '/', 'Work')])
    renderBrowser()
    const listing = await screen.findByRole('list', { name: 'Files' })
    const row = (name: string) => within(listing).getByText(name).closest('li')!
    await waitFor(() => expect(row('Work').querySelector('[data-owner-shared]')).not.toBeNull())
    expect(within(row('Work')).getByText('Shared')).toBeInTheDocument()
    expect(row('Home').querySelector('[data-owner-shared]')).toBeNull()
  })

  it('draws no badge when the shared folders cannot be read', async () => {
    sharedFolders.mockRejectedValue(new Error('unreadable'))
    memberPlacements.mockResolvedValue([])
    renderBrowser()
    const listing = await screen.findByRole('list', { name: 'Files' })
    expect(within(listing).getByText('Work').closest('li')!.querySelector('[data-owner-shared]')).toBeNull()
  })

  it('moves a placement into another folder through the placement op', async () => {
    memberPlacements.mockResolvedValue([placement('r1', '/', 'Trip')])
    renderBrowser()
    await placementList()
    await openMenu('Trip')
    await userEvent.click(screen.getByRole('menuitem', { name: 'Move' }))
    const picker = await screen.findByRole('dialog')
    await userEvent.click(await within(picker).findByText('Work'))
    await userEvent.click(within(picker).getByRole('button', { name: /Move here/i }))
    await waitFor(() => expect(placeSharedFolder).toHaveBeenCalledWith('r1', '/Work', 'Trip'))
    expect(move).not.toHaveBeenCalled()
  })

  it('removes a placement from Files, and shows a refusal', async () => {
    memberPlacements.mockResolvedValue([placement('r1', '/', 'Trip')])
    removeSharedFolder.mockResolvedValueOnce({ ok: false, error: { kind: 'remove' } })
    renderBrowser()
    await placementList()
    await openMenu('Trip')
    await userEvent.click(screen.getByRole('menuitem', { name: 'Remove from My files' }))
    await waitFor(() => expect(removeSharedFolder).toHaveBeenCalledWith('r1'))
    expect(await screen.findByRole('alert')).toHaveTextContent("Couldn't change My files.")
  })
})
