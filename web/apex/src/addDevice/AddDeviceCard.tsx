// The overview's nudge to connect a second device, under "Needs action" until one has joined.
//
// ⚠ Only once this browser is KNOWN to be alone in a realm with a plan. Without a plan the
// TryModeBanner is the next step instead, and an unread list says nothing at all.
import { Link } from 'react-router'
import { useTranslation } from 'react-i18next'
import { realmHasPlan } from '../control/services/servicesCardState'
import { useStorageStatus } from '../control/services/storageStatusContext'
import { ADD_DEVICE_PATH } from './addDevicePath'
import { useRealmDeviceCount } from './realmDevicesContext'

export function AddDeviceCard() {
  const { t } = useTranslation('onboarding')
  const count = useRealmDeviceCount()
  const { status } = useStorageStatus()
  if (count !== 1 || !realmHasPlan(status)) return null
  return (
    <div className="flex flex-wrap items-center gap-x-4 gap-y-3 rounded-[18px] border border-glass-line bg-glass p-4 shadow-glass">
      <span aria-hidden className="grid h-10 w-10 shrink-0 place-items-center rounded-[12px] bg-well text-text">
        <svg viewBox="0 0 24 24" width={22} height={22} fill="none" stroke="currentColor" strokeWidth={1.8} strokeLinecap="round" strokeLinejoin="round">
          <path d="M8 3h8a1.5 1.5 0 0 1 1.5 1.5v15A1.5 1.5 0 0 1 16 21H8a1.5 1.5 0 0 1-1.5-1.5v-15A1.5 1.5 0 0 1 8 3zM12 9v6M9 12h6" />
        </svg>
      </span>
      <div className="min-w-0 flex-1 basis-56">
        <p className="text-sm font-semibold text-text">{t('addDevice.card.title')}</p>
        <p className="mt-0.5 text-sm text-text-2">{t('addDevice.card.body')}</p>
      </div>
      <Link
        to={ADD_DEVICE_PATH}
        className="ml-14 shrink-0 rounded-pill bg-primary px-4 py-1.5 text-sm font-semibold text-on-primary hover:opacity-90 focus:outline-none focus-visible:ring-2 focus-visible:ring-line-strong sm:ml-0"
      >
        {t('addDevice.card.cta')}
      </Link>
    </div>
  )
}
