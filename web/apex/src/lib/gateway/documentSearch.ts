// `documentSearch.*`: searching inside documents in this browser (drive-content-search.md §27,
// CS-6a). ⚠ Drive's alone: the consent switches withdraw the realm's published text on every device
// when the realm one goes off, so no other app's allowlist names them.
import { DocumentSearch } from '@tenshu/sdk/files'
import type { GatewayModule } from './module'
import { asRecord } from './params'

const FEATURES = ['documents', 'scans'] as const
type Feature = (typeof FEATURES)[number]

// The op's own cap (`FilesContaining.MAX_RESULTS`); the SDK clamps again.
const MAX_LIMIT = 100

function feature(value: unknown, op: string): Feature {
  if (typeof value === 'string' && (FEATURES as readonly string[]).includes(value)) return value as Feature
  throw new Error(`${op} requires { feature } one of ${FEATURES.join(' | ')}`)
}

function bool(value: unknown, op: string): boolean {
  if (typeof value !== 'boolean') throw new Error(`${op} requires { on: boolean }`)
  return value
}

export const documentSearchGateway: GatewayModule = {
  handlers: {
    'documentSearch.consent': async () => DocumentSearch.consent(),
    'documentSearch.setRealm': async (params) => {
      const r = asRecord(params)
      return DocumentSearch.setRealm(feature(r.feature, 'documentSearch.setRealm'), bool(r.on, 'documentSearch.setRealm'))
    },
    'documentSearch.setDevice': async (params) => {
      const r = asRecord(params)
      return DocumentSearch.setDevice(feature(r.feature, 'documentSearch.setDevice'), bool(r.on, 'documentSearch.setDevice'))
    },
    'documentSearch.filesContaining': async (params) => {
      const r = asRecord(params)
      if (typeof r.text !== 'string') throw new Error('documentSearch.filesContaining requires { text: string }')
      const limit = r.limit
      if (typeof limit !== 'number' || !Number.isInteger(limit) || limit < 1 || limit > MAX_LIMIT)
        throw new Error(`documentSearch.filesContaining requires { limit } an integer 1…${MAX_LIMIT}`)
      return DocumentSearch.filesContaining(r.text, limit)
    },
    'documentSearch.status': async () => DocumentSearch.status(),
  },
}
