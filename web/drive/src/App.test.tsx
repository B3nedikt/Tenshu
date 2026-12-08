import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import i18n from './i18n'

// Each tab view reads the bridge on mount; stub the list calls + the APEX
// constant the Settings view reads.
vi.mock('./lib/proxy', () => ({
  // L6: this browser's stored display — none yet (the local copy stands).
  driveSettings: async () => ({ ok: false, error: { kind: 'no_device' } }),
  setDriveListing: async () => ({ ok: true }),
  setDriveDetailsPane: async () => ({ ok: true }),
  recentFiles: async () => [],
  listFiles: async () => [],
  // drive-shared-placements.md §4: no folders shared with you placed here.
  memberPlacements: async () => [],
  listShares: async () => [],
  // The shell mounts SyncBanner; a healthy realm renders nothing, whatever its last sync (the
  // freshness branch was retired 2026-11-16 — the apex's sync dot says when).
  syncHealth: async () => ({
    connectivity: 'online',
    isSyncing: false,
    pendingBlockCount: 0,
    lastSyncedAtMillis: Date.now(),
  }),
  schemaFence: async () => ({ fenced: false, serviceIds: [] }),
  syncNow: async () => true,
  // W12: the banner subscribes as well as snapshotting. No pushes needed here — the shell test
  // only cares that mounting works.
  subscribeSyncHealth: () => () => undefined,
  // One-runtime-per-origin: this tab holds it, so RuntimeBanner renders nothing.
  runtimeLease: async () => 'held',
  runtimeUseHere: async () => undefined,
  APEX: 'http://localhost:5173',
}))

const App = (await import('./App')).default

function renderApp() {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  render(
    <QueryClientProvider client={queryClient}>
      <App />
    </QueryClientProvider>,
  )
}

// The section and the open folder live in the URL (useAppRoute), so each test starts at the root.
beforeEach(() => window.history.replaceState(null, '', '/'))

describe('App', () => {
  it('opens on Home and switches between all tabs', async () => {
    renderApp()

    // Home is the default view.
    await screen.findByText(/Nothing here yet/i)

    await userEvent.click(screen.getByRole('button', { name: 'My files' }))
    expect(await screen.findByText('This folder is empty.')).toBeInTheDocument()

    await userEvent.click(screen.getByRole('button', { name: 'Shared links' }))
    expect(await screen.findByText(/haven.t shared anything/i)).toBeInTheDocument()

    await userEvent.click(screen.getByRole('button', { name: 'Settings' }))
    expect(await screen.findByText('About')).toBeInTheDocument()
  })

  it('has no headline and keeps its sections in one navigation landmark', async () => {
    renderApp()
    await screen.findByText(/Nothing here yet/i)
    // The apex top bar names the app; the frame repeats nothing (web-apps-layout.md §3.1).
    expect(screen.queryByRole('heading', { name: 'Drive' })).toBeNull()
    expect(screen.getByRole('navigation', { name: 'Drive sections' })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Home' })).toHaveAttribute('aria-current', 'page')
  })

  it('keeps the section in the path and the open folder in the fragment', async () => {
    renderApp()
    await screen.findByText(/Nothing here yet/i)
    await userEvent.click(screen.getByRole('button', { name: 'My files' }))
    expect(window.location.pathname).toBe('/files')
    await userEvent.click(screen.getByRole('button', { name: 'Settings' }))
    expect(window.location.pathname).toBe('/settings')
    await userEvent.click(screen.getByRole('button', { name: 'Home' }))
    expect(window.location.pathname).toBe('/')
  })

  it('opens the section and folder a URL names', async () => {
    window.history.replaceState(null, '', '/files#/Tax%20papers')
    renderApp()
    expect(screen.getByRole('button', { name: 'My files' })).toHaveAttribute('aria-current', 'page')
    // The breadcrumb shows the folder from the fragment; ⚠⚠ its name never reaches the path.
    expect(await screen.findByRole('navigation', { name: 'Breadcrumb' })).toHaveTextContent('Tax papers')
    expect(window.location.pathname).toBe('/files')
  })

  it('an unknown path opens Home', async () => {
    window.history.replaceState(null, '', '/Tax%20papers')
    renderApp()
    expect(await screen.findByText(/Nothing here yet/i)).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Home' })).toHaveAttribute('aria-current', 'page')
  })
})

describe('App in German', () => {
  it('shows the shell, the sections and a view in German', async () => {
    await i18n.changeLanguage('de')
    renderApp()
    expect(await screen.findByText('Hier ist noch nichts. Lade eine Datei hoch, um loszulegen.')).toBeInTheDocument()
    expect(screen.getByRole('navigation', { name: 'Drive-Bereiche' })).toBeInTheDocument()
    for (const label of ['Start', 'Suche', 'Freigegebene Links', 'Für mich freigegeben', 'Einstellungen']) {
      expect(screen.getByRole('button', { name: label })).toBeInTheDocument()
    }
    await userEvent.click(screen.getByRole('button', { name: 'Meine Dateien' }))
    expect(await screen.findByText('Dieser Ordner ist leer.')).toBeInTheDocument()
    expect(screen.getByLabelText('Sortieren nach')).toBeInTheDocument()
    expect(screen.getByRole('option', { name: 'Änderungsdatum' })).toBeInTheDocument()
  })
})
