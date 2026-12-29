import { useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useTranslation } from 'react-i18next'
import { privacyPolicyLabel, privacyPolicyUrl } from '@tenshu/web-tokens/legal'
import {
  APEX,
  documentConsent,
  documentSearchStatus,
  setDocumentDeviceConsent,
  setDocumentRealmConsent,
  storageStatus,
  type ConsentPair,
  type DocumentSearchFeature,
} from '../lib/proxy'
import { ConfirmDialog } from './Dialog'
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

      <DocumentSearchSection />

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
// real entitlement. `hasStorage: false` or `provisional` (no plan yet) shows a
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
      ) : isError || !data || !data.hasStorage || data.provisional === true ? (
        <p className="text-sm text-text-2">{t('settings.noPlan')}</p>
      ) : (
        <p className="text-sm text-text">
          {t('settings.usage', { used: formatBytes(data.usedBytes), limit: formatBytes(data.limitBytes) })}
        </p>
      )}
    </Section>
  )
}

// "Search inside documents" (drive-content-search.md §27, CS6-D3): the same two switches as every
// device, each with the realm's answer and this browser's own, and scans nested in documents.
// ⚠⚠ Absence is no: an `unset` switch shows off. ⚠⚠ The realm switch off withdraws the realm's
// published text on every device, so it asks first, as Control's does.
function DocumentSearchSection() {
  const { t } = useTranslation()
  const queryClient = useQueryClient()
  const consent = useQuery({ queryKey: queryKeys.documentConsent(), queryFn: () => documentConsent() })
  const status = useQuery({ queryKey: queryKeys.documentStatus(), queryFn: () => documentSearchStatus() })
  const [busy, setBusy] = useState(false)
  const [failed, setFailed] = useState(false)
  const [confirmingOff, setConfirmingOff] = useState<DocumentSearchFeature | null>(null)

  async function write(change: () => Promise<{ ok: boolean }>): Promise<boolean> {
    setBusy(true)
    setFailed(false)
    try {
      const result = await change()
      if (!result.ok) setFailed(true)
      return result.ok
    } catch {
      setFailed(true)
      return false
    } finally {
      setBusy(false)
      void queryClient.invalidateQueries({ queryKey: queryKeys.documentConsent() })
      void queryClient.invalidateQueries({ queryKey: queryKeys.documentStatus() })
      void queryClient.invalidateQueries({ queryKey: ['files-containing'] })
    }
  }

  function setRealm(feature: DocumentSearchFeature, on: boolean) {
    if (on) void write(() => setDocumentRealmConsent(feature, true))
    else setConfirmingOff(feature)
  }

  const data = consent.data
  return (
    <Section title={t('settings.documents')}>
      <p className="text-sm text-text-2">{t('settings.documentsBody')}</p>
      {consent.isPending ? (
        <p className="mt-3 text-sm text-text-2">{t('settings.checking')}</p>
      ) : consent.isError || !data || !data.ok ? (
        <p className="mt-3 text-sm text-text-2">{t('settings.documentsReadFailed')}</p>
      ) : (
        <div className="mt-3 space-y-3">
          <ConsentRows
            pair={data.documents}
            busy={busy}
            realmLabel={t('settings.documentsRealm')}
            realmHint={t('settings.documentsRealmHint')}
            deviceLabel={t('settings.documentsDevice')}
            deviceHint={t('settings.documentsDeviceHint')}
            onRealm={(on) => setRealm('documents', on)}
            onDevice={(on) => void write(() => setDocumentDeviceConsent('documents', on))}
          />
          {/* Scans are nested in documents, as natively: no use reading scans with documents off. */}
          {data.documents.realm === 'on' && (
            <div className="border-l border-line pl-3">
              <p className="text-sm font-medium text-text">{t('settings.scans')}</p>
              <p className="mb-2 text-xs text-text-3">{t('settings.scansHint')}</p>
              <ConsentRows
                pair={data.scans}
                busy={busy}
                realmLabel={t('settings.documentsRealm')}
                deviceLabel={t('settings.documentsDevice')}
                onRealm={(on) => setRealm('scans', on)}
                onDevice={(on) => void write(() => setDocumentDeviceConsent('scans', on))}
              />
            </div>
          )}
          {status.data?.ok && data.documents.device === 'on' && (
            <p className="text-xs text-text-3">
              {status.data.loading
                ? t('settings.documentsLoadingCount', { done: status.data.done, total: status.data.total })
                : t('settings.documentsSearchable', { count: status.data.searchable })}
            </p>
          )}
          {failed && <p className="text-sm text-danger">{t('settings.documentsWriteFailed')}</p>}
        </div>
      )}
      {confirmingOff && (
        <ConfirmDialog
          title={t('settings.documentsOffTitle')}
          message={t('settings.documentsOffBody')}
          confirmLabel={t('settings.documentsOffConfirm')}
          onConfirm={async () =>
            (await write(() => setDocumentRealmConsent(confirmingOff, false))) ? null : t('settings.documentsWriteFailed')
          }
          onClose={() => setConfirmingOff(null)}
        />
      )}
    </Section>
  )
}

function ConsentRows({
  pair,
  busy,
  realmLabel,
  realmHint,
  deviceLabel,
  deviceHint,
  onRealm,
  onDevice,
}: {
  pair: ConsentPair
  busy: boolean
  realmLabel: string
  realmHint?: string
  deviceLabel: string
  deviceHint?: string
  onRealm: (on: boolean) => void
  onDevice: (on: boolean) => void
}) {
  const realmOn = pair.realm === 'on'
  return (
    <div className="space-y-2">
      <SwitchRow label={realmLabel} hint={realmHint} checked={realmOn} disabled={busy} onChange={onRealm} />
      {/* ⚠ This browser's switch means nothing while the realm's is off: shown off and disabled. */}
      <SwitchRow
        label={deviceLabel}
        hint={deviceHint}
        checked={realmOn && pair.device === 'on'}
        disabled={busy || !realmOn}
        onChange={onDevice}
      />
    </div>
  )
}

function SwitchRow({
  label,
  hint,
  checked,
  disabled,
  onChange,
}: {
  label: string
  hint?: string
  checked: boolean
  disabled: boolean
  onChange: (on: boolean) => void
}) {
  return (
    <label className="flex items-start justify-between gap-3">
      <span className="min-w-0">
        <span className="block text-sm text-text">{label}</span>
        {hint && <span className="block text-xs text-text-3">{hint}</span>}
      </span>
      <input
        type="checkbox"
        role="switch"
        checked={checked}
        disabled={disabled}
        onChange={(e) => onChange(e.target.checked)}
        className="mt-1 h-4 w-4 shrink-0"
      />
    </label>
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
