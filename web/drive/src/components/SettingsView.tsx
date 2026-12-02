import { useQuery } from '@tanstack/react-query'
import { useTranslation } from 'react-i18next'
import { privacyPolicyLabel, privacyPolicyUrl } from '@tenshu/web-tokens/legal'
import { APEX, storageStatus } from '../lib/proxy'
import { formatBytes } from '../lib/paths'
import { queryKeys } from '../lib/queryKeys'

// Minimal web Drive settings. Most of the native Settings surface is either
// N-A on web (offline toggle, synced-folders auto-backup — see drive-web-app.md
// §3) or lives in the Tenshu apex control plane (account, devices, recovery),
// so this page is intentionally thin: what the app is, where it's connected,
// and a hand-off to the apex for account management.
export function SettingsView() {
  const { t, i18n } = useTranslation()
  const language = i18n.resolvedLanguage ?? i18n.language
  return (
    <div className="space-y-5">
      <Section title={t('settings.about')}>
        <p className="text-sm text-text-2">{t('settings.aboutBody')}</p>
        {/* The in-app privacy policy (the native apps link it from Settings too), in the UI's
            language: the page and the label alike. */}
        <a
          href={privacyPolicyUrl(language)}
          target="_blank"
          rel="noreferrer"
          className="mt-3 inline-block text-sm font-medium text-text underline-offset-4 hover:underline"
        >
          {privacyPolicyLabel(language)}
        </a>
      </Section>

      <StorageSection />

      <Section title={t('settings.account')}>
        <p className="text-sm text-text-2">{t('settings.accountBody')}</p>
        <a
          href={APEX}
          target="_blank"
          rel="noreferrer"
          className="mt-3 inline-block rounded-lg border border-line px-3 py-1.5 text-sm font-medium text-text hover:bg-surface-3"
        >
          {t('settings.manageAccount')}
        </a>
      </Section>
    </div>
  )
}

// Read-only storage-provision summary (web-storage-status.md). Display only —
// the upload/share gate that reads the same status lands once it's backed by a
// real entitlement. `hasStorage: false` (a device with no storage plan) shows a
// hand-off to the apex; a bound plan shows "used of limit".
function StorageSection() {
  const { t } = useTranslation()
  const { data, isPending, isError } = useQuery({
    queryKey: queryKeys.storageStatus(),
    queryFn: () => storageStatus(),
  })

  return (
    <Section title={t('settings.storage')}>
      {isPending ? (
        <p className="text-sm text-text-2">{t('settings.checking')}</p>
      ) : isError || !data || !data.hasStorage ? (
        <p className="text-sm text-text-2">{t('settings.noPlan')}</p>
      ) : (
        <p className="text-sm text-text">
          {t('settings.usage', { used: formatBytes(data.usedBytes), limit: formatBytes(data.limitBytes) })}
        </p>
      )}
    </Section>
  )
}

function Section({ title, children }: { title: string; children: React.ReactNode }) {
  return (
    <section className="rounded-xl border border-line p-4">
      <h2 className="mb-2 text-xs font-semibold uppercase tracking-wide text-text-3">
        {title}
      </h2>
      {children}
    </section>
  )
}
