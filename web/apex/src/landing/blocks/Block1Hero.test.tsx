// The hero's copy: the headline is one span per sentence (hero.css stacks them in the side-by-side
// layout), so its accessible name must still read as the plain sentence; and the lede carries the
// tag line between its two lines.
import { afterEach, describe, expect, it } from 'vitest'
import { render, screen } from '@testing-library/react'
import { MemoryRouter } from 'react-router'
import { Block1Hero } from './Block1Hero'
import { LandingCtaContext } from '../landingCtaContext'
import i18n from '../../i18n'

function renderHero() {
  return render(
    <MemoryRouter>
      <LandingCtaContext.Provider value={{ kind: 'resolved', session: { kind: 'firstTime' } }}>
        <Block1Hero />
      </LandingCtaContext.Provider>
    </MemoryRouter>,
  )
}

afterEach(async () => {
  await i18n.changeLanguage('en')
})

describe('Block1Hero', () => {
  for (const [lang, heading, tags] of [
    ['en', 'Your apps. Your data. Your control.', 'End-to-end encrypted · Open source'],
    ['de', 'Deine Apps. Deine Daten. Deine Kontrolle.', 'Ende-zu-Ende-verschlüsselt · Open Source'],
    ['fr', i18n.getFixedT('fr', 'landing')('block1.heading'), 'Chiffré de bout en bout · Open source'],
  ] as const) {
    it(`reads the headline as one sentence run and shows the tag line (${lang})`, async () => {
      await i18n.changeLanguage(lang)
      const { container } = renderHero()
      const h1 = screen.getByRole('heading', { level: 1 })
      expect(h1).toHaveTextContent(heading, { normalizeWhitespace: false })
      expect(h1.querySelectorAll('.hero-heading-line')).toHaveLength(3)
      expect(container.querySelector('.hero-copy p')!.textContent).toContain(tags)
    })
  }
})
