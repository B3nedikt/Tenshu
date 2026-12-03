// The realm section's threat-model link, inside the "Clear limits" point. ⚠ react-i18next parses `<link>` in a catalogue string as the
// void HTML element, so `<link>Read our threat model.</link>` rendered an EMPTY <a> with the
// words beside it — the catalogue tag is `<threatModel>` for that reason (see
// src/i18nCatalogueTags.test.ts for the guard over every catalogue).
import { afterEach, describe, expect, it } from 'vitest'
import { render, screen } from '@testing-library/react'
import { Block4Realm, THREAT_MODEL_HREF } from './Block4Realm'
import i18n from '../../i18n'


describe('Block4Realm', () => {
  afterEach(async () => {
    await i18n.changeLanguage('en')
  })

  it.each([
    ['en', 'Read our threat model.'],
    ['de', 'Lies unser Bedrohungsmodell.'],
    ['fr', 'Lire notre modèle de menace.'],
  ])('in %s, the threat-model link carries its words and points at the threat model', async (lng, name) => {
    await i18n.changeLanguage(lng)
    render(<Block4Realm />)
    const link = screen.getByRole('link', { name })
    expect(link).toHaveAttribute('href', THREAT_MODEL_HREF)
    expect(link).toHaveTextContent(name)
  })

  it('keeps the realm definition visible and folds every point, limits included', () => {
    const { container } = render(<Block4Realm />)
    expect(screen.getByText(/one private space Tenshu calls your/)).toBeVisible()
    expect([...container.querySelectorAll('[data-point]')].map(e => e.getAttribute('data-point'))).toEqual([
      'e2ee',
      'servers',
      'devices',
      'limits',
    ])
    expect(container.querySelector('details[open]')).toBeNull()
    expect(screen.getByText('Zero-knowledge servers')).toBeInTheDocument()
  })
})
