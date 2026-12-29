// The add-a-device wizard at `/add-device` (docs/proposals/onboarding-low-friction.md §8.4): pick a
// device, install Tenshu Control on it, connect it with a pairing code, compare the digits, done.
//
// It ends every way of getting a plan (free signup, checkout, code) and is the one place this
// browser adds a device from: the Devices page and the overview card open it too.
//
// ⚠⚠ Nothing past the plan check renders without a plan: a device paired into a realm without one
// receives nothing, and Control on it says "Nothing will sync yet".
import { useEffect, useState, type ReactNode } from 'react'
import { Link, Navigate, useLocation, useNavigate, useSearchParams } from 'react-router'
import { Trans, useTranslation } from 'react-i18next'
import type { ApprovePairingError } from '@tenshu/sdk/onboarding'
import { TierCard } from '../control/services/AccountPickerPage'
import { usePublisherAccount } from '../control/services/publisherContext'
import { TIERS } from '../control/services/tiers'
import { detectOsFamily } from '../lib/deviceName'
import { OVERVIEW_PATH } from '../lib/overviewPath'
import { DEVICE_DOWNLOADS, type DeviceDownloads, type DeviceKind } from '../lib/storeLinks'
import {
  Hint,
  LinkButton,
  OnboardingActions,
  OnboardingCard,
  OnboardingProse,
  OnboardingTitle,
  PrimaryButton,
  SecondaryButton,
} from '../onboarding/OnboardingShell'
import { PairingCodeText } from '../onboarding/widgets/PairingCodeText'
import { QrDisplay } from '../onboarding/widgets/QrDisplay'
import { addDevicePath, type AddDeviceOrigin, type AddDeviceStep } from './addDevicePath'
import { useRealmDeviceCount } from './realmDevicesContext'
import { useHostPairing } from './useHostPairing'
import { usePlanReady } from './usePlanReady'

const PHONES: readonly DeviceKind[] = ['android', 'iphone']
const COMPUTERS: readonly DeviceKind[] = ['mac', 'windows', 'linux']

const isPhone = (device: DeviceKind) => PHONES.includes(device)

/** This page is itself open on a phone or tablet, where a QR code on screen is no use. */
function onPhone(): boolean {
  return ['android', 'iphone', 'ipad'].includes(detectOsFamily())
}

/** How long a browser fresh from a plan waits for the device list before it shows the wizard. */
const DEVICE_COUNT_WAIT_MS = 3000

export function AddDevicePage() {
  const [params] = useSearchParams()
  const navigate = useNavigate()
  const { state } = useLocation()
  const from = originOf(params.get('from'))
  const device = deviceOf(params.get('device'))
  const step = stepOf(params.get('step'))
  const plan = usePlanReady(from === 'plan')
  const signedIn = usePublisherAccount() !== null
  const exitPath = from === 'devices' ? '/control/data/devices' : OVERVIEW_PATH

  if (plan.state === 'checking') return <CheckingStep />
  // Signing in comes with a plan, so a signed-in browser without one has not received it yet.
  if (plan.state === 'none')
    return signedIn ? <PlanMissingStep exitPath={exitPath} onRetry={plan.retry} /> : <PlanFirstStep exitPath={exitPath} />

  const downloads = device === null ? null : DEVICE_DOWNLOADS[device]
  if (device === null || downloads === null) {
    return (
      <ChooseStep
        from={from}
        exitPath={exitPath}
        onChoose={next => navigate(addDevicePath({ from, device: next, step: 'install' }))}
      />
    )
  }
  if (step === 'connect') {
    return (
      <ConnectStep
        device={device}
        onBack={() => navigate(addDevicePath({ from, device, step: 'install' }))}
        // Replaces: Back from "done" must not reopen a pairing that is over.
        onPaired={deviceName =>
          navigate(addDevicePath({ from, device, step: 'done' }), { replace: true, state: { deviceName } })
        }
      />
    )
  }
  // The name is in the history entry, not the URL: without it nothing was paired here, and a typed
  // address must not claim otherwise.
  const pairedName = (state as { deviceName?: unknown } | null)?.deviceName
  if (step === 'done' && typeof pairedName === 'string') {
    return (
      <DoneStep
        device={device}
        downloads={downloads}
        deviceName={pairedName}
        exitPath={exitPath}
        onAnother={() => navigate(addDevicePath({ from: from === 'plan' ? null : from }))}
      />
    )
  }
  return (
    <InstallStep
      device={device}
      downloads={downloads}
      onBack={() => navigate(addDevicePath({ from }))}
      onInstalled={() => navigate(addDevicePath({ from, device, step: 'connect' }))}
    />
  )
}

