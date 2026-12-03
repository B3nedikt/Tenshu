// react-i18next bootstrap for Drive — the app-kit's (`initAppI18n`, the apex's setup per ADR 0016):
// ICU MessageFormat, the apex's language when framed, else the browser's, and bundled JSON
// catalogues so init is synchronous and tests need no ready-wait.
//
// Languages: en, de, fr — every key in all three; `i18n.test.ts` fails on a missing one.
import { appLanguages, initAppI18n } from '@tenshu/app-kit/i18n'

import en from '../locales/en/drive.json'
import de from '../locales/de/drive.json'
import fr from '../locales/fr/drive.json'

export const supportedLanguages = appLanguages

const i18n = initAppI18n('drive', { en, de, fr })

export default i18n
