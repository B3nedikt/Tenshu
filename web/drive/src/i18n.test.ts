// en / de / fr carry the same keys — a missing key would render English (or the raw key) silently.
import { describe, expect, it } from 'vitest'
import en from '../locales/en/drive.json'
import de from '../locales/de/drive.json'
import fr from '../locales/fr/drive.json'
import { catalogueKeys as keys } from '@tenshu/app-kit/testing'
import i18n from './i18n'

describe('catalogues', () => {
  it.each([
    ['de', de],
    ['fr', fr],
  ])('%s has exactly the English keys', (_lang, catalogue) => {
    expect(keys(catalogue).sort()).toEqual(keys(en).sort())
  })

  it('formats ICU plurals in every language', async () => {
    for (const [lang, one, many] of [
      ['en', '1 item', '3 items'],
      ['de', '1 Element', '3 Elemente'],
      ['fr', '1 élément', '3 éléments'],
    ]) {
      await i18n.changeLanguage(lang)
      expect(i18n.t('common.itemCount', { count: 1 })).toBe(one)
      expect(i18n.t('common.itemCount', { count: 3 })).toBe(many)
    }
    await i18n.changeLanguage('en')
  })
})
