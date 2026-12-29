// The host side of pairing: this browser shows a code, the new device scans or pastes it, and the
// user approves it here (docs/sync/pairing-flow.md §3). Wraps `Pairing.show()`.
import { useCallback, useEffect, useRef, useState } from 'react'
import { Pairing, type ApprovePairingError, type HostPairingSession, type HostPairingDropCause } from '@tenshu/sdk/onboarding'

export type HostPairingPhase =
  | { readonly kind: 'starting' }
  | { readonly kind: 'failed'; readonly cause: HostPairingDropCause }
  | { readonly kind: 'showing'; readonly pairingUri: string }
  | {
      readonly kind: 'request'
      readonly deviceId: string
      readonly deviceName: string
      readonly sas: string | null
    }
  | { readonly kind: 'paired'; readonly deviceName: string }

/** Dropped polls in a row that are ridden out before the user is told. */
export const MAX_RESUMES = 10
export const RESUME_DELAY_MS = 2000
/** A drop this long after the last one starts a new count. */
const RESUME_WINDOW_MS = 60_000

// ⚠⚠ Cancelling a session ends the runtime's ONE pairing context, so a cancel that lands after the
// next `show()` kills the code just put on screen: it looks fine and no device can ever join with
// it. Every start waits for the previous cancel.
let teardown: Promise<unknown> = Promise.resolve()

export function useHostPairing() {
  const [phase, setPhase] = useState<HostPairingPhase>({ kind: 'starting' })
  const [attempt, setAttempt] = useState(0)
  const session = useRef<HostPairingSession | null>(null)
  const drops = useRef({ count: 0, lastAt: 0 })
  const discardCode = useRef(false)

  useEffect(() => {
    let live = true
    let unsubscribe: (() => void) | null = null
    let resume: ReturnType<typeof setTimeout> | null = null

    // A failed poll ends the SDK's session but not the pairing context, so showing again brings back
    // the SAME code: a phone that has already scanned it still gets through.
    function onDropped(cause: HostPairingDropCause) {
      // The relay answered and does not know this browser, so asking again gets the same answer.
      if (cause === 'unrecognized') {
        setPhase({ kind: 'failed', cause })
        return
      }
      const now = Date.now()
      const recent = now - drops.current.lastAt < RESUME_WINDOW_MS
      drops.current = { count: recent ? drops.current.count + 1 : 1, lastAt: now }
      if (drops.current.count > MAX_RESUMES) {
        setPhase({ kind: 'failed', cause })
        return
      }
      resume = setTimeout(() => setAttempt(a => a + 1), RESUME_DELAY_MS)
    }

    async function start() {
      await teardown
      if (!live) return null
      if (discardCode.current) {
        // ⚠ Cancelling a session whose poll had already dropped ends nothing, and `show()` would
        // bring the rejected code back. Only a live session's cancel retires it.
        const old = await Pairing.show()
        if (!old.ok) return old
        await old.value.cancel()
        discardCode.current = false
        if (!live) return null
      }
      return Pairing.show()
    }
    const started = start()
    started
      .then(result => {
        if (!live || result === null) return
        if (!result.ok) {
          setPhase({ kind: 'failed', cause: result.error.kind })
          return
        }
        session.current = result.value
        unsubscribe = result.value.observe(status => {
          if (!live) return
          switch (status.kind) {
            case 'showing':
            case 'request':
              // ⚠ A resumed session starts over. What the user is comparing must not change under
              // them, and an approval that is through must not turn back into a code.
              setPhase(prev => (prev.kind === 'request' || prev.kind === 'paired' ? prev : status))
              break
            case 'error':
              console.warn('Pairing poll dropped:', status.message)
              onDropped(status.cause ?? 'other')
              break
            // `paired` is set by [approve], the only way to reach it; `cancelled` only by us.
            case 'paired':
            case 'cancelled':
              break
          }
        })
      })
      .catch((e: unknown) => {
        console.warn('Pairing failed to start:', e)
        if (live) setPhase({ kind: 'failed', cause: 'other' })
      })

    return () => {
      live = false
      unsubscribe?.()
      if (resume !== null) clearTimeout(resume)
      teardown = started
        .then(result => (result?.ok === true ? result.value.cancel() : undefined))
        .catch(() => undefined)
    }
  }, [attempt])

  /** Retires this code for good and shows a new one. */
  const restart = useCallback(() => {
    discardCode.current = true
    drops.current = { count: 0, lastAt: 0 }
    setPhase({ kind: 'starting' })
    setAttempt(a => a + 1)
  }, [])

  /** Admits the device on screen. Resolves with the refusal, or null once it is in. */
  const approve = useCallback(
    async (deviceId: string, deviceName: string): Promise<ApprovePairingError | null> => {
      if (session.current === null) return { kind: 'network' }
      const result = await session.current.approve(deviceId)
      if (!result.ok) return result.error
      setPhase({ kind: 'paired', deviceName })
      return null
    },
    [],
  )

  return { phase, restart, approve }
}
