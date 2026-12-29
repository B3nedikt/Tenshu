// The wizard's links against the table the product pages are built from, so a platform that goes
// live (or leaves) there cannot stay wrong here.
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import { loadLinuxRelease } from '../../support-pages/linuxDownload'
import { platformOffer, type AppPlatform } from '../../support-pages/platforms'
import { DEVICE_DOWNLOADS, type DeviceKind } from './storeLinks'

const STORE_DIR = resolve(dirname(fileURLToPath(import.meta.url)), '../../../../store')

const PLATFORM: Record<DeviceKind, AppPlatform> = {
  android: 'android',
  iphone: 'ios',
  mac: 'macos',
  windows: 'windows',
  linux: 'linux',
}

describe('DEVICE_DOWNLOADS', () => {
  const releases = { linux: loadLinuxRelease(STORE_DIR) }

  it.each(Object.keys(PLATFORM) as DeviceKind[])('%s matches the product pages', device => {
    const offers = (['control', 'drive'] as const).map(app => platformOffer(app, PLATFORM[device], releases))
    const available = offers.every(offer => offer.status === 'available')
    const absolute = offers.map(offer => offer.href && new URL(offer.href, 'https://tenshu.app').href)
    const links = DEVICE_DOWNLOADS[device]
    expect(links === null ? null : [links.control, links.drive]).toEqual(available ? absolute : null)
  })
})
