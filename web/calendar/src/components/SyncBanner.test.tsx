import { beforeEach, describe, expect, it, vi } from 'vitest'
import { act, screen, waitFor } from '@testing-library/react'
import { SyncBanner } from './SyncBanner'
import { resetProxy, streams } from '../test/proxyMock'
import { renderWithProviders } from '../test/render'

vi.mock('../lib/proxy', async () => (await import('../test/proxyMock')).proxyModule)

beforeEach(() => resetProxy())

describe('SyncBanner', () => {
  it('says Calendar is held and offers the reload, only while it is', async () => {
    renderWithProviders(<SyncBanner />)
    await waitFor(() => expect(streams.held.open()).toBe(1))
    expect(screen.queryByRole('status')).toBeNull()

    act(() => streams.held.push(true))
    expect(screen.getByRole('status')).toHaveTextContent('Reload this tab to show and save everything')
    expect(screen.getByRole('status')).toHaveTextContent('changes can’t be saved here')
    expect(screen.getByRole('button', { name: 'Reload' })).toBeInTheDocument()

    act(() => streams.held.push(false))
    expect(screen.queryByRole('status')).toBeNull()
  })

  it('offers no button inside the apex frame, where reloading the frame changes nothing', async () => {
    const parent = vi.spyOn(window, 'parent', 'get').mockReturnValue({} as Window)
    try {
      renderWithProviders(<SyncBanner />)
      await waitFor(() => expect(streams.held.open()).toBe(1))
      act(() => streams.held.push(true))
      expect(screen.getByRole('status')).toHaveTextContent('Reload this tab')
      expect(screen.queryByRole('button', { name: 'Reload' })).toBeNull()
    } finally {
      parent.mockRestore()
    }
  })

  it('shows nothing once the stream has ended', async () => {
    renderWithProviders(<SyncBanner />)
    await waitFor(() => expect(streams.held.open()).toBe(1))
    act(() => streams.held.push(true))
    act(() => streams.held.fail(new Error('observe_ended')))
    expect(screen.queryByRole('status')).toBeNull()
  })
})