function originOf(value: string | null): AddDeviceOrigin | null {
  return value === 'plan' || value === 'devices' ? value : null
}

function deviceOf(value: string | null): DeviceKind | null {
  return value !== null && Object.hasOwn(DEVICE_DOWNLOADS, value) ? (value as DeviceKind) : null
}

function stepOf(value: string | null): AddDeviceStep {
  return value === 'connect' || value === 'done' ? value : 'install'
}

function CheckingStep() {
  const { t } = useTranslation('onboarding')
  return (
    <OnboardingCard>
      <p role="status" className="text-sm text-text-2">
        {t('addDevice.checking')}
      </p>
    </OnboardingCard>
  )
}

function PlanFirstStep({ exitPath }: { readonly exitPath: string }) {
  const { t } = useTranslation('onboarding')
  return (
    <OnboardingCard>
      <OnboardingTitle>{t('addDevice.planFirst.title')}</OnboardingTitle>
      <OnboardingProse>
        <p>{t('addDevice.planFirst.body')}</p>
      </OnboardingProse>
      <div className="mt-6 space-y-3">
        {TIERS.map(tier => (
          <TierCard key={tier.id} tier={tier} signedIn={false} />
        ))}
      </div>
      <OnboardingActions>
        <QuietLink to="/control/services/redeem">{t('tail.plan.redeem')}</QuietLink>
        <QuietLink to={exitPath}>{t('tail.plan.notNow')}</QuietLink>
      </OnboardingActions>
    </OnboardingCard>
  )
}

function PlanMissingStep({ exitPath, onRetry }: { readonly exitPath: string; readonly onRetry: () => void }) {
  const { t } = useTranslation('onboarding')
  return (
    <OnboardingCard>
      <OnboardingTitle>{t('addDevice.planMissing.title')}</OnboardingTitle>
      <OnboardingProse>
        <p role="alert">{t('addDevice.planMissing.body')}</p>
      </OnboardingProse>
      <OnboardingActions>
        <PrimaryButton onClick={onRetry}>{t('addDevice.planMissing.retry')}</PrimaryButton>
        <QuietLink to="/control/services">{t('addDevice.planMissing.manage')}</QuietLink>
        <QuietLink to={exitPath}>{t('tail.plan.notNow')}</QuietLink>
      </OnboardingActions>
    </OnboardingCard>
  )
}

function ChooseStep({
  from,
  exitPath,
  onChoose,
}: {
  readonly from: AddDeviceOrigin | null
  readonly exitPath: string
  readonly onChoose: (device: DeviceKind) => void
}) {
  const { t } = useTranslation('onboarding')
  const count = useRealmDeviceCount()
  const [waited, setWaited] = useState(false)
  const fromPlan = from === 'plan'
  useEffect(() => {
    if (!fromPlan) return
    const timer = setTimeout(() => setWaited(true), DEVICE_COUNT_WAIT_MS)
    return () => clearTimeout(timer)
  }, [fromPlan])

  // An upgrade, or a sign-in on a realm that already has its devices: nothing to add.
  if (fromPlan && !waited) {
    if (count === null) return <CheckingStep />
    if (count > 1) return <Navigate to="/control/services" replace />
  }

  return (
    <OnboardingCard>
      {fromPlan && (
        <p className="mb-4 inline-flex rounded-pill border border-success/30 bg-success/10 px-3 py-1 text-xs font-medium text-success">
          {t('addDevice.choose.planActive')}
        </p>
      )}
      <OnboardingTitle>{t('addDevice.choose.title')}</OnboardingTitle>
      <OnboardingProse>
        <p>{t('addDevice.choose.body')}</p>
      </OnboardingProse>
      <DeviceGroup label={t('addDevice.choose.phones')} devices={PHONES} onChoose={onChoose} />
      <DeviceGroup label={t('addDevice.choose.computers')} devices={COMPUTERS} onChoose={onChoose} />
      <OnboardingActions>
        <QuietLink to={exitPath}>{t('addDevice.choose.later')}</QuietLink>
      </OnboardingActions>
    </OnboardingCard>
  )
}

