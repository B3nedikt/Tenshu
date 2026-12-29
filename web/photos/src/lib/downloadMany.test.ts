import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Photo } from '@tenshu/sdk/photos'

const openContentStream = vi.fn()
const readContentRange = vi.fn()
const closeContentStream = vi.fn(async (_handle: string) => undefined)
vi.mock('./proxy', () => ({
  openContentStream: (p: string) => openContentStream(p),
  readContentRange: (h: string, o: number, l: number) => readContentRange(h, o, l),
  closeContentStream: (h: string) => closeContentStream(h),
}))

const { downloadPhotos } = await import('./downloadMany')

function photo(name: string, extra: Partial<Photo> = {}): Photo {
  return {
    path: `/Camera/${name}`,
    name,
    capturedAtMs: Date.UTC(2024, 5, 1),
    isVideo: false,
    durationMs: null,
    contentId: name,
    latE7: null,
    lngE7: null,
    pixelWidth: null,
    pixelHeight: null,
    ...extra,
  } as Photo
}

// The names in an archive's directory, read from the bytes the save was handed.
function namesIn(chunks: ArrayBuffer[]): string[] {
  const zip = new Uint8Array(chunks.reduce((n, c) => n + c.byteLength, 0))
  let at = 0
  for (const chunk of chunks) {
    zip.set(new Uint8Array(chunk), at)
    at += chunk.byteLength
  }
  const view = new DataView(zip.buffer)
  const end = zip.length - 22
  const names: string[] = []
  let entry = view.getUint32(end + 16, true)
  for (let i = 0; i < view.getUint16(end + 10, true); i++) {
    const nameLength = view.getUint16(entry + 28, true)
    names.push(new TextDecoder().decode(zip.subarray(entry + 46, entry + 46 + nameLength)))
    entry += 46 + nameLength + view.getUint16(entry + 30, true)
  }
  return names
}

let chunks: ArrayBuffer[]
let published: boolean
function installPicker() {
  chunks = []
  published = false
  ;(window as unknown as Record<string, unknown>).showSaveFilePicker = async () => ({
    createWritable: async () => ({
      write: async (chunk: ArrayBuffer) => void chunks.push(chunk),
      close: async () => void (published = true),
      abort: async () => undefined,
    }),
  })
}

beforeEach(() => {
  installPicker()
  openContentStream.mockImplementation(async (path: string) => ({ ok: true, handle: path, totalSize: 2 }))
  readContentRange.mockImplementation(async () => ({ ok: true, bytes: new Int8Array([1, 2]) }))
})
afterEach(() => {
  delete (window as unknown as Record<string, unknown>).showSaveFilePicker
  vi.clearAllMocks()
})

describe('downloadPhotos', () => {
  it('saves the selection as one archive, an edited photo as its rendition', async () => {
    const outcome = await downloadPhotos([photo('a.jpg'), photo('b.jpg', { renditionPath: '/Camera/.edits/b.jpg' })])

    expect(outcome).toEqual({ kind: 'saved', streamed: true, saved: 2, failed: 0 })
    expect(namesIn(chunks)).toEqual(['a.jpg', 'b.jpg'])
    // ⚠⚠ Never the original of an edit: that is what the edit hides.
    expect(openContentStream.mock.calls.map(([path]) => path)).toEqual(['/Camera/a.jpg', '/Camera/.edits/b.jpg'])
  })

  it('counts a photo that cannot be opened and keeps the rest', async () => {
    openContentStream.mockImplementation(async (path: string) =>
      path.endsWith('gone.jpg') ? { ok: false, error: { kind: 'error_generic' } } : { ok: true, handle: path, totalSize: 2 },
    )

    expect(await downloadPhotos([photo('a.jpg'), photo('gone.jpg')])).toEqual({ kind: 'saved', streamed: true, saved: 1, failed: 1 })
    expect(published).toBe(true)
  })

  it('publishes nothing when a photo ends short of its size', async () => {
    readContentRange.mockResolvedValueOnce({ ok: true, bytes: new Int8Array([1]) }).mockResolvedValue({ ok: true, bytes: new Int8Array(0) })

    expect(await downloadPhotos([photo('a.jpg'), photo('b.jpg')])).toEqual({ kind: 'failed' })
    expect(published).toBe(false)
  })
})
