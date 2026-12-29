// How many devices the realm has, for the wizard and the overview's "add your phone" card.
//
// ⚠ No `@tenshu/sdk` value imports here: the runtime root injects `realRealmDevices.ts`, tests a fake
// (the `overview/shownAppsContext.ts` pattern).
import { createContext, useContext, useEffect, useState } from 'react'

/** Reports the number of devices now and on every change. Returns the unsubscribe. */
export type RealmDeviceCountSource = (onCount: (count: number) => void) => () => void

export const RealmDeviceCountContext = createContext<RealmDeviceCountSource | null>(null)

/** `null` until the list has been read: callers must not take that for "no other device". */
export function useRealmDeviceCount(): number | null {
  const source = useContext(RealmDeviceCountContext)
  const [count, setCount] = useState<number | null>(null)
  useEffect(() => (source === null ? undefined : source(setCount)), [source])
  return count
}