function DeviceGroup({
  label,
  devices,
  onChoose,
}: {
  readonly label: string
  readonly devices: readonly DeviceKind[]
  readonly onChoose: (device: DeviceKind) => void
}) {
  const { t } = useTranslation('onboarding')
  return (
    <section className="mt-6">
      <h2 className="text-sm font-medium text-text">{label}</h2>
      <ul className="mt-2 grid gap-2 sm:grid-cols-[repeat(auto-fit,minmax(9rem,1fr))]">
        {devices.map(device => {
          const name = t(`addDevice.device.${device}`)
          return (
            <li key={device}>
              {DEVICE_DOWNLOADS[device] === null ? (
                <div className="flex h-full items-center gap-3 rounded-lg border border-dashed border-line px-4 py-3 text-sm text-text-2">
                  <DeviceIcon device={device} />
                  <span>
                    <span className="block">{name}</span>
                    <span className="block text-xs">{t('addDevice.choose.comingSoon')}</span>
                  </span>
                </div>
              ) : (
                <button
                  type="button"
                  onClick={() => onChoose(device)}
                  className="flex h-full w-full items-center gap-3 rounded-lg border border-line bg-surface px-4 py-3 text-left text-sm font-medium text-text shadow-sm transition-colors hover:bg-surface-2 focus:outline-none focus-visible:ring-2 focus-visible:ring-line-strong"
                >
                  <DeviceIcon device={device} />
                  {name}
                </button>
              )}
            </li>
          )
        })}
      </ul>
    </section>
  )
}

function InstallStep({
  device,
  downloads,
  onBack,
  onInstalled,
}: {
  readonly device: DeviceKind
  readonly downloads: DeviceDownloads
  readonly onBack: () => void
  readonly onInstalled: () => void
}) {
  const { t } = useTranslation('onboarding')
  return (
    <OnboardingCard>
      <StepCount step={1} />
      <OnboardingTitle>{t(`addDevice.install.title.${device}`)}</OnboardingTitle>
      <OnboardingProse>
        <p>{t('addDevice.install.body')}</p>
      </OnboardingProse>
      <GetApp device={device} url={downloads.control} />
      <OnboardingActions>
        <PrimaryButton onClick={onInstalled}>{t('addDevice.install.installed')}</PrimaryButton>
        <LinkButton onClick={onBack}>{t('addDevice.back')}</LinkButton>
      </OnboardingActions>
    </OnboardingCard>
  )
}

/**
 * One app's way onto [device]. A phone scans its store page off this screen: a link alone would open
 * the store on this computer, which cannot install it.
 */
function GetApp({ device, url }: { readonly device: DeviceKind; readonly url: string }) {
  const { t } = useTranslation('onboarding')
  const scan = isPhone(device) && !onPhone()
  return (
    <div className="mt-6 flex flex-wrap items-center gap-5 rounded-lg border border-line bg-surface-2 p-4">
      {scan && <QrDisplay value={url} size={160} alt={t('addDevice.install.qrAlt')} />}
      <div className="min-w-0 flex-1 basis-56 text-sm text-text-2">
        {scan && <p className="text-text">{t('addDevice.install.scan')}</p>}
        <a
          href={url}
          target="_blank"
          rel="noopener noreferrer"
          className={
            scan
              ? 'mt-2 inline-block underline underline-offset-4 hover:text-text'
              : 'inline-flex rounded-md border border-line bg-surface px-4 py-2 font-medium text-text shadow-sm hover:bg-surface-3'
          }
        >
          {t(`addDevice.install.get.${device}`)}
        </a>
        {!isPhone(device) && (
          <p className="mt-3 text-xs">
            {t('addDevice.install.otherComputer')}{' '}
            <span className="select-all break-all font-mono text-text">{url.replace('https://', '')}</span>
          </p>
        )}
      </div>
    </div>
  )
}

