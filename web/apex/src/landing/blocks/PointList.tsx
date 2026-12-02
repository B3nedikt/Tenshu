// The landing's "key points" list: each point is a title and a one-line summary a skimming
// reader gets without opening anything, and folds out to the full text for the reader who wants
// it (the realm section, the developer section).
//
// Native <details>/<summary>, like Block9Signup's FAQ: it works without JavaScript, search engines
// index the folded text, and keyboard and screen-reader users get the disclosure for free. Every
// point starts closed.
import type { ReactNode } from 'react'

export interface Point {
  readonly id: string
  readonly title: string
  readonly summary: string
  readonly body: ReactNode
}

export function PointList({ points }: { readonly points: readonly Point[] }) {
  return (
    <ul className="divide-y divide-line rounded-xl border border-line bg-surface text-left">
      {points.map(point => (
        <li key={point.id} data-point={point.id}>
          <details className="group">
            <summary className="flex cursor-pointer list-none items-start gap-4 px-5 py-4 [&::-webkit-details-marker]:hidden">
              <span className="min-w-0 flex-1">
                <span className="block text-base font-semibold text-text">{point.title}</span>
                <span className="mt-0.5 block text-sm text-text-2">{point.summary}</span>
              </span>
              <span aria-hidden="true" className="mt-0.5 text-text-3 transition-transform group-open:rotate-180">
                ▾
              </span>
            </summary>
            <div className="space-y-3 px-5 pb-5 text-sm text-text-2 sm:text-base">{point.body}</div>
          </details>
        </li>
      ))}
    </ul>
  )
}
