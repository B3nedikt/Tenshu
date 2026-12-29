import { useTranslation } from 'react-i18next'
import type { Connectivity } from '@tenshu/sdk/syncHealth'
import { SyncHealthNotice } from '@tenshu/app-kit/ui'
import { useEffect, useState } from 'react'
import { subscribeHeld, subscribeSyncHealth } from '../lib/proxy'

// Whether this device can sync — the app-kit's small banner over `sync.health.observe`. Calendar
// has no content plane, so only the states that mean "your edits stay here for now" get a banner;
// nothing for 'online' or the benign 'deferred'.
const NOTICE: Partial<Record<Connectivity, string>> = {
  offline: 'sync.offline',
  needs_attention: 'sync.needsAttention',
  locked: 'sync.locked',
  device_unrecognized: 'sync.deviceUnrecognized',
}

// Calendar is held: another device saved calendar data with a newer version than this page's, so
// saves are refused and what is shown may be behind. A browser's update is a reload of the TAB.
// ⚠ The button only where this page is the tab: framed by the apex, the runtime lives in the
// parent, and reloading this frame would bring the same runtime back with the same banner.
// ⚠ A stream that ends shows nothing: the refusal on a save still says it.
function HeldNotice() {
  const { t } = useTranslation()
  const [held, setHeld] = useState(false)
  useEffect(() => subscribeHeld(setHeld, () => setHeld(false)), [])
  if (!held) return null
  return (
    <div role="status" className="mb-3 rounded-lg border border-danger/30 bg-danger/10 px-4 py-3 text-sm text-danger">
      <p className="font-medium">{t('sync.heldTitle')}</p>
      <p className="mt-1 opacity-90">{t('sync.heldBody')}</p>
      {window.parent === window && (
        <button
          type="button"
          onClick={() => window.location.reload()}
          className="mt-2 rounded-md bg-danger px-3 py-1.5 text-xs font-medium text-on-primary hover:opacity-90"
        >
          {t('sync.reload')}
        </button>
      )}
    </div>
  )
}

export function SyncBanner() {
  return (
    <>
      <HeldNotice />
      <SyncHealthNoticeFor />
    </>
  )
}

function SyncHealthNoticeFor() {
  const { t } = useTranslation()
  return (
    <SyncHealthNotice
      subscribe={subscribeSyncHealth}
      message={(connectivity) => {
        const key = NOTICE[connectivity]
        return key ? t(key) : null
      }}
    />
  )
}
