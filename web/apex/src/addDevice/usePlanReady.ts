// Whether this realm has a plan to sync through. A device paired into a realm without one receives
// nothing (the relay refuses its writes), so the wizard asks for a plan first.
import { useCallback, useEffect, useState } from 'react'
import { usePublisherAccount, usePublisherClient } from '../control/services/publisherContext'
import { realmHasPlan } from '../control/services/servicesCardState'
import { useStorageStatus } from '../control/services/storageStatusContext'

export interface PlanCheck {
  readonly state: 'checking' | 'ready' | 'none'
  /** Asks again from the start, after a `none`. */
  readonly retry: () => void
}

/**
 * [justActivated]: the caller arrived from getting a plan. The storage reader is a snapshot and can
 * trail the plan by a moment, so a first "no storage" is then asked again before it is believed. The
 * same goes for a signed-in browser, whose plan may still have to be fetched, and for a plain "no
 * storage": right after a reload the runtime has not looked at the plan record yet. Only the new-realm
 * stand-in says for certain that there is no plan.
 */
export function usePlanReady(
  justActivated: boolean,
  { attempts = 5, intervalMs = 1000 }: { readonly attempts?: number; readonly intervalMs?: number } = {},
): PlanCheck {
  const client = usePublisherClient()
  const signedIn = usePublisherAccount() !== null
  const [attempt, setAttempt] = useState(0)
  const [lastAttempt, setLastAttempt] = useState(attempts)
  const { status, answered } = useStorageStatus(attempt)
  // ⚠ Counted from the answer, not the question: a slow read would otherwise use up every attempt
  // and "no plan" would show while the answer is still on its way.
  const settled = answered === attempt
  const funded = realmHasPlan(status)
  const askAgain = settled && !funded && (justActivated || signedIn || status?.provisional !== true) && attempt < lastAttempt

  useEffect(() => {
    if (!askAgain) return
    let cancelled = false
    async function again() {
      if (signedIn) await client.syncPlan().catch(() => undefined)
      await new Promise(resolve => setTimeout(resolve, intervalMs))
      if (!cancelled) setAttempt(a => a + 1)
    }
    void again()
    return () => {
      cancelled = true
    }
  }, [askAgain, attempt, signedIn, client, intervalMs])

  const retry = useCallback(() => setLastAttempt(attempt + attempts), [attempt, attempts])
  return { state: funded ? 'ready' : !settled || askAgain ? 'checking' : 'none', retry }
}
