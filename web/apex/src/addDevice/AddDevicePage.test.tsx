// The add-a-device wizard: the plan gate, each step, the hand-over to the pairing session, and the
// button names it tells people to press in the native app.
import { existsSync, readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { MemoryRouter, Route, Routes, useLocation } from 'react-router'
import type {
  ApprovePairingError,
  HostPairingSession,
  HostPairingStatus,
  PairingApi,
  TResult,
} from '@tenshu/sdk/onboarding'
import { MockPublisherClient } from '../control/services/publisherClient'
import { PublisherClientProvider } from '../control/services/PublisherClientProvider'
import { StorageStatusContext, type StorageStatusReader } from '../control/services/storageStatusContext'
import { RealmDeviceCountContext } from './realmDevicesContext'

const showMock = vi.fn<PairingApi['show']>()
vi.mock('@tenshu/sdk/onboarding', () => ({ Pairing: { show: () => showMock() } }))

import { AddDevicePage } from './AddDevicePage'
import { AddDeviceCard } from './AddDeviceCard'
import { RESUME_DELAY_MS } from './useHostPairing'

const CHROME_ON_MAC =
  'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36'
const CHROME_ON_ANDROID =
  'Mozilla/5.0 (Linux; Android 16; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36'

const FUNDED: StorageStatusReader = () =>
  Promise.resolve({ hasStorage: true, usedBytes: 0, limitBytes: 1 })
/** A new realm without a plan, as the runtime reports it: "storage" the relay refuses. */
const UNFUNDED: StorageStatusReader = () =>
  Promise.resolve({ hasStorage: true, usedBytes: 0, limitBytes: 1, provisional: true })
/** The first read after a reload, before the runtime has looked at the plan record. */
const NOT_READ_YET: StorageStatusReader = () =>
  Promise.resolve({ hasStorage: false, usedBytes: 0, limitBytes: 0 })

/**
 * The runtime's pairing state as the SDK has it: ONE context, reused by every `show()` until a LIVE
 * session is cancelled. Cancelling a session whose poll dropped ends nothing.
 */
function fakePairing(
  approveResult: TResult<void, ApprovePairingError> = { ok: true, value: undefined },
  cancelMs = 0,
) {
  let minted = 0
  let code: string | null = null
  let current: ((status: HostPairingStatus) => void) | null = null
  const approved: string[] = []
  showMock.mockImplementation(() => {
    code ??= `tenshu://join?k=code-${++minted}`
    let terminal = false
    let observer: ((status: HostPairingStatus) => void) | null = null
    const emit = (status: HostPairingStatus) => {
      if (terminal) return
      if (status.kind === 'error') terminal = true
      observer?.(status)
    }
    current = emit
    const uri = code
    const session: HostPairingSession = {
      observe: cb => {
        observer = cb
        cb({ kind: 'showing', pairingUri: uri })
        return () => {
          observer = null
        }
      },
      approve: async id => {
        approved.push(id)
        return approveResult
      },
      cancel: async () => {
        if (cancelMs > 0) await new Promise(r => setTimeout(r, cancelMs))
        if (!terminal) code = null
        terminal = true
      },
    }
    return Promise.resolve({ ok: true, value: session })
  })
  return {
    approved,
    emit: (status: HostPairingStatus) => act(() => current?.(status)),
    /** The code a device could join with right now. */
    liveCode: () => code,
  }
}

const REQUEST: HostPairingStatus = { kind: 'request', deviceId: 'peer-9', deviceName: 'Pixel 9', sas: '123 456' }

/** Fake time in steps React can render between. */
async function seconds(n: number) {
  for (let i = 0; i < n; i++) await act(() => vi.advanceTimersByTimeAsync(1000))
}

const signedIn = () =>
  new MockPublisherClient({ identityMethod: { kind: 'email', address: 'a@example.com' }, displayName: null })

function Landed() {
  const { pathname } = useLocation()
  return <p>landed {pathname}</p>
}

function renderAt(
  path: string,
  {
    storage = FUNDED,
    count = 1,
    client = new MockPublisherClient(),
  }: { storage?: StorageStatusReader; count?: number | null; client?: MockPublisherClient } = {},
) {
  return render(
    <PublisherClientProvider client={client}>
      <StorageStatusContext.Provider value={storage}>
        <RealmDeviceCountContext.Provider
          value={cb => {
            if (count !== null) cb(count)
            return () => {}
          }}
        >
          <MemoryRouter initialEntries={[path]}>
            <Routes>
              <Route path="/add-device" element={<AddDevicePage />} />
              <Route path="/card" element={<AddDeviceCard />} />
              <Route path="*" element={<Landed />} />
            </Routes>
          </MemoryRouter>
        </RealmDeviceCountContext.Provider>
      </StorageStatusContext.Provider>
    </PublisherClientProvider>,
  )
}

beforeEach(() => {
  showMock.mockReset()
  vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(CHROME_ON_MAC)
})
afterEach(() => {
  vi.useRealTimers()
})

describe('who gets the wizard', () => {
  // ⚠⚠ The point of the whole flow: no device is ever paired into a realm without a plan.
  it.each(['', '?device=android&step=connect'])('asks for a plan first, and shows no code (%s)', async query => {
    fakePairing()
    renderAt(`/add-device${query}`, { storage: UNFUNDED })
    expect(await screen.findByRole('heading', { name: 'Choose a plan first' })).toBeInTheDocument()
    expect(showMock).not.toHaveBeenCalled()
  })

  it('waits for a plan that has only just been activated', async () => {
    const storage = vi.fn(UNFUNDED).mockImplementationOnce(UNFUNDED).mockImplementation(FUNDED)
    renderAt('/add-device?from=plan', { storage })
    expect(screen.getByRole('status')).toHaveTextContent('Checking your plan')
    expect(await screen.findByRole('heading', { name: 'Add a device' }, { timeout: 3000 })).toBeInTheDocument()
    expect(screen.getByText('Your plan is active')).toBeInTheDocument()
  })

  // A paired browser has no commerce session, so nothing but the plan record can vouch for it.
  it('does not ask a realm with a plan for one because a reload read too early', async () => {
    const storage = vi.fn(FUNDED).mockImplementationOnce(NOT_READ_YET)
    renderAt('/add-device', { storage })
    expect(await screen.findByRole('heading', { name: 'Add a device' }, { timeout: 3000 })).toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: 'Choose a plan first' })).toBeNull()
  })

  // Each question can take the runtime seconds; asking must not use up the attempts meanwhile.
  it('does not say there is no plan while a slow answer is on its way', async () => {
    vi.useFakeTimers()
    const storage = vi
      .fn<StorageStatusReader>(async () => {
        await new Promise(r => setTimeout(r, 5000))
        return FUNDED()
      })
      .mockImplementationOnce(NOT_READ_YET)
    renderAt('/add-device', { storage })
    for (let s = 0; s < 8; s++) {
      await seconds(1)
      expect(screen.queryByRole('heading', { name: 'Choose a plan first' })).toBeNull()
    }
    expect(screen.getByRole('heading', { name: 'Add a device' })).toBeInTheDocument()
  })

  it('fetches the plan of a signed-in browser that has not received it', async () => {
    const client = signedIn()
    let fetched = false
    client.syncPlan = async () => {
      fetched = true
      return { kind: 'synced', productId: 'tenshu.drive.free' }
    }
    renderAt('/add-device', { client, storage: () => (fetched ? FUNDED() : UNFUNDED()) })
    expect(await screen.findByRole('heading', { name: 'Add a device' }, { timeout: 3000 })).toBeInTheDocument()
  })

  // They just chose a plan; asking them to choose one again would send them round in a circle.
  it('a signed-in browser whose plan does not arrive can try again', async () => {
    vi.useFakeTimers()
    const client = signedIn()
    const syncPlan = vi.fn(async () => ({ kind: 'error', message: 'down' }) as const)
    client.syncPlan = syncPlan
    let arrived = false
    renderAt('/add-device?from=plan', { client, storage: () => (arrived ? FUNDED() : UNFUNDED()) })
    await seconds(7)
    expect(screen.getByRole('heading', { name: "We couldn't load your plan" })).toBeInTheDocument()
    expect(screen.queryByRole('heading', { name: 'Choose a plan first' })).toBeNull()

    const before = syncPlan.mock.calls.length
    arrived = true
    fireEvent.click(screen.getByRole('button', { name: 'Try again' }))
    await seconds(2)
    expect(syncPlan.mock.calls.length).toBeGreaterThan(before)
    expect(screen.getByRole('heading', { name: 'Add a device' })).toBeInTheDocument()
  })

  it('sends an upgrade on a realm with other devices on to Services', async () => {
    renderAt('/add-device?from=plan', { count: 3 })
    expect(await screen.findByText('landed /control/services')).toBeInTheDocument()
  })

  it('still adds another device when opened from the Devices page', async () => {
    renderAt('/add-device?from=devices', { count: 3 })
    expect(await screen.findByRole('heading', { name: 'Add a device' })).toBeInTheDocument()
    expect(screen.getByRole('link', { name: "I'll do this later" })).toHaveAttribute('href', '/control/data/devices')
  })
})

