import type { ReactNode } from 'react'
import { AppErrorBoundary, type CrashCopy } from '@tenshu/app-kit/ui'
import i18n from '../i18n'

// Drive's copy for the shared boundary (`@tenshu/app-kit/ui`). Used twice: per-tab in App (so a
// view crash keeps the shell usable) and as the root catch-all in main. ⚠ Read at render time from
// the i18n instance: the boundary is a class and cannot use hooks.
function copy(): CrashCopy {
  return {
    title: i18n.t('crash.title'),
    body: i18n.t('crash.body'),
    retry: i18n.t('crash.retry'),
    reload: i18n.t('crash.reload'),
  }
}

export function ErrorBoundary({ children }: { children: ReactNode }) {
  return (
    <AppErrorBoundary appName="Drive" copy={copy}>
      {children}
    </AppErrorBoundary>
  )
}
