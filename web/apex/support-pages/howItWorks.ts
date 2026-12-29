// The "How it works" pages: a technical explanation of Tenshu for readers who want to know what
// happens under the hood. Markdown in content/how-it-works/<page>/<lang>.md, built by
// generate.ts buildHowItWorks into
//
//   content/how-it-works/overview/<lang>.md  →  dist/how-it-works/<lang>/index.html
//   content/how-it-works/pairing/<lang>.md   →  dist/how-it-works/pairing/<lang>/index.html
//
// plus a language-picking page at each language-neutral URL (/how-it-works, /how-it-works/pairing).
//
// ⚠ Every list item cites a source, like a support page's privacy section (§4.4 of
// store-presence-and-support-pages.md), and the build fails on one that does not: these pages are
// nothing but claims, and a claim with no source is not published. A page exists in the languages
// that have a file; English must be one of them.

/** The pages, in reading order: the overview first. `slug` is the content folder. */
export const HOW_IT_WORKS_PAGES = [
  { slug: 'overview', segment: '' },
  { slug: 'pairing', segment: 'pairing' },
  { slug: 'compare', segment: 'compare' },
] as const

export type HowItWorksSlug = (typeof HOW_IT_WORKS_PAGES)[number]['slug']

/** `/how-it-works/<lang>`, `/how-it-works/pairing/<lang>`. */
export function howItWorksUrl(slug: HowItWorksSlug, lang: string): string {
  const page = HOW_IT_WORKS_PAGES.find((p) => p.slug === slug)!
  return page.segment ? `/how-it-works/${page.segment}/${lang}` : `/how-it-works/${lang}`
}

/** The language-neutral URL: a page that picks a language. */
export function howItWorksNeutralUrl(slug: HowItWorksSlug): string {
  return howItWorksUrl(slug, '').replace(/\/$/, '')
}

/**
 * The section's name in the breadcrumb of every page but the overview, and the line that shows a
 * page's `checked:` date ({date} is replaced).
 */
export const HOW_IT_WORKS_COPY: Record<string, { readonly section: string; readonly checked: string }> = {
  en: { section: 'How it works', checked: 'Checked against each service\u2019s own pages on {date}.' },
  de: { section: 'So funktioniert es', checked: 'Mit den eigenen Seiten jedes Dienstes abgeglichen am {date}.' },
  fr: { section: 'Fonctionnement', checked: 'V\u00e9rifi\u00e9 sur les pages de chaque service le {date}.' },
}

/**
 * The comparison page (store-presence-and-support-pages.md §4.10, D6 as amended): the one page that
 * names another service. ⚠⚠ A statement about a service cites that service's own page, on one of
 * these domains, and nothing else; `howItWorks.test.ts` holds every claim that names one to it.
 * Every other How it works page names none of them.
 */
export const COMPARED_SERVICES: readonly { readonly name: RegExp; readonly domains: readonly string[] }[] = [
  { name: /\b(Apple|iCloud)\b/, domains: ['support.apple.com'] },
  { name: /\bProton\b/, domains: ['proton.me'] },
  { name: /\bEnte\b/, domains: ['ente.com', 'ente.io'] },
  { name: /\bGoogle\b/, domains: ['support.google.com', 'policies.google.com'] },
]

/**
 * ⚠⚠ How old a page's `checked:` date may be before the test fails (§4.10). A comparison that was
 * true when written turns misleading when a competitor changes: re-check every statement, then move
 * the date. Deliberately a failing test, not a warning.
 */
export const CHECKED_MAX_DAYS = 183
