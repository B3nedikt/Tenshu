import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

const storageStatus = vi.fn()
const documentConsent = vi.fn()
const documentSearchStatus = vi.fn()
const setDocumentRealmConsent = vi.fn()
const setDocumentDeviceConsent = vi.fn()
vi.mock('../lib/proxy', () => ({
  APEX: 'http://localhost:5173',
  storageStatus: () => storageStatus(),
  documentConsent: () => documentConsent(),
  documentSearchStatus: () => documentSearchStatus(),
  setDocumentRealmConsent: (f: string, on: boolean) => setDocumentRealmConsent(f, on),
  setDocumentDeviceConsent: (f: string, on: boolean) => setDocumentDeviceConsent(f, on),
}))

const { SettingsView } = await import('./SettingsView')
const { APEX } = await import('../lib/proxy')
const { default: i18n } = await import('../i18n')

function renderSettings() {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  render(
    <QueryClientProvider client={queryClient}>
      <SettingsView />
    </QueryClientProvider>,
  )
}

const unset = { realm: 'unset', device: 'unset' }

beforeEach(() => {
  documentConsent.mockResolvedValue({ ok: true, documents: unset, scans: unset })
  documentSearchStatus.mockResolvedValue({ ok: true, loading: false, total: 0, done: 0, awaiting: 0, completed: true, searchable: 0 })
  setDocumentRealmConsent.mockResolvedValue({ ok: true })
  setDocumentDeviceConsent.mockResolvedValue({ ok: true })
})

afterEach(() => {
  storageStatus.mockReset()
  documentConsent.mockReset()
  documentSearchStatus.mockReset()
  setDocumentRealmConsent.mockReset()
  setDocumentDeviceConsent.mockReset()
})

describe('SettingsView', () => {
  it('shows the about blurb and a Tenshu account hand-off link', () => {
    storageStatus.mockResolvedValue(null)
    renderSettings()

    expect(screen.getByText('About')).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Manage account in Tenshu' })).toHaveAttribute(
      'href',
      APEX,
    )
  })

  it('links the privacy policy in the UI language', async () => {
    storageStatus.mockResolvedValue(null)
    await i18n.changeLanguage('de')
    renderSettings()

    const link = screen.getByRole('link', { name: 'Datenschutzerklärung' })
    expect(link).toHaveAttribute('href', 'https://tenshu.app/legal/privacy/de')
    expect(link).toHaveAttribute('target', '_blank')
  })

  // The UI falls back to English for a browser language it has no catalogue for, and the link with it.
  it('labels the link in English for a reader the policy is not published for', async () => {
    storageStatus.mockResolvedValue(null)
    vi.spyOn(navigator, 'language', 'get').mockReturnValue('es-ES')
    await i18n.changeLanguage('es')
    renderSettings()

    expect(screen.getByRole('link', { name: 'Privacy policy' })).toHaveAttribute(
      'href',
      'https://tenshu.app/legal/privacy/en',
    )
  })

  it('shows a no-plan hand-off when there is no storage', async () => {
    storageStatus.mockResolvedValue({ hasStorage: false, usedBytes: 0, limitBytes: 0 })
    renderSettings()

    expect(await screen.findByText(/No storage plan on this device/)).toBeInTheDocument()
  })

  it('shows used-of-limit when a storage plan is bound', async () => {
    storageStatus.mockResolvedValue({
      hasStorage: true,
      usedBytes: 512 * 1024 * 1024,
      limitBytes: 1024 * 1024 * 1024,
    })
    renderSettings()

    await waitFor(() => {
      expect(screen.getByText(/512 MB of 1 GB used/)).toBeInTheDocument()
    })
  })

  // drive-content-search.md §27, CS6-D3: the same two switches as every device.
  describe('search inside documents', () => {
    it('shows an unset switch as off, and hides scans until documents are on', async () => {
      storageStatus.mockResolvedValue(null)
      await i18n.changeLanguage('en')
      renderSettings()
      const realm = await screen.findByRole('switch', { name: /For your realm/ })
      expect(realm).not.toBeChecked()
      expect(screen.getByRole('switch', { name: /In this browser/ })).toBeDisabled()
      expect(screen.queryByText('Include scans')).not.toBeInTheDocument()
    })

    it('turns the realm on with one tap', async () => {
      storageStatus.mockResolvedValue(null)
      await i18n.changeLanguage('en')
      const user = userEvent.setup()
      renderSettings()
      await user.click(await screen.findByRole('switch', { name: /For your realm/ }))
      await waitFor(() => expect(setDocumentRealmConsent).toHaveBeenCalledWith('documents', true))
    })

    // ⚠⚠ Off for the realm withdraws the shared text from every device: it asks first.
    it('asks before turning the realm off, and writes nothing on cancel', async () => {
      storageStatus.mockResolvedValue(null)
      documentConsent.mockResolvedValue({ ok: true, documents: { realm: 'on', device: 'on' }, scans: unset })
      await i18n.changeLanguage('en')
      const user = userEvent.setup()
      renderSettings()
      const switches = await screen.findAllByRole('switch', { name: /For your realm/ })
      expect(switches[0]).toBeChecked()
      expect(screen.getByText('Include scans')).toBeInTheDocument()
      await user.click(switches[0]!)
      expect(await screen.findByText('Turn off for your realm?')).toBeInTheDocument()
      await user.click(screen.getByRole('button', { name: 'Cancel' }))
      expect(setDocumentRealmConsent).not.toHaveBeenCalled()

      await user.click(switches[0]!)
      await user.click(await screen.findByRole('button', { name: 'Turn off' }))
      await waitFor(() => expect(setDocumentRealmConsent).toHaveBeenCalledWith('documents', false))
    })

    it('turns this browser off alone', async () => {
      storageStatus.mockResolvedValue(null)
      documentConsent.mockResolvedValue({ ok: true, documents: { realm: 'on', device: 'on' }, scans: unset })
      await i18n.changeLanguage('en')
      const user = userEvent.setup()
      renderSettings()
      const browser = await screen.findAllByRole('switch', { name: /In this browser/ })
      await user.click(browser[0]!)
      await waitFor(() => expect(setDocumentDeviceConsent).toHaveBeenCalledWith('documents', false))
      expect(setDocumentRealmConsent).not.toHaveBeenCalled()
    })

    it('says a switch that did not change did not change', async () => {
      storageStatus.mockResolvedValue(null)
      setDocumentRealmConsent.mockResolvedValue({ ok: false })
      await i18n.changeLanguage('en')
      const user = userEvent.setup()
      renderSettings()
      await user.click(await screen.findByRole('switch', { name: /For your realm/ }))
      expect(await screen.findByText(/The setting didn't change/)).toBeInTheDocument()
    })
  })
})
