// The pairing code as text beside its QR, with a Copy button: the path for a
// device that cannot scan this screen, above all one on the same computer
// (a browser beside desktop Control). It is the same secret as the QR, so a
// copy is wiped after `clearAfterSeconds`, or at once when the screen goes
// away first (threat model T-C-06, T-P-19).
import { useEffect, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'

export const PAIRING_CODE_CLIPBOARD_SECONDS = 60

export function PairingCodeText({
  code,
  label,
  clearAfterSeconds = PAIRING_CODE_CLIPBOARD_SECONDS,
}: {
  readonly code: string
  readonly label: string
  readonly clearAfterSeconds?: number
}) {
  const { t } = useTranslation('onboarding')
  const [copied, setCopied] = useState(false)
  const wipe = useRef<ReturnType<typeof setTimeout> | null>(null)

  // Leaving the screen (paired, cancelled, expired) ends the code's use, so a
  // pending wipe runs now rather than being dropped with the component.
  useEffect(() => {
    const pending = wipe
    return () => {
      if (pending.current === null) return
      clearTimeout(pending.current)
      pending.current = null
      void navigator.clipboard?.writeText('').catch(() => {})
    }
  }, [])

  async function onCopy() {
    try {
      await navigator.clipboard.writeText(code)
    } catch {
      setCopied(false)
      return
    }
    setCopied(true)
    if (wipe.current !== null) clearTimeout(wipe.current)
    wipe.current = setTimeout(() => {
      wipe.current = null
      setCopied(false)
      void navigator.clipboard?.writeText('').catch(() => {})
    }, clearAfterSeconds * 1000)
  }

  return (
    <div className="w-full">
      <div className="flex items-center justify-between gap-3">
        <p className="text-[11px] uppercase tracking-wide text-text-2">{label}</p>
        <button
          type="button"
          onClick={() => void onCopy()}
          className="rounded-md border border-line bg-surface px-3 py-1 text-xs font-medium text-text-2 shadow-sm hover:bg-surface-3"
        >
          {copied ? t('pairingCode.copied') : t('pairingCode.copy')}
        </button>
      </div>
      <p
        className="mt-1 select-all break-all font-mono text-xs text-text"
        data-testid="pairing-code"
      >
        {code}
      </p>
      {copied && (
        <p role="status" aria-live="polite" className="mt-1 text-xs text-text-2">
          {t('pairingCode.clearingNotice', { seconds: clearAfterSeconds })}
        </p>
      )}
    </div>
  )
}
