// Drive's dialogs over the shared web component layer (@tenshu/web-tokens/ui, Radix: focus-trap,
// Escape, scroll-lock, aria). The shared `PromptDialog` / `ConfirmDialog` carry inline English
// ("Cancel", "Working…"), so Drive wraps the shared `Dialog` + `Button` + `Field` with localised
// versions (Contacts' and Maps' pattern) rather than editing the shared layer.
import { useState, type FormEvent, type ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { Button, Dialog, Field } from '@tenshu/web-tokens/ui'

export { Dialog }

// A single-text-input dialog (New folder, Rename). `onSubmit` performs the action and resolves
// `null` on success (the dialog closes) or an error message (shown, dialog stays open).
export function PromptDialog({
  title,
  label,
  initialValue = '',
  submitLabel,
  onSubmit,
  onClose,
}: {
  title: string
  label: string
  initialValue?: string
  submitLabel: string
  onSubmit: (value: string) => Promise<string | null>
  onClose: () => void
}) {
  const { t } = useTranslation()
  const [value, setValue] = useState(initialValue)
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  async function submit(event: FormEvent) {
    event.preventDefault()
    const trimmed = value.trim()
    if (!trimmed) return
    setBusy(true)
    setError(null)
    const err = await onSubmit(trimmed)
    if (err) {
      setError(err)
      setBusy(false)
    } else {
      onClose()
    }
  }

  return (
    <Dialog title={title} onClose={onClose}>
      <form onSubmit={submit} className="space-y-4">
        <Field autoFocus label={label} value={value} error={error} onChange={(e) => setValue(e.target.value)} />
        <div className="flex justify-end gap-2">
          <Button variant="ghost" onClick={onClose}>
            {t('common.cancel')}
          </Button>
          <Button type="submit" disabled={busy || !value.trim()}>
            {busy ? t('common.working') : submitLabel}
          </Button>
        </div>
      </form>
    </Dialog>
  )
}

// A confirm/cancel dialog (Delete). `onConfirm` resolves `null` on success or an error message.
export function ConfirmDialog({
  title,
  message,
  confirmLabel,
  onConfirm,
  onClose,
}: {
  title: string
  message: ReactNode
  confirmLabel: string
  onConfirm: () => Promise<string | null>
  onClose: () => void
}) {
  const { t } = useTranslation()
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  async function confirm() {
    setBusy(true)
    setError(null)
    const err = await onConfirm()
    if (err) {
      setError(err)
      setBusy(false)
    } else {
      onClose()
    }
  }

  return (
    <Dialog title={title} onClose={onClose}>
      <div className="space-y-4">
        <div className="text-sm text-text-2">{message}</div>
        {error && <p className="text-sm text-danger">{error}</p>}
        <div className="flex justify-end gap-2">
          <Button variant="ghost" onClick={onClose}>
            {t('common.cancel')}
          </Button>
          <Button variant="danger" disabled={busy} onClick={confirm}>
            {busy ? t('common.working') : confirmLabel}
          </Button>
        </div>
      </div>
    </Dialog>
  )
}
