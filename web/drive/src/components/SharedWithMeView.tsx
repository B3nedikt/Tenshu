import { useRef, useState } from 'react'
import { placementFailureKey } from '../lib/placementRefusal'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useTranslation } from 'react-i18next'
import { Button } from '@tenshu/web-tokens/ui'
import type { ContactItem } from '@tenshu/sdk/contact'
import type { MemberItem, PendingGrantItem } from '@tenshu/sdk/membership'
import type { InboundRealmItem } from '@tenshu/sdk/sharedFiles'
import {
  acceptGrant,
  connectedContacts,
  declineGrant,
  placeSharedFolder,
  pollPendingGrants,
  realmMembers,
  removeSharedFolder,
  sharedFolders,
  sharedWithMe,
} from '../lib/proxy'
import { displayFingerprint } from '../lib/contacts'
import { queryKeys } from '../lib/queryKeys'
import { freeTopLevelName, personalEntryAt, placementPath, ROOT } from '../lib/placements'
import { Dialog } from './Dialog'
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
//
// A joined share enters the user's Files only when they add it (drive-shared-placements.md §4.2):
// after an accept, *Add {name} to your Files?*; later, each row's *Add to Files*, or *Show in Files*
// and *Remove from Files* once it is there.
export function SharedWithMeView({ onOpenFolder }: { onOpenFolder?: (path: string) => void } = {}) {
  const { t } = useTranslation()
  const queryClient = useQueryClient()
  const [scanning, setScanning] = useState(false)
  const [joined, setJoined] = useState<{ grantor: string; realmId: string } | null>(null)
  const [viewing, setViewing] = useState<InboundRealmItem | null>(null)
  // The *Add to your Files?* question after an accept; `name` is null until the share's name syncs in.
  const [offer, setOffer] = useState<{ realmId: string; name: string | null } | null>(null)
  // Shares being added or removed (their row's buttons wait), and those whose *Add* waits for the
  // share's name: a placement's name is fixed when it is made, so nothing is saved before it arrives.
  // ⚠ In memory, as on native: leaving the page in that window forgets the choice.
  const [placing, setPlacing] = useState<ReadonlySet<string>>(new Set())
  const placingNow = useRef(new Set<string>())
  const [addWhenNamed, setAddWhenNamed] = useState<ReadonlySet<string>>(new Set())
  const waitingNow = useRef<ReadonlySet<string>>(new Set())
  function setWaiting(next: ReadonlySet<string>) {
    waitingNow.current = next
    setAddWhenNamed(next)
  }
  const [placementError, setPlacementError] = useState<string | null>(null)
  // ⚠ One placement change at a time, each choosing its name after the one before it landed: two
  // shares both called *Trip*, added together, would otherwise both pick `Trip` and the second be
  // refused.
  const queue = useRef<Promise<unknown>>(Promise.resolve())
  function serialised<T>(job: () => Promise<T>): Promise<T> {
    const run = queue.current.then(job, job)
    queue.current = run.catch(() => undefined)
    return run
  }

  const contactsQuery = useQuery({
    queryKey: queryKeys.contacts(),
    queryFn: () => connectedContacts(),
  })
  // The realms this member belongs to — the browsable "Shared folders" (MB-3).
  const realmsQuery = useQuery({
    queryKey: queryKeys.sharedRealms(),
    queryFn: async () => {
      const rows = await sharedWithMe()
      addThoseNowNamed(rows)
      return rows
    },
    // While an *Add* waits for a share's name, look again until it has synced in.
    refetchInterval: addWhenNamed.size > 0 ? NAME_RECHECK_MS : false,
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

  function setBusy(realmId: string, busy: boolean) {
    if (busy) placingNow.current.add(realmId)
    else placingNow.current.delete(realmId)
    setPlacing(new Set(placingNow.current))
  }

  function placementsChanged() {
    queryClient.invalidateQueries({ queryKey: queryKeys.sharedRealms() })
    queryClient.invalidateQueries({ queryKey: queryKeys.memberPlacements() })
  }

  // *Add to Files*: at the top level under the share's own name, numbered when that name is taken
  // there (§8 Q1). Before the name has synced in, the share is added as soon as it does.
  function addToFiles(realmId: string, knownName: string | null) {
    setOffer(null)
    setPlacementError(null)
    if (placingNow.current.has(realmId)) return
    const name = realms.find((r) => r.sharedRealmId === realmId)?.name ?? knownName
    if (!name) {
      setWaiting(new Set(waitingNow.current).add(realmId))
      return
    }
    void place(realmId, name)
  }

  async function place(realmId: string, name: string) {
    if (placingNow.current.has(realmId)) return
    setBusy(realmId, true)
    try {
      let failure = 'placements.failed'
      const ok = await serialised(async () => {
        // A fresh read: another device, or an earlier tap, may have placed it or taken the name.
        const listed = await queryClient.fetchQuery({ queryKey: queryKeys.sharedRealms(), queryFn: () => sharedWithMe() })
        const row = listed.find((r) => r.sharedRealmId === realmId)
        if (row?.placement) return true
        // ⚠ Unreadable placements: the share may already be there, and a name cannot be checked.
        if (row && !row.placementKnown) return false
        const taken = new Set(
          listed.flatMap((r) => (r.placement ? [placementPath(r.placement.parentPath, r.placement.name)] : [])),
        )
        // The folders this account shares out are personal folders the entry check sees anyway;
        // their placements are added as native does, and an unreadable list costs nothing here.
        const owned = await sharedFolders().catch(() => [])
        owned.forEach((f) => taken.add(placementPath(f.parentPath, f.name)))
        const free = await freeTopLevelName(name, taken)
        if (free === null) return false
        const result = await placeSharedFolder(realmId, ROOT, free)
        if (!result.ok) failure = placementFailureKey(result)
        return result.ok
      })
      if (!ok) setPlacementError(t(failure))
    } catch {
      setPlacementError(t('placements.failed'))
    } finally {
      setBusy(realmId, false)
      placementsChanged()
    }
  }

  // *Remove from Files*: the folder leaves the user's Files on every device; the share stays here.
  async function removeFromFiles(realmId: string) {
    if (placingNow.current.has(realmId)) return
    setPlacementError(null)
    setBusy(realmId, true)
    try {
      const result = await serialised(() => removeSharedFolder(realmId))
      if (!result.ok) setPlacementError(t(placementFailureKey(result)))
    } catch {
      setPlacementError(t('placements.failed'))
    } finally {
      setBusy(realmId, false)
      placementsChanged()
    }
  }

  // *Show in Files*: the folder the placement sits in. One whose folder is gone is drawn at the top
  // level (§4.8), so that is where it is shown.
  async function showInFiles(realm: InboundRealmItem) {
    const parent = realm.placement?.parentPath ?? ROOT
    if (parent === ROOT || parent === '') return onOpenFolder?.(ROOT)
    const there = await personalEntryAt(parent)
    onOpenFolder?.(there === false ? ROOT : parent)
  }

  // A share whose *Add* waited for its name: add it once the name is in, on the read that brings it.
  // One that ended or was left meanwhile is no longer listed, and nothing is added.
  function addThoseNowNamed(rows: readonly InboundRealmItem[]) {
    const waiting = waitingNow.current
    if (waiting.size === 0) return
    const listed = new Set(rows.map((r) => r.sharedRealmId))
    const ready = rows.filter((r) => waiting.has(r.sharedRealmId) && r.name)
    const next = new Set([...waiting].filter((id) => listed.has(id)))
    ready.forEach((r) => next.delete(r.sharedRealmId))
    if (next.size !== waiting.size) setWaiting(next)
    ready.forEach((r) => {
      if (!r.placement && r.name) void place(r.sharedRealmId, r.name)
    })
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
    if (!realmId) return
    setJoined({ grantor: petname(grant.grantorFingerprint), realmId })
    // Ask whether it goes in Files. A share already there (added on another device) is not asked about.
    const row = realms.find((r) => r.sharedRealmId === realmId)
    if (!row?.placement) setOffer({ realmId, name: row?.name ?? null })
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
        {placementError && (
          <p role="alert" className="mb-2 flex items-center justify-between rounded-lg bg-danger/10 px-4 py-2 text-sm text-danger">
            {placementError}
            <button type="button" onClick={() => setPlacementError(null)} aria-label={t('common.dismiss')} className="ml-4">
              ✕
            </button>
          </p>
        )}
        <div className="overflow-hidden rounded-xl border border-line">
          {realmsQuery.isPending ? (
            <Message>{t('common.loading')}</Message>
          ) : realmsQuery.isError ? (
            <Message tone="error">{String(realmsQuery.error)}</Message>
          ) : realms.length === 0 ? (
            <Message>{t('withMe.empty')}</Message>
          ) : (
            <ul className="divide-y divide-line">
              {realms.map((realm) => {
                const busy = placing.has(realm.sharedRealmId) || addWhenNamed.has(realm.sharedRealmId)
                return (
                  <li key={realm.sharedRealmId} className="flex items-center gap-2 pr-3 hover:bg-surface-3">
                    <button
                      type="button"
                      onClick={() => setViewing(realm)}
                      className="flex min-w-0 flex-1 items-center gap-3 px-4 py-3 text-left"
                    >
                      <span aria-hidden className="text-text-3">
                        📁
                      </span>
                      <span className="min-w-0 flex-1 truncate text-sm text-text">
                        {realmLabel(realm)}
                      </span>
                      <span className="shrink-0 text-xs text-text-3">{t('common.open')}</span>
                    </button>
                    {/* Unreadable placements offer neither: *Add* for a share already added would
                        place it twice. */}
                    {busy && !realm.placement ? (
                      <span className="shrink-0 text-xs text-text-3">{t('placements.adding')}</span>
                    ) : realm.placement ? (
                      <>
                        <RowAction disabled={busy} onClick={() => void showInFiles(realm)}>
                          {t('placements.show')}
                        </RowAction>
                        <RowAction disabled={busy} onClick={() => void removeFromFiles(realm.sharedRealmId)}>
                          {t('placements.remove')}
                        </RowAction>
                      </>
                    ) : realm.placementKnown ? (
                      <RowAction onClick={() => addToFiles(realm.sharedRealmId, realm.name)}>
                        {t('placements.add')}
                      </RowAction>
                    ) : null}
                  </li>
                )
              })}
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

      {offer && (
        <AddToFilesOffer
          name={offer.name ?? realms.find((r) => r.sharedRealmId === offer.realmId)?.name ?? null}
          onAdd={() => addToFiles(offer.realmId, offer.name)}
          onClose={() => setOffer(null)}
        />
      )}
    </div>
  )
}

// While an *Add* waits for a share's name to sync in, how often the list is read again.
const NAME_RECHECK_MS = 3_000

// After an accept: *Add {name} to your Files?* (drive-shared-placements.md §4.2). *Not now* keeps
// *Add to Files* on the share's row.
function AddToFilesOffer({
  name,
  onAdd,
  onClose,
}: {
  name: string | null
  onAdd: () => void
  onClose: () => void
}) {
  const { t } = useTranslation()
  return (
    <Dialog
      title={name ? t('placements.offerTitle', { name }) : t('placements.offerTitleUnnamed')}
      onClose={onClose}
    >
      <div className="space-y-4">
        <p className="text-sm text-text-2">{t('placements.offerBody')}</p>
        <div className="flex justify-end gap-2">
          <Button variant="ghost" onClick={onClose}>
            {t('placements.notNow')}
          </Button>
          <Button onClick={onAdd}>{t('placements.offerAdd')}</Button>
        </div>
      </div>
    </Dialog>
  )
}

function RowAction({
  onClick,
  disabled = false,
  children,
}: {
  onClick: () => void
  disabled?: boolean
  children: React.ReactNode
}) {
  return (
    <button
      type="button"
      disabled={disabled}
      onClick={onClick}
      className="shrink-0 rounded-lg px-2.5 py-1 text-sm font-medium text-primary hover:bg-primary/10 disabled:opacity-50"
    >
      {children}
    </button>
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
