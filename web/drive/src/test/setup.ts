// Vitest setup (`tenshuAppConfig` wires `src/test/setup.ts` as `test.setupFiles`): the app-kit's
// shared one — jest-dom matchers + RTL cleanup. Importing it here also puts the matcher types in
// this package's program.
import '@tenshu/app-kit/testing/setup'

// Every test renders in English unless it switches language itself (the catalogues are bundled,
// so init is synchronous). ⚠ Imported lazily, per test: a static import here would load the real
// `@tenshu/app-kit/bridge` (via i18n → appearance) before a test file's `vi.mock` of the bridge.
import { beforeEach } from 'vitest'

beforeEach(async () => {
  const { default: i18n } = await import('../i18n')
  if (i18n.language !== 'en') await i18n.changeLanguage('en')
})