describe('the steps', () => {
  it('walks an Android phone from choosing to done', async () => {
    const user = userEvent.setup()
    const pairing = fakePairing()
    renderAt('/add-device')

    expect(await screen.findByText('Coming soon')).toBeInTheDocument()
    expect(screen.queryByRole('button', { name: /iPhone/ })).toBeNull()
    await user.click(screen.getByRole('button', { name: 'Android' }))

    expect(screen.getByRole('heading', { name: 'Get Tenshu Control on your phone' })).toBeInTheDocument()
    expect(await screen.findByRole('img', { name: "QR code for the app's store page" })).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Open Google Play' })).toHaveAttribute(
      'href',
      'https://play.google.com/store/apps/details?id=app.tenshu.control.android',
    )
    // The code is good for minutes once scanned, so none is made while the app downloads.
    expect(showMock).not.toHaveBeenCalled()
    await user.click(screen.getByRole('button', { name: "It's installed" }))

    expect(await screen.findByText('tenshu://join?k=code-1')).toBeInTheDocument()
    expect(screen.getByText('I have Tenshu on another device')).toBeInTheDocument()
    pairing.emit(REQUEST)
    expect(screen.getByText('123 456')).toBeInTheDocument()
    expect(screen.getByText(/Pixel 9/)).toBeInTheDocument()
    await user.click(screen.getByRole('button', { name: 'The codes match, add it' }))
    expect(pairing.approved).toEqual(['peer-9'])

    expect(await screen.findByRole('heading', { name: 'Pixel 9 is connected' })).toBeInTheDocument()
    expect(screen.getByRole('link', { name: 'Open Google Play' })).toHaveAttribute(
      'href',
      'https://play.google.com/store/apps/details?id=app.tenshu.drive.android',
    )
    await user.click(screen.getByRole('button', { name: 'Go to Tenshu' }))
    expect(screen.getByText('landed /overview')).toBeInTheDocument()
  })

  it('gives a computer the code to copy, and its own download page', async () => {
    const user = userEvent.setup()
    fakePairing()
    renderAt('/add-device?device=mac&step=install')
    expect(await screen.findByRole('link', { name: 'Open the download page' })).toHaveAttribute(
      'href',
      'https://tenshu.app/apps/control/download/macos',
    )
    await user.click(screen.getByRole('button', { name: "It's installed" }))
    const steps = await screen.findByRole('list')
    expect(within(steps).getByText('Enter code instead')).toBeInTheDocument()
    expect(within(steps).queryByText(/Hold the phone/)).toBeNull()
  })

  it('on the phone itself opens the store directly and offers the code as text', async () => {
    vi.spyOn(navigator, 'userAgent', 'get').mockReturnValue(CHROME_ON_ANDROID)
    const user = userEvent.setup()
    fakePairing()
    renderAt('/add-device?device=android&step=install')
    expect(await screen.findByRole('link', { name: 'Open Google Play' })).toBeInTheDocument()
    expect(screen.queryByRole('img')).toBeNull()
    await user.click(screen.getByRole('button', { name: "It's installed" }))
    expect(await screen.findByText('Enter code instead')).toBeInTheDocument()
  })

  it('a reload of the connect step stays on it', async () => {
    fakePairing()
    renderAt('/add-device?device=android&step=connect')
    expect(await screen.findByText('tenshu://join?k=code-1')).toBeInTheDocument()
  })

  it.each(['?device=iphone&step=connect', '?device=toaster'])('a device it cannot set up starts over (%s)', async query => {
    renderAt(`/add-device${query}`)
    expect(await screen.findByRole('heading', { name: 'Add a device' })).toBeInTheDocument()
  })

  it('never claims a pairing that did not happen here', async () => {
    renderAt('/add-device?device=android&step=done')
    expect(await screen.findByRole('heading', { name: 'Get Tenshu Control on your phone' })).toBeInTheDocument()
  })
})

