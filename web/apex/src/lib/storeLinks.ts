// Where to install the native apps the add-a-device wizard hands out: Control, which holds the
// realm, and Drive, which shows the files.
//
// ⚠ Plain constants, because `support-pages/platforms.ts` (the table behind the product pages) reads
// release files at build time. `storeLinks.test.ts` holds the two together, so a platform that goes
// live there fails the test until it is listed here. A null link renders as "coming soon".
export type DeviceKind = 'android' | 'iphone' | 'mac' | 'windows' | 'linux'

export interface DeviceDownloads {
  readonly control: string
  readonly drive: string
}

export const DEVICE_DOWNLOADS: Record<DeviceKind, DeviceDownloads | null> = {
  android: {
    control: 'https://play.google.com/store/apps/details?id=app.tenshu.control.android',
    drive: 'https://play.google.com/store/apps/details?id=app.tenshu.drive.android',
  },
  iphone: null,
  // The language-neutral download pages; Caddy redirects to the visitor's language.
  mac: {
    control: 'https://tenshu.app/apps/control/download/macos',
    drive: 'https://tenshu.app/apps/drive/download/macos',
  },
  windows: {
    control: 'https://apps.microsoft.com/detail/9N7HTCGVX8PV',
    drive: 'https://apps.microsoft.com/detail/9NMC0PNRG2HH',
  },
  linux: {
    control: 'https://tenshu.app/apps/control/download/linux',
    drive: 'https://tenshu.app/apps/drive/download/linux',
  },
}
