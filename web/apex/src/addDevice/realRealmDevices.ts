// The production device count. ⚠ Imports the Kotlin bundle, so only the runtime root imports this
// (`realmDevicesContext.ts`).
import { Devices } from '@tenshu/sdk/identity'
import type { RealmDeviceCountSource } from './realmDevicesContext'

export const realRealmDeviceCount: RealmDeviceCountSource = onCount =>
  Devices.observe(devices => onCount(devices.length))
