import { useEffect } from 'react'
import { useTranslation } from 'react-i18next'
import { basename } from '../lib/paths'

// What a finished move did: the paths it moved and the folder they went to.
export interface MovedBatch {
  readonly sources: readonly string[]
  readonly destination: string
}

const VISIBLE_MS = 6000

// "Moved to Photos" with Undo after a move: the Compose snackbar's and the iOS banner's twin.
// Dismisses itself; a polite live region so a screen reader hears it without losing focus.
export function MoveToast({
  batch,
  onUndo,
  onDismiss,
}: {
  batch: MovedBatch
  onUndo: () => void
  onDismiss: () => void
}) {
  const { t } = useTranslation()
  useEffect(() => {
    const timer = setTimeout(onDismiss, VISIBLE_MS)
    return () => clearTimeout(timer)
  }, [batch, onDismiss])

  const where = basename(batch.destination)
  const text =
    batch.sources.length === 1
      ? t('move.doneOne', { where })
      : t('move.doneMany', { count: batch.sources.length, where })
  return (
    <div className="fixed inset-x-0 bottom-6 z-50 flex justify-center px-4">
      <div role="status" className="flex items-center gap-4 rounded-lg bg-surface-3 px-4 py-2 text-sm text-text shadow-lg">
        <span>{text}</span>
        <button type="button" onClick={onUndo} className="font-medium text-primary hover:underline">
          {t('move.undo')}
        </button>
        <button type="button" onClick={onDismiss} aria-label={t('common.dismiss')} className="text-text-3 hover:text-text">
          ✕
        </button>
      </div>
    </div>
  )
}
