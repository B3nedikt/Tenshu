// The document-search gateway (drive-content-search.md §27): forwards typed values to the SDK and
// refuses a malformed call without calling it, so no switch is ever written from a bad value.
import { beforeEach, describe, expect, it, vi } from 'vitest'

const { DocumentSearch } = vi.hoisted(() => ({
  DocumentSearch: {
    consent: vi.fn(async () => ({ ok: true })),
    setRealm: vi.fn(async (_f: string, _on: boolean) => ({ ok: true })),
    setDevice: vi.fn(async (_f: string, _on: boolean) => ({ ok: true })),
    filesContaining: vi.fn(async (_t: string, _l: number) => ({ ok: true, hits: [] })),
    status: vi.fn(async () => ({ ok: true })),
  },
}))
vi.mock('@tenshu/sdk/files', () => ({ DocumentSearch }))

const { documentSearchGateway } = await import('./documentSearch')
const handler = (method: string) => documentSearchGateway.handlers[method]!

beforeEach(() => vi.clearAllMocks())

describe('document search gateway', () => {
  it('forwards well-formed calls', async () => {
    await handler('documentSearch.consent')(undefined)
    await handler('documentSearch.setRealm')({ feature: 'documents', on: true })
    await handler('documentSearch.setDevice')({ feature: 'scans', on: false })
    await handler('documentSearch.filesContaining')({ text: 'marmalade', limit: 20 })
    await handler('documentSearch.status')(undefined)
    expect(DocumentSearch.consent).toHaveBeenCalled()
    expect(DocumentSearch.setRealm).toHaveBeenCalledWith('documents', true)
    expect(DocumentSearch.setDevice).toHaveBeenCalledWith('scans', false)
    expect(DocumentSearch.filesContaining).toHaveBeenCalledWith('marmalade', 20)
    expect(DocumentSearch.status).toHaveBeenCalled()
  })

  it.each<[string, unknown]>([
    ['documentSearch.setRealm', { feature: 'everything', on: true }],
    ['documentSearch.setRealm', { feature: 'documents', on: 'yes' }],
    ['documentSearch.setRealm', {}],
    ['documentSearch.setDevice', { feature: 'documents' }],
    ['documentSearch.filesContaining', { text: 7, limit: 20 }],
    ['documentSearch.filesContaining', { text: 'x', limit: 0 }],
    ['documentSearch.filesContaining', { text: 'x', limit: 101 }],
    ['documentSearch.filesContaining', { text: 'x', limit: 2.5 }],
    ['documentSearch.filesContaining', undefined],
  ])('refuses %s %j without calling the SDK', async (method, params) => {
    await expect(handler(method)(params)).rejects.toThrow()
    expect(DocumentSearch.setRealm).not.toHaveBeenCalled()
    expect(DocumentSearch.setDevice).not.toHaveBeenCalled()
    expect(DocumentSearch.filesContaining).not.toHaveBeenCalled()
  })
})
