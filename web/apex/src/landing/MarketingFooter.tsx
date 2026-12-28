// Marketing-page footer per web-apex-landing.md §5. Copyright +
// links to how-it-works / whitepaper / threat-model / repo / contact / imprint / privacy policy. Footer copy
// content beyond the basics is an open item (§9) — kept tight here. The
// Light / Dark / Auto switch sits here, and beside it the language picker.
//
// ⚠ Also the static support pages' footer: support-pages/generate.ts renders this component to
// HTML at build time (src/landing/supportChrome.tsx), so a change here changes both surfaces.
// `staticMarkup` swaps in the switch those never-hydrated pages wire with an inline script.
// `languages` is what the language picker links to: absent, the landing page in each language
// (`/de`, …); a support page passes its own siblings (`/apps/<app>/support/<platform>/de`), so
// the picker never sends a reader from a help page back to the marketing page.
import { useTranslation } from 'react-i18next'
import { StaticThemeSwitch, ThemeSwitch } from '../theme/ThemeSwitch'
import { licensesUrl } from '../../support-pages/licenses.ts'
import { howItWorksNeutralUrl } from '../../support-pages/howItWorks.ts'
import { LanguagePicker, type LanguageLink } from './LanguagePicker'
import { SITE_LANGUAGES, imprintPath, landingPath, privacyPath, termsPath } from './languages'
import { ACCOUNT_DELETION_HREF } from './marketingNav'

export function MarketingFooter({
  staticMarkup = false,
  languages,
}: {
  readonly staticMarkup?: boolean
  readonly languages?: readonly LanguageLink[]
}) {
  const { t, i18n } = useTranslation('landing')
  const year = new Date().getFullYear()
  const current = i18n.resolvedLanguage ?? i18n.language
  const links =
    languages ??
    SITE_LANGUAGES.map(({ lang, name }) => ({ lang, name, href: landingPath(lang), current: lang === current }))
  return (
    <footer className="border-t border-line bg-surface-2">
      {/* Same width and side padding as MarketingHeader, so the footer lines up with the bar above. */}
      <div className="mx-auto flex max-w-[92rem] flex-col gap-6 px-6 py-8 text-sm text-text-2 lg:px-8">
        {/* One arrangement at every width and in every language: the links start at the leading
            edge, the two controls sit at the trailing edge (a fixed gap apart from the links), the
            copyright closes the bar. Below `lg` the same order stacks, the controls still at the
            trailing edge. */}
        <div className="flex flex-col gap-6 lg:flex-row lg:items-start lg:gap-x-16">
          {/* `lg:pt-2`: the first row of links centred on the controls' row, however many rows the links wrap to. */}
          <nav className="flex min-w-0 flex-1 flex-wrap items-center gap-x-5 gap-y-2 lg:pt-2">
            {/* A plain <a>: a static page (support-pages/howItWorks.ts) that picks the reader's language. */}
            <FooterLink href={howItWorksNeutralUrl('overview')}>{t('footer.link.howItWorks')}</FooterLink>
            <FooterLink href="https://github.com/B3nedikt/Tenshu/blob/master/docs/whitepaper.adoc">
              {t('footer.link.whitepaper')}
            </FooterLink>
            <FooterLink href="https://github.com/B3nedikt/Tenshu/blob/master/docs/sync/threat-model.md">
              {t('footer.link.threatModel')}
            </FooterLink>
            <FooterLink href="https://github.com/B3nedikt/Tenshu">
              {t('footer.link.github')}
            </FooterLink>
            {/* A plain <a>: the third-party licences are a static page (support-pages/licenses.ts). */}
            <FooterLink href={licensesUrl(current)}>{t('footer.link.licenses')}</FooterLink>
            <FooterLink href="mailto:support@tenshu.app">{t('footer.link.contact')}</FooterLink>
            {/* Plain <a>s: the imprint, the privacy policy and the terms are static pages, outside the SPA's routes. */}
            <FooterLink href={imprintPath(current)}>{t('footer.link.imprint')}</FooterLink>
            <FooterLink href={privacyPath(current)}>{t('footer.link.privacy')}</FooterLink>
            <FooterLink href={termsPath(current)}>{t('footer.link.terms')}</FooterLink>
            {/* Google Play requires this page to be findable without the app. */}
            <FooterLink href={ACCOUNT_DELETION_HREF}>{t('footer.link.deleteAccount')}</FooterLink>
          </nav>
          {/* `justify-end-safe`: a control wider than a very narrow screen overflows towards the end, where the page can scroll to it. */}
          <div className="flex shrink-0 flex-wrap items-center justify-end-safe gap-x-6 gap-y-3">
            {staticMarkup ? <StaticThemeSwitch /> : <ThemeSwitch />}
            {/* At the foot of the page, at its trailing edge: the list opens upwards and lines up with that edge. */}
            <LanguagePicker links={links} opens="up" align="end" />
          </div>
        </div>
        <div>{t('footer.copyright', { year })}</div>
      </div>
    </footer>
  )
}

function FooterLink({ href, children }: { readonly href: string; readonly children: string }) {
  return (
    <a
      href={href}
      className="hover:text-text hover:underline underline-offset-4"
    >
      {children}
    </a>
  )
}
