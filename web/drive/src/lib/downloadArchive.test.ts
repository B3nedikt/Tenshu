import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

const listFiles = vi.fn()
const openContentStream = vi.fn()
const readContentRange = vi.fn()
const closeContentStream = vi.fn(async (_handle: string) => undefined)
const getData = vi.fn()
vi.mock('./proxy', () => ({
  listFiles: (p: string) => listFiles(p),
  openContentStream: (p: string) => openContentStream(p),
  readContentRange: (h: string, o: number, l: number) => readContentRange(h, o, l),
  closeContentStream: (h: string) => closeContentStream(h),
  getData: (p: string) => getData(p),
}))

const { archiveName, downloadArchive } = await import('./downloadArchive')

function file(path: string, size = 3) {
  return { path, size, lastModified: Date.UTC(2024, 0, 1), createdAt: 0, isFolder: false, itemCount: 0 }
}
function folder(path: string) {
  return { path, size: 0, lastModified: 0, createdAt: 0, isFolder: true, itemCount: 1 }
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
  // Every file streams three bytes unless a test says otherwise.
  openContentStream.mockImplementation(async (path: string) => ({ ok: true, handle: path, totalSize: 3 }))
  readContentRange.mockImplementation(async () => ({ ok: true, bytes: new Int8Array([1, 2, 3]) }))
})
afterEach(() => {
  delete (window as unknown as Record<string, unknown>).showSaveFilePicker
  vi.clearAllMocks()
})

describe('downloadArchive', () => {
  it('saves a folder as its tree, and two chosen rows side by side', async () => {
    listFiles.mockImplementation(async (path: string) =>
      path === '/Trip' ? [file('/Trip/a.jpg'), folder('/Trip/day 2')] : [file('/Trip/day 2/b.jpg')],
    )

    expect(await downloadArchive([folder('/Trip'), file('/notes.txt')], 'x.zip')).toBeNull()

    expect(published).toBe(true)
    expect(namesIn(chunks)).toEqual(['Trip/a.jpg', 'Trip/day 2/b.jpg', 'notes.txt'])
    expect(closeContentStream).toHaveBeenCalledTimes(3)
  })

  it('saves nothing when a folder cannot be listed: an unread folder is not an empty one', async () => {
    listFiles.mockImplementation(async (path: string) => {
      if (path === '/Trip') return [file('/Trip/a.jpg'), folder('/Trip/day 2')]
      throw new Error('bridge')
    })

    expect(await downloadArchive([folder('/Trip')], 'Trip.zip')).toBe("Couldn't make the download. Nothing was saved.")
    expect(published).toBe(false)
  })

  // ⚠⚠ The production list op answers a failed read with no rows; it does not reject.
  it('saves nothing when a folder that holds something lists as empty', async () => {
    listFiles.mockImplementation(async (path: string) => (path === '/Trip' ? [file('/Trip/a.jpg'), folder('/Trip/day 2')] : []))

    expect(await downloadArchive([folder('/Trip')], 'Trip.zip')).toBe("Couldn't make the download. Nothing was saved.")
    expect(published).toBe(false)
  })

  it('reads a file with no stream whole, and leaves out one with no bytes at all', async () => {
    openContentStream.mockResolvedValue({ ok: false, error: { kind: 'error_generic' } })
    getData.mockImplementation(async (path: string) =>
      path === '/local.txt' ? { ok: true, bytes: new Int8Array([7]) } : { ok: true, bytes: null },
    )

    expect(await downloadArchive([file('/local.txt'), file('/elsewhere.txt')], 'x.zip')).toBe('Downloaded 1. Not included: 1.')
    expect(namesIn(chunks)).toEqual(['local.txt'])
  })

  it('publishes nothing when a stream ends short of its size', async () => {
    readContentRange.mockResolvedValue({ ok: true, bytes: new Int8Array(0) })
    openContentStream.mockImplementation(async (path: string) => ({ ok: true, handle: path, totalSize: 3 }))
    readContentRange.mockResolvedValueOnce({ ok: true, bytes: new Int8Array([1]) })

    expect(await downloadArchive([file('/a.bin'), file('/b.bin')], 'x.zip')).toBe("Couldn't make the download. Nothing was saved.")
    expect(published).toBe(false)
  })

  it('refuses more than one archive can hold, before reading any file', async () => {
    expect(await downloadArchive([file('/a.mov', 3 * 1024 ** 3), file('/b.mov', 2 * 1024 ** 3)], 'x.zip')).toBe(
      'That is too much for one download (4 GB at most). Choose fewer files.',
    )
    expect(openContentStream).not.toHaveBeenCalled()
  })

  it('names the archive after the one folder, else after the app', () => {
    expect(archiveName([folder('/Trip')])).toBe('Trip.zip')
    expect(archiveName([file('/a.txt'), file('/b.txt')])).toBe('Tenshu Drive.zip')
  })
})
