import { useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useTranslation } from 'react-i18next'
import type { ContactItem } from '@tenshu/sdk/contact'
import type { MemberItem, PendingGrantItem } from '@tenshu/sdk/membership'
import type { InboundRealmItem } from '@tenshu/sdk/sharedFiles'
import {
  acceptGrant,
  connectedContacts,
  declineGrant,
  pollPendingGrants,
  realmMembers,
  sharedWithMe,
} from '../lib/proxy'
import { displayFingerprint } from '../lib/contacts'
import { queryKeys } from '../lib/queryKeys'
import { SharedFolderBrowser } from './SharedFolderBrowser'
import { ScanInviteFlow } from './ScanInviteFlow'

// The MB-2 *inbound* surface (drive-web-mode-b-sharing.md §7, membership-driven).
// Sweeps grantable contacts' addresses for waiting grants (`pollPendingGrants`)
// and renders accept/decline cards. Accepting joins the realm and shows its
// member roster as confirmation — the file browser for the shared folder is
// MB-3 (mount stays optional/deferred per §7). The grantor's petname is
// resolved from the connected-contacts list by fingerprint.
//
// *Scan invite* lives here: scanning someone's invite QR is how a share reaches you when you meet in
// person (a link opened on the apex redeems on its own). The inviter's side lives on each folder's
// Share screen (`ManageAccessView`); contacts themselves belong to the Contacts app.
export function SharedWithMeView() {
  const { t } = useTranslation()
  const queryClient = useQueryClient()
  const [scanning, setScanning] = useState(false)
  const [joined, setJoined] = useState<{ grantor: string; realmId: string } | null>(null)
  const [viewing, setViewing] = useState<InboundRealmItem | null>(null)

  const contactsQuery = useQuery({
    queryKey: queryKeys.contacts(),
    queryFn: () => connectedContacts(),
  })
  // The realms this member belongs to — the browsable "Shared folders" (MB-3).
  const realmsQuery = useQuery({
    queryKey: queryKeys.sharedRealms(),
    queryFn: () => sharedWithMe(),
  })
  // Manual poll — pending-grant discovery is an explicit relay sweep, not a
  // cheap snapshot, so it runs on mount + on demand rather than on an interval.
  const pendingQuery = useQuery({
    queryKey: queryKeys.pendingGrants(),
    queryFn: () => pollPendingGrants(),
  })

  const contacts = contactsQuery.data ?? []
  const pending = pendingQuery.data ?? []
  const realms = realmsQuery.data ?? []

  function petname(fingerprint: string): string {
    const match = contacts.find((c: ContactItem) => c.fingerprint === fingerprint)
    return match?.displayName || t('withMe.aContact')
  }

  function realmLabel(realm: InboundRealmItem): string {
    return realm.name || t('withMe.sharedFolder')
  }

  // Browsing a realm takes over the whole tab.
  if (viewing) {
    return (
      <SharedFolderBrowser
        realmId={viewing.sharedRealmId}
        realmName={realmLabel(viewing)}
        onBack={() => setViewing(null)}
      />
    )
  }

  async function onAccept(grant: PendingGrantItem) {
    const realmId = await acceptGrant(grant.grantorFingerprint)
    queryClient.invalidateQueries({ queryKey: queryKeys.pendingGrants() })
    queryClient.invalidateQueries({ queryKey: queryKeys.sharedRealms() })
    if (realmId) setJoined({ grantor: petname(grant.grantorFingerprint), realmId })
  }

  async function onDecline(grant: PendingGrantItem) {
    await declineGrant(grant.grantorFingerprint)
    queryClient.invalidateQueries({ queryKey: queryKeys.pendingGrants() })
  }

  return (
    <div className="space-y-6">
      <div className="flex items-center justify-between">
        <p className="text-sm text-text-2">{t('withMe.intro')}</p>
        <div className="flex items-center gap-2">
          <button
            type="button"
            onClick={() => setScanning(true)}
            className="rounded-lg border border-line px-3 py-1.5 text-sm font-medium text-text hover:bg-surface-3"
          >
            {t('withMe.scan')}
          </button>
          <button
            type="button"
            onClick={() => queryClient.invalidateQueries({ queryKey: queryKeys.pendingGrants() })}
            disabled={pendingQuery.isFetching}
            className="rounded-lg border border-line px-3 py-1.5 text-sm font-medium text-text hover:bg-surface-3 disabled:opacity-50"
          >
            {pendingQuery.isFetching ? t('withMe.checking') : t('withMe.check')}
          </button>
        </div>
      </div>

      {scanning && (
        <ScanInviteFlow
          onClose={() => setScanning(false)}
          onDone={() => {
            setScanning(false)
            queryClient.invalidateQueries({ queryKey: queryKeys.contacts() })
            queryClient.invalidateQueries({ queryKey: queryKeys.pendingGrants() })
          }}
        />
      )}

      {pending.length > 0 && (
        <section>
          <h2 className="mb-2 text-xs font-semibold uppercase tracking-wide text-text-3">
            {t('withMe.pending')}
          </h2>
          <div className="overflow-hidden rounded-xl border border-line">
            <ul className="divide-y divide-line">
              {pending.map((grant) => (
                <PendingGrantRow
                  key={grant.grantorFingerprint}
                  grant={grant}
                  grantor={petname(grant.grantorFingerprint)}
                  onAccept={() => onAccept(grant)}
                  onDecline={() => onDecline(grant)}
                />
              ))}
            </ul>
          </div>
        </section>
      )}

      <section>
        <h2 className="mb-2 text-xs font-semibold uppercase tracking-wide text-text-3">
          {t('withMe.heading')}
        </h2>
        <div className="overflow-hidden rounded-xl border border-line">
          {realmsQuery.isPending ? (
            <Message>{t('common.loading')}</Message>
          ) : realmsQuery.isError ? (
            <Message tone="error">{String(realmsQuery.error)}</Message>
          ) : realms.length === 0 ? (
            <Message>{t('withMe.empty')}</Message>
          ) : (
            <ul className="divide-y divide-line">
              {realms.map((realm) => (
                <li key={realm.sharedRealmId}>
                  <button
                    type="button"
                    onClick={() => setViewing(realm)}
                    className="flex w-full items-center gap-3 px-4 py-3 text-left hover:bg-surface-3"
                  >
                    <span aria-hidden className="text-text-3">
                      📁
                    </span>
                    <span className="min-w-0 flex-1 truncate text-sm text-text">
                      {realmLabel(realm)}
                    </span>
                    <span className="shrink-0 text-xs text-text-3">{t('common.open')}</span>
                  </button>
                </li>
              ))}
            </ul>
          )}
        </div>
      </section>

      {joined && (
        <JoinedRealm
          grantor={joined.grantor}
          realmId={joined.realmId}
          onClose={() => setJoined(null)}
        />
      )}
    </div>
  )
}

