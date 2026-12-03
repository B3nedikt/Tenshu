// Block 1 — Hero. Full-viewport centered opener: headline + subhead, then the five apps as a row of
// icons over a laptop and a phone that switch apps together (HeroShowcase,
// docs/proposals/store-screenshot-stories.md §5), then the large smart CTA. On a laptop-sized
// screen (hero.css "mid-size") the copy and icons stand on the left with the devices beside them. The "Learn more" +
// chevron is pinned to the bottom of the screen as the dominant invitation to keep scrolling —
// anchors to the next section (#problem).
//
// The devices-around-the-relay drawing this block used to open with (illustrations/M1Hero.tsx) is
// no longer on the page: the hero now shows the apps themselves, and Block 3 has its own drawing of
// the same idea (AnswerArt).
import { useTranslation } from 'react-i18next'
import { LandingCta } from '../LandingCta'
import { HeroShowcase } from '../hero/HeroShowcase'
import { NextSectionLink, Section } from './Section'

export function Block1Hero() {
  const { t } = useTranslation('landing')
  return (
    <Section id="hero" screen wide>
      <div className="hero-layout flex flex-1 flex-col items-center justify-center text-center">
        <div className="hero-copy">
          <h1 className="text-4xl font-semibold tracking-tight sm:text-5xl">
            {/* One span per sentence: hero.css puts each on its own line in the side-by-side layout. */}
            {t('block1.heading')
              .split(/(?<=\.)\s+/)
              .map((sentence, i) => (
                <span key={i} className="hero-heading-line">
                  {i > 0 ? ' ' : ''}
                  {sentence}
                </span>
              ))}
          </h1>
          <p className="mx-auto mt-5 max-w-2xl text-lg text-text-2">
            {t('block1.lede')} <br />
            {t('block1.ledeTags')} <br />
            {t('block1.ledeLine2')}
          </p>
        </div>
        <div className="hero-show-slot mt-6 w-full">
          <HeroShowcase />
        </div>
        <div className="hero-cta mt-7">
          <LandingCta slot="hero" />
        </div>
      </div>
      <div className="flex justify-center pt-10">
        <NextSectionLink to="#problem" label={t('block1.learnMore')} />
      </div>
    </Section>
  )
}