function ConnectStep({
  device,
  onBack,
  onPaired,
}: {
  readonly device: DeviceKind
  readonly onBack: () => void
  readonly onPaired: (deviceName: string) => void
}) {
  const { t } = useTranslation('onboarding')
  const { phase, restart, approve } = useHostPairing()
  const [mismatched, setMismatched] = useState(false)

  const pairedName = phase.kind === 'paired' ? phase.deviceName : null
  useEffect(() => {
    if (pairedName !== null) onPaired(pairedName)
    // Only the pairing itself moves on; a re-render with a new callback must not.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [pairedName])

  if (phase.kind === 'request') {
    return (
      <ConfirmStep
        deviceName={phase.deviceName}
        sas={phase.sas}
        onApprove={() => approve(phase.deviceId, phase.deviceName)}
        onReject={() => {
          setMismatched(true)
          restart()
        }}
      />
    )
  }
  if (phase.kind === 'failed') {
    const unrecognized = phase.cause === 'unrecognized'
    return (
      <OnboardingCard>
        <StepCount step={2} />
        <OnboardingTitle>
          {t(unrecognized ? 'addDevice.connect.unrecognizedTitle' : 'addDevice.connect.failedTitle')}
        </OnboardingTitle>
        <OnboardingProse>
          <p role="alert">
            {t(
              unrecognized
                ? 'addDevice.connect.unrecognized'
                : phase.cause === 'network'
                  ? 'addDevice.connect.failedNetwork'
                  : 'addDevice.connect.failedOther',
            )}
          </p>
        </OnboardingProse>
        <OnboardingActions>
          <PrimaryButton onClick={restart}>{t('addDevice.connect.retry')}</PrimaryButton>
          <LinkButton onClick={onBack}>{t('addDevice.back')}</LinkButton>
        </OnboardingActions>
      </OnboardingCard>
    )
  }

  // A phone scans this screen. A computer, or the phone this page is open on, gets the text first.
  const scanFirst = isPhone(device) && !onPhone()
  const steps = scanFirst ? SCAN_STEPS : PASTE_STEPS
  const uri = phase.kind === 'showing' ? phase.pairingUri : null
  const qr = uri === null ? <CodePlaceholder /> : <QrDisplay value={uri} size={200} />
  return (
    <OnboardingCard>
      <StepCount step={2} />
      <OnboardingTitle>{t(`addDevice.connect.title.${scanFirst ? 'scan' : 'paste'}`)}</OnboardingTitle>
      {mismatched && (
        <p role="alert" className="mt-4 rounded-md border border-line bg-surface-2 px-3 py-2 text-sm text-text">
          {t('addDevice.connect.afterMismatch')}
        </p>
      )}
      <div className="mt-6 flex flex-wrap items-start gap-6">
        {scanFirst && qr}
        <ol className="min-w-0 flex-1 basis-56 list-decimal space-y-3 pl-5 text-sm text-text">
          {steps.map(key => (
            <li key={key}>
              <Trans ns="onboarding" i18nKey={`addDevice.connect.step.${key}`} components={{ b: <strong /> }} />
              {key === 'existing' && (
                <span className="mt-1 block text-xs text-text-2">{t('addDevice.connect.notFresh')}</span>
              )}
            </li>
          ))}
        </ol>
      </div>
      <div className="mt-6 rounded-lg border border-line bg-surface-2 p-4">
        {uri === null ? (
          <p className="text-sm text-text-2">{t('addDevice.connect.preparing')}</p>
        ) : (
          <PairingCodeText code={uri} label={t(`addDevice.connect.code.${scanFirst ? 'instead' : 'copy'}`)} />
        )}
      </div>
      {!scanFirst && (
        <div className="mt-6 flex flex-wrap items-center gap-5">
          {qr}
          <p className="min-w-0 flex-1 basis-56 text-sm text-text-2">{t('addDevice.connect.otherScreen')}</p>
        </div>
      )}
      <p role="status" className="mt-6 inline-flex items-center gap-2 text-sm text-text-2">
        <span aria-hidden className="h-2 w-2 animate-pulse rounded-full bg-warning motion-reduce:animate-none" />
        {t('addDevice.connect.waiting')}
      </p>
      <Hint>{t('addDevice.connect.keepOpen')}</Hint>
      <OnboardingActions>
        <LinkButton onClick={onBack}>{t('addDevice.back')}</LinkButton>
      </OnboardingActions>
    </OnboardingCard>
  )
}

// `existing` is the step that decides between joining this realm and starting a second one.
const SCAN_STEPS = ['open', 'existing', 'scan', 'name'] as const
const PASTE_STEPS = ['copy', 'openHere', 'existing', 'paste', 'name', 'return'] as const

function CodePlaceholder() {
  return <div aria-hidden className="h-[200px] w-[200px] animate-pulse rounded-lg bg-surface-3 motion-reduce:animate-none" />
}

function ConfirmStep({
  deviceName,
  sas,
  onApprove,
  onReject,
}: {
  readonly deviceName: string
  readonly sas: string | null
  readonly onApprove: () => Promise<ApprovePairingError | null>
  readonly onReject: () => void
}) {
  const { t } = useTranslation('onboarding')
  const [approving, setApproving] = useState(false)
  const [error, setError] = useState<ApprovePairingError | null>(null)

  async function submit() {
    setApproving(true)
    setError(null)
    const refused = await onApprove().catch((e: unknown): ApprovePairingError => ({ kind: 'other', message: String(e) }))
    // On success the wizard has moved on; only a refusal comes back to this screen.
    if (refused !== null) {
      if (refused.kind === 'other') console.warn('Approving the device failed:', refused.message)
      setError(refused)
      setApproving(false)
    }
  }

  return (
    <OnboardingCard>
      <StepCount step={3} />
      {/* The request arrives on its own, so nothing else tells a screen reader that the screen changed. */}
      <OnboardingTitle focusOnMount>
        {t(sas === null ? 'addDevice.confirm.titleNoCode' : 'addDevice.confirm.title')}
      </OnboardingTitle>
      <OnboardingProse>
        <p>
          {/* ⚠ `t`, not `Trans`: the other device chose this name, and Trans would parse it as markup. */}
          {t('addDevice.confirm.wantsToJoin', { device: deviceName })}
        </p>
      </OnboardingProse>
      {sas === null ? (
        <p className="mt-4 text-sm text-text">{t('addDevice.confirm.noCode')}</p>
      ) : (
        <p className="mt-4 rounded-lg border border-line bg-surface-2 p-4 text-center font-mono text-3xl font-semibold tracking-wider text-text">
          {sas}
        </p>
      )}
      {sas !== null && <Hint>{t('addDevice.confirm.versionHint')}</Hint>}
      {error !== null && (
        <p role="alert" className="mt-4 rounded-md border border-danger/30 bg-danger/10 px-3 py-2 text-sm text-danger">
          {t(`addDevice.confirm.error.${error.kind}`)}
        </p>
      )}
      <OnboardingActions>
        <PrimaryButton onClick={() => void submit()} disabled={approving}>
          {t(approving ? 'addDevice.confirm.adding' : sas === null ? 'addDevice.confirm.add' : 'addDevice.confirm.match')}
        </PrimaryButton>
        <SecondaryButton onClick={onReject} disabled={approving}>
          {t(sas === null ? 'addDevice.confirm.notMine' : 'addDevice.confirm.noMatch')}
        </SecondaryButton>
      </OnboardingActions>
    </OnboardingCard>
  )
}

function DoneStep({
  device,
  downloads,
  deviceName,
  exitPath,
  onAnother,
}: {
  readonly device: DeviceKind
  readonly downloads: DeviceDownloads
  readonly deviceName: string
  readonly exitPath: string
  readonly onAnother: () => void
}) {
  const { t } = useTranslation('onboarding')
  const navigate = useNavigate()
  return (
    <OnboardingCard>
      <OnboardingTitle>{t('addDevice.done.title', { device: deviceName })}</OnboardingTitle>
      <OnboardingProse>
        <p>{t('addDevice.done.body')}</p>
      </OnboardingProse>
      <h2 className="mt-6 text-sm font-medium text-text">{t('addDevice.done.driveTitle')}</h2>
      <p className="mt-1 text-sm text-text-2">{t('addDevice.done.driveBody')}</p>
      <GetApp device={device} url={downloads.drive} />
      <OnboardingActions>
        <PrimaryButton onClick={() => navigate(exitPath, { replace: true })}>{t('addDevice.done.finish')}</PrimaryButton>
        <SecondaryButton onClick={onAnother}>{t('addDevice.done.another')}</SecondaryButton>
      </OnboardingActions>
    </OnboardingCard>
  )
}

function StepCount({ step }: { readonly step: number }) {
  const { t } = useTranslation('onboarding')
  return <p className="mb-2 text-xs text-text-2">{t('addDevice.stepCount', { step, total: 3 })}</p>
}

function QuietLink({ to, children }: { readonly to: string; readonly children: ReactNode }) {
  return (
    <Link to={to} className="text-sm font-medium text-text-2 underline-offset-4 hover:text-text hover:underline">
      {children}
    </Link>
  )
}

function DeviceIcon({ device }: { readonly device: DeviceKind }) {
  return (
    <svg aria-hidden viewBox="0 0 24 24" width={22} height={22} className="shrink-0" fill="none" stroke="currentColor" strokeWidth={1.6} strokeLinecap="round" strokeLinejoin="round">
      {isPhone(device) ? (
        <path d="M8 3h8a1.5 1.5 0 0 1 1.5 1.5v15A1.5 1.5 0 0 1 16 21H8a1.5 1.5 0 0 1-1.5-1.5v-15A1.5 1.5 0 0 1 8 3zM11 18h2" />
      ) : (
        <path d="M5.5 5h13A1.5 1.5 0 0 1 20 6.5V16H4V6.5A1.5 1.5 0 0 1 5.5 5zM2 19h20" />
      )}
    </svg>
  )
}