describe('when pairing does not go to plan', () => {
  it('says the relay cannot be reached, and tries again', async () => {
    const user = userEvent.setup()
    showMock.mockResolvedValueOnce({ ok: false, error: { kind: 'network' } })
    renderAt('/add-device?device=android&step=connect')
    expect(await screen.findByRole('alert')).toHaveTextContent("can't reach the Tenshu relay")
    fakePairing()
    await user.click(screen.getByRole('button', { name: 'Try again' }))
    expect(await screen.findByText(/tenshu:\/\/join/)).toBeInTheDocument()
  })

  it.each([
    ['deviceRemoved', /was removed from your realm before/],
    ['approverRevoked', /can no longer add devices/],
    ['network', /can't reach the Tenshu relay/],
  ] as const)('keeps the request on screen when approval is refused: %s', async (kind, message) => {
    const user = userEvent.setup()
    const pairing = fakePairing({ ok: false, error: { kind } as ApprovePairingError })
    renderAt('/add-device?device=android&step=connect')
    await screen.findByText(/tenshu:\/\/join/)
    pairing.emit(REQUEST)
    await user.click(screen.getByRole('button', { name: 'The codes match, add it' }))
    expect(await screen.findByRole('alert')).toHaveTextContent(message)
    expect(screen.getByText('123 456')).toBeInTheDocument()
  })

  it('codes that differ retire the code and show a new one', async () => {
    const user = userEvent.setup()
    const pairing = fakePairing()
    renderAt('/add-device?device=android&step=connect')
    await screen.findByText('tenshu://join?k=code-1')
    pairing.emit(REQUEST)
    await user.click(screen.getByRole('button', { name: "They don't match" }))
    expect(await screen.findByText(/That device wasn't added/)).toBeInTheDocument()
    await waitFor(() => expect(screen.getByText(/join\?k=code-/)).not.toHaveTextContent('code-1'))
    expect(pairing.approved).toEqual([])
  })

  // ⚠⚠ The relay decides when a poll drops, so a drop must not be a way to keep a rejected code alive.
  it('codes that differ retire the code even while the poll is down', async () => {
    const user = userEvent.setup()
    const pairing = fakePairing()
    renderAt('/add-device?device=android&step=connect')
    await screen.findByText('tenshu://join?k=code-1')
    pairing.emit(REQUEST)
    pairing.emit({ kind: 'error', message: 'dropped' })
    await user.click(screen.getByRole('button', { name: "They don't match" }))
    await waitFor(() => expect(screen.getByText(/join\?k=code-/)).not.toHaveTextContent('code-1'))
  })

  it('a dropped poll comes back with the same code, which a phone may have scanned', async () => {
    const pairing = fakePairing()
    renderAt('/add-device?device=android&step=connect')
    await screen.findByText('tenshu://join?k=code-1')
    pairing.emit({ kind: 'error', message: 'dropped' })
    await waitFor(() => expect(showMock).toHaveBeenCalledTimes(2), { timeout: RESUME_DELAY_MS + 1500 })
    expect(screen.getByText('tenshu://join?k=code-1')).toBeInTheDocument()
    pairing.emit(REQUEST)
    expect(await screen.findByText('123 456')).toBeInTheDocument()
  })
})

describe('the pairing session behind the code', () => {
  const back = () => screen.getByRole('button', { name: 'Back' })
  const installed = () => screen.getByRole('button', { name: "It's installed" })

  it('leaving the code ends it', async () => {
    const user = userEvent.setup()
    const pairing = fakePairing()
    renderAt('/add-device?device=android&step=connect')
    await screen.findByText('tenshu://join?k=code-1')
    await user.click(back())
    await waitFor(() => expect(pairing.liveCode()).toBeNull())
  })

  // ⚠⚠ The cancel of the old session ends whatever code is current when it lands.
  it('coming straight back shows a code a device can join with', async () => {
    const user = userEvent.setup()
    const pairing = fakePairing(undefined, 100)
    renderAt('/add-device?device=android&step=connect')
    await screen.findByText('tenshu://join?k=code-1')
    await user.click(back())
    await user.click(installed())
    const shown = await screen.findByText(/join\?k=code-/)
    await act(() => new Promise(r => setTimeout(r, 250)))
    expect(pairing.liveCode()).not.toBeNull()
    expect(shown).toHaveTextContent(pairing.liveCode()!)
  })

  it('a resumed poll does not swap the device being compared', async () => {
    const user = userEvent.setup()
    const pairing = fakePairing()
    renderAt('/add-device?device=android&step=connect')
    await screen.findByText('tenshu://join?k=code-1')
    pairing.emit(REQUEST)
    pairing.emit({ kind: 'error', message: 'dropped', cause: 'network' })
    await waitFor(() => expect(showMock).toHaveBeenCalledTimes(2), { timeout: RESUME_DELAY_MS + 1500 })
    pairing.emit({ kind: 'request', deviceId: 'peer-other', deviceName: 'Other', sas: '999 999' })
    expect(screen.getByText('123 456')).toBeInTheDocument()
    expect(screen.queryByText('999 999')).toBeNull()
    await user.click(screen.getByRole('button', { name: 'The codes match, add it' }))
    expect(pairing.approved).toEqual(['peer-9'])
  })

  // "Check your connection" would send the user after a problem they do not have.
  it('says so at once when the relay no longer knows this browser', async () => {
    const pairing = fakePairing()
    renderAt('/add-device?device=android&step=connect')
    await screen.findByText('tenshu://join?k=code-1')
    pairing.emit({ kind: 'error', message: 'refused', cause: 'unrecognized' })
    expect(screen.getByRole('heading', { name: 'This browser needs to be connected again' })).toBeInTheDocument()
    expect(screen.getByRole('alert')).not.toHaveTextContent('Check your connection')
  })

  it('moves a screen reader to the digits when a device asks to join', async () => {
    const pairing = fakePairing()
    renderAt('/add-device?device=android&step=connect')
    await screen.findByText('tenshu://join?k=code-1')
    pairing.emit(REQUEST)
    expect(screen.getByRole('heading', { name: 'Does your device show this code?' })).toHaveFocus()
    expect(screen.getByText(/If the codes don't match, don't continue/)).toBeInTheDocument()
  })
})

describe('the overview card', () => {
  it('shows while this browser is the only device', async () => {
    renderAt('/card')
    expect(await screen.findByRole('link', { name: 'Add a device' })).toHaveAttribute('href', '/add-device')
  })

  it.each([
    ['a second device joined', { count: 2 }],
    ['the list has not been read', { count: null }],
    ['there is no plan', { storage: UNFUNDED }],
  ])('stays away when %s', async (_, options) => {
    renderAt('/card', options)
    await act(async () => {})
    expect(screen.queryByRole('link', { name: 'Add a device' })).toBeNull()
  })
})

// The wizard tells people which buttons to press in another app, so the words must be that app's.
describe('button names quoted from Tenshu Control', () => {
  const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), '../../../..')
  const STRINGS = 'apps/control/control-shared/src/commonMain/composeResources'

  it.each([
    ['en', 'values'],
    ['de', 'values-de'],
  ])('%s', (lang, dir) => {
    const path = resolve(ROOT, STRINGS, dir, 'strings.xml')
    expect(existsSync(path)).toBe(true)
    const native = new Set(
      [...readFileSync(path, 'utf8').matchAll(/<string name="[^"]+">([^<]*)<\/string>/g)].map(m => m[1]),
    )
    const { addDevice } = JSON.parse(
      readFileSync(resolve(ROOT, `web/apex/locales/${lang}/onboarding.json`), 'utf8'),
    ) as { addDevice: { connect: { step: Record<string, string>; notFresh: string } } }
    const quoted = Object.values(addDevice.connect.step).flatMap(s =>
      [...s.matchAll(/<b>(.*?)<\/b>/g)].map(m => m[1]),
    )
    const fresh = /[“„](.*?)[”“]/.exec(addDevice.connect.notFresh)?.[1]
    expect(quoted).toHaveLength(3)
    for (const name of [...quoted, fresh]) expect([...native]).toContain(name)
  })
})