function PendingGrantRow({
  grant,
  grantor,
  onAccept,
  onDecline,
}: {
  grant: PendingGrantItem
  grantor: string
  onAccept: () => Promise<void>
  onDecline: () => Promise<void>
}) {
  const { t } = useTranslation()
  const [busy, setBusy] = useState<'accept' | 'decline' | null>(null)

  async function run(which: 'accept' | 'decline', fn: () => Promise<void>) {
    setBusy(which)
    try {
      await fn()
    } finally {
      setBusy(null)
    }
  }

  return (
    <li className="flex items-center gap-3 px-4 py-3">
      <div className="min-w-0 flex-1">
        <p className="truncate text-sm text-text">
          {t('withMe.sharedWithYou', { name: grantor })}
        </p>
        <p className="truncate font-mono text-xs text-text-3">
          {displayFingerprint(grant.grantorFingerprint)}
        </p>
      </div>
      <button
        type="button"
        disabled={busy !== null}
        onClick={() => run('decline', onDecline)}
        className="shrink-0 rounded-lg px-2.5 py-1 text-sm font-medium text-danger hover:bg-danger/10 disabled:opacity-50"
      >
        {busy === 'decline' ? t('common.declining') : t('common.decline')}
      </button>
      <button
        type="button"
        disabled={busy !== null}
        onClick={() => run('accept', onAccept)}
        className="shrink-0 rounded-lg bg-primary px-2.5 py-1 text-sm font-medium text-on-primary hover:bg-primary/90 disabled:opacity-50"
      >
        {busy === 'accept' ? t('withMe.joining') : t('withMe.accept')}
      </button>
    </li>
  )
}

// After accepting, confirm the join by showing the realm's member roster. The
// MB-3 file browser has shipped — the realm is browsable from the list above
// via [SharedFolderBrowser]; this panel is the immediate post-accept receipt.
function JoinedRealm({
  grantor,
  realmId,
  onClose,
}: {
  grantor: string
  realmId: string
  onClose: () => void
}) {
  const { t } = useTranslation()
  const { data, isPending } = useQuery({
    queryKey: queryKeys.realmMembers(realmId),
    queryFn: () => realmMembers(realmId),
  })
  const members = data ?? []

  return (
    <section className="rounded-xl border border-success/30 bg-success/10 p-4">
      <div className="flex items-start justify-between">
        <p className="text-sm text-success">
          {t('withMe.joined', { name: grantor })}
        </p>
        <button
          type="button"
          onClick={onClose}
          className="shrink-0 rounded-lg px-2 py-1 text-sm font-medium text-success hover:bg-success/10"
        >
          {t('common.dismiss')}
        </button>
      </div>
      <div className="mt-3">
        <h3 className="text-xs font-semibold uppercase tracking-wide text-success">{t('withMe.members')}</h3>
        {isPending ? (
          <p className="mt-1 text-sm text-success">{t('common.loading')}</p>
        ) : members.length === 0 ? (
          <p className="mt-1 text-sm text-success">{t('withMe.justYou')}</p>
        ) : (
          <ul className="mt-1 space-y-0.5">
            {members.map((m: MemberItem) => (
              <li key={m.memberId} className="text-sm text-success">
                {m.displayName || t('common.unnamed')}
                {m.role === 'owner' && <span className="text-success"> · {t('common.owner')}</span>}
              </li>
            ))}
          </ul>
        )}
      </div>
    </section>
  )
}

function Message({
  children,
  tone = 'muted',
}: {
  children: React.ReactNode
  tone?: 'muted' | 'error'
}) {
  return (
    <p
      className={`px-4 py-8 text-center text-sm ${
        tone === 'error' ? 'text-danger' : 'text-text-3'
      }`}
    >
      {children}
    </p>
  )
}
