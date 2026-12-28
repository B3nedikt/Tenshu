// The add-a-device wizard's address (docs/proposals/onboarding-low-friction.md §8.4).
//
// The step lives in the URL, so a reload, the browser's Back button and the trip through /lock all
// return to the same screen.
import type { DeviceKind } from '../lib/storeLinks'

export const ADD_DEVICE_PATH = '/add-device'

/** Who opened the wizard: decides where leaving it goes, and whether a full realm skips it. */
export type AddDeviceOrigin = 'plan' | 'devices'

export type AddDeviceStep = 'install' | 'connect' | 'done'

export function addDevicePath({
  from = null,
  device,
  step,
}: {
  readonly from?: AddDeviceOrigin | null
  readonly device?: DeviceKind
  readonly step?: AddDeviceStep
} = {}): string {
  const params = new URLSearchParams()
  if (from !== null) params.set('from', from)
  if (device !== undefined) params.set('device', device)
  if (step !== undefined) params.set('step', step)
  const query = params.toString()
  return query === '' ? ADD_DEVICE_PATH : `${ADD_DEVICE_PATH}?${query}`
}

/** Where every way of getting a plan ends. With other devices already there, it goes on to Services. */
export const AFTER_PLAN_PATH = addDevicePath({ from: 'plan' })
