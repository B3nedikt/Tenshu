// @vitest-environment node
//
// The "How it works" pages (howItWorks.ts): every claim cites a source that exists, the copy rules
// of the support pages hold (D6: no competitor; no "open source"; no em dash), and each page links
// only to pages the build writes.
import { existsSync } from 'node:fs'
import { join } from 'node:path'
import { describe, expect, it } from 'vitest'
import { APEX_DIR, buildSupportSite } from './generate.ts'
import { CHECKED_MAX_DAYS, COMPARED_SERVICES, HOW_IT_WORKS_PAGES, howItWorksNeutralUrl, howItWorksUrl } from './howItWorks.ts'
import { loadSupportChrome } from './loadChrome.ts'
import { DOCS_HREF } from '../src/landing/marketingNav.ts'

const REPO_ROOT = join(APEX_DIR, '..', '..')
const chrome = await loadSupportChrome('test')
const site = await buildSupportSite({ chrome })
const pages = site.howItWorksPages
const fileNames = new Set(site.files.map((f) => f.file))
/** The article alone: the chrome around it has its own tests. */
const articleOf = (html: string) => html.slice(html.indexOf('<article'), html.indexOf('</article>'))

describe('the How it works pages', () => {
  it('exist in English at their URLs, with a language-picking page at each neutral URL', () => {
    for (const { slug } of HOW_IT_WORKS_PAGES) {
      expect(pages.map((p) => p.url)).toContain(howItWorksUrl(slug, 'en'))
      expect(fileNames).toContain(`${howItWorksNeutralUrl(slug).slice(1)}/index.html`)
    }
    expect(howItWorksUrl('overview', 'en')).toBe('/how-it-works/en')
    expect(howItWorksUrl('pairing', 'en')).toBe('/how-it-works/pairing/en')
    expect(howItWorksUrl('compare', 'en')).toBe('/how-it-works/compare/en')
  })

  it.each(pages.map((p) => [p.url, p] as const))('%s: every claim carries a source, and every source exists', (_url, page) => {
    expect(page.claims.length).toBeGreaterThan(10)
    for (const claim of page.claims) expect(claim.sources.length, claim.text).toBeGreaterThan(0)
    for (const source of page.sources) {
      if (/^https:\/\//.test(source.path)) continue
      expect(existsSync(join(REPO_ROOT, source.path.split('#')[0]!)), source.path).toBe(true)
    }
  })

  it('are what the header\'s Docs entry opens, and every one marks that entry current', () => {
    // DOCS_HREF is the overview's language-picking page, which the build writes.
    expect(DOCS_HREF).toBe(howItWorksNeutralUrl('overview'))
    expect(fileNames).toContain(`${DOCS_HREF.slice(1)}/index.html`)
    const neutral = HOW_IT_WORKS_PAGES.map(({ slug }) => ({
      url: howItWorksNeutralUrl(slug),
      html: site.files.find((f) => f.file === `${howItWorksNeutralUrl(slug).slice(1)}/index.html`)!.content,
    }))
    for (const page of [...pages, ...neutral]) {
      const header = page.html.slice(page.html.indexOf('<header'), page.html.indexOf('</header>'))
      expect(header, page.url).toMatch(new RegExp(`<a href="${DOCS_HREF}" aria-current="page"`))
      expect(header, page.url).not.toMatch(/<a href="[^"]*support[^"]*" aria-current="page"/)
    }
  })

  it('exist in English, German and French; the translations are machine-made and say so', () => {
    for (const { slug } of HOW_IT_WORKS_PAGES) {
      const bySlug = pages.filter((p) => p.slug === slug)
      expect(Object.fromEntries(bySlug.map((p) => [p.lang, p.reviewed])), slug).toEqual({ en: true, de: false, fr: false })
    }
  })

  it.each(pages.map((p) => [p.url, p] as const))('%s: one language picker, the footer\'s', (_url, page) => {
    const main = page.html.slice(page.html.indexOf('<main'), page.html.indexOf('</main>'))
    const footer = page.html.slice(page.html.indexOf('<footer'), page.html.indexOf('</footer>'))
    expect(main).not.toContain('switcher--language')
    for (const lang of ['en', 'de', 'fr']) expect(footer).toContain(`data-lang-choice="${lang}" class`)
    for (const lang of ['en', 'de', 'fr']) expect(footer).toMatch(new RegExp(`data-lang-choice="${lang}"[^>]*href="${howItWorksUrl(page.slug, lang)}"`))
  })

  // A translation says what the original says, on the same authority: same sections, the same
  // number of claims, each citing the same documents, and the same date checked. A claim added to
  // en.md alone, or a source dropped in translation, goes red here.
  it.each(pages.filter((p) => p.lang !== 'en').map((p) => [p.url, p] as const))('%s: matches the English original claim for claim', (_url, page) => {
    const original = pages.find((p) => p.slug === page.slug && p.lang === 'en')!
    const ids = (html: string) => [...articleOf(html).matchAll(/<h2[^>]* id="([^"]+)"/g)].map((m) => m[1])
    expect(ids(page.html)).toEqual(ids(original.html))
    expect(page.claims.map((c) => c.sources.map((s) => s.path))).toEqual(original.claims.map((c) => c.sources.map((s) => s.path)))
    expect(page.checked).toBe(original.checked)
  })

  it.each(pages.map((p) => [p.url, p] as const))('%s: no "open source", no em dash', (_url, page) => {
    const article = articleOf(page.html)
    expect(article).not.toMatch(/open source/i)
    expect(article).not.toContain('—')
  })

  // D6 as amended (store-presence-and-support-pages.md §4.10): only the comparison page names
  // another service, and only on that service's own page's authority.
  it.each(pages.filter((p) => p.slug !== 'compare').map((p) => [p.url, p] as const))('%s: names no competitor and cites only this repo', (_url, page) => {
    expect(articleOf(page.html)).not.toMatch(/Dropbox|Google|OneDrive|iCloud|Proton|Tresorit|\bMEGA\b|\bBox\.com|\bEnte\b/)
    for (const source of page.sources) expect(source.path, source.label).not.toMatch(/^https?:/)
  })

  it.each(pages.filter((p) => p.slug === 'compare').map((p) => [p.url, p] as const))('%s: every statement naming a service cites that service\'s own page, and none other', (_url, page) => {
    const domainOf = (path: string) => (/^https:\/\//.test(path) ? new URL(path).hostname.replace(/^www\./, '') : null)
    let named = 0
    for (const claim of page.claims) {
      const services = COMPARED_SERVICES.filter((s) => s.name.test(claim.text))
      const external = claim.sources.map((s) => domainOf(s.path)).filter((d): d is string => d !== null)
      // Each external source belongs to a service the statement names: no third-party authority.
      for (const domain of external) expect(services.flatMap((s) => s.domains), `${claim.text} cites ${domain}`).toContain(domain)
      // Each service it names is backed by its own page.
      for (const service of services) {
        named++
        expect(external.some((d) => service.domains.includes(d)), `${claim.text}: no source on ${service.domains.join(' / ')}`).toBe(true)
      }
      // A statement about Tenshu alone cites this repo.
      if (services.length === 0) expect(external, claim.text).toEqual([])
    }
    expect(named).toBeGreaterThan(10)
  })

  it.each(pages.filter((p) => p.slug === 'compare').map((p) => [p.url, p] as const))(`%s: was checked against the services' pages within ${CHECKED_MAX_DAYS} days`, (_url, page) => {
    // ⚠⚠ Failing here means: re-check every statement against the linked pages, correct what
    // changed, then move `checked:` in the front matter. Never just move the date.
    expect(page.checked).not.toBeNull()
    const age = (Date.now() - Date.parse(`${page.checked}T00:00:00Z`)) / 86_400_000
    expect(age).toBeGreaterThanOrEqual(-1)
    expect(age, `checked ${page.checked}`).toBeLessThanOrEqual(CHECKED_MAX_DAYS)
    expect(page.html).toContain(`<time datetime="${page.checked}">`)
  })

  it.each(pages.map((p) => [p.url, p] as const))('%s: every internal link reaches a page the build writes', (_url, page) => {
    const links = [...articleOf(page.html).matchAll(/href="(\/[^"#]*)(#[^"]*)?"/g)].map((m) => [m[1]!, m[2]] as const)
    expect(links.length).toBeGreaterThan(0)
    for (const [path, hash] of links) {
      expect(fileNames, path).toContain(`${path.slice(1)}/index.html`)
      if (hash) {
        const target = pages.find((p) => p.url === path)!
        expect(target.html, `${path}${hash}`).toContain(`id="${hash.slice(1)}"`)
      }
    }
  })
})
