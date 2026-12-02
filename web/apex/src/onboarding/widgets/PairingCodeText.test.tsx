// The copyable pairing code beside a QR: same secret as the QR, so a copy is
// wiped after its window, or at once when the screen goes away first
// (threat model T-C-06 / T-P-19).
import { afterEach, describe, expect, it, vi } from 'vitest'
import { render, screen, fireEvent, waitFor } from '@testing-library/react'
import { PairingCodeText } from './PairingCodeText'

const CODE = 'tenshu://offer?k=AAAA&g=BBBB&d=CCCC&s=DDDD&n=This%20Browser'

describe('PairingCodeText', () => {
  const writeText = vi.fn<(text: string) => Promise<void>>()

  afterEach(() => {
    delete (navigator as unknown as { clipboard?: unknown }).clipboard
  })

  function mockClipboard() {
    writeText.mockReset()
    writeText.mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', { value: { writeText }, configurable: true })
  }

  it('shows the code as text beside its label', () => {
    render(<PairingCodeText code={CODE} label="Pairing code" />)
    expect(screen.getByTestId('pairing-code')).toHaveTextContent(CODE)
    expect(screen.getByText('Pairing code')).toBeInTheDocument()
  })

  it('copies the exact code', async () => {
    mockClipboard()
    render(<PairingCodeText code={CODE} label="Pairing code" />)
    fireEvent.click(screen.getByRole('button', { name: /copy/i }))
    await waitFor(() => expect(writeText).toHaveBeenCalledWith(CODE))
    expect(screen.getByRole('status')).toBeInTheDocument()
  })

  it('wipes the clipboard once the window elapses', async () => {
    mockClipboard()
    render(<PairingCodeText code={CODE} label="Pairing code" clearAfterSeconds={1} />)
    fireEvent.click(screen.getByRole('button', { name: /copy/i }))
    await waitFor(() => expect(writeText).toHaveBeenCalledWith(CODE))
    await waitFor(() => expect(writeText).toHaveBeenLastCalledWith(''), { timeout: 3000 })
    await waitFor(() => expect(screen.queryByRole('status')).toBeNull())
  })

  it('wipes at once when the screen goes away before the window ends', async () => {
    mockClipboard()
    const { unmount } = render(<PairingCodeText code={CODE} label="Pairing code" />)
    fireEvent.click(screen.getByRole('button', { name: /copy/i }))
    await waitFor(() => expect(writeText).toHaveBeenCalledWith(CODE))
    unmount()
    expect(writeText).toHaveBeenLastCalledWith('')
  })

  it('leaves the clipboard alone on leaving when nothing was copied', () => {
    mockClipboard()
    const { unmount } = render(<PairingCodeText code={CODE} label="Pairing code" />)
    unmount()
    expect(writeText).not.toHaveBeenCalled()
  })
})
