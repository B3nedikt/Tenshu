import { afterEach, describe, expect, it, vi } from 'vitest'
import {
  archivePath,
  createZipWriter,
  fitsOneArchive,
  openSaveSink,
  saveArchive,
  uniqueArchivePath,
  ARCHIVE_MAX_BYTES,
  ArchiveTooLarge,
  type ArchiveFile,
} from './archive'

function bytes(...values: number[]): ArrayBuffer {
  return new Uint8Array(values).buffer
}

function join(chunks: ArrayBuffer[]): Uint8Array {
  const out = new Uint8Array(chunks.reduce((n, c) => n + c.byteLength, 0))
  let at = 0
  for (const chunk of chunks) {
    out.set(new Uint8Array(chunk), at)
    at += chunk.byteLength
  }
  return out
}

// Reads an archive back the way an unzipper does: from the end record, through the directory, to
// each file's own header. Independent of the writer's bookkeeping.
function readZip(zip: Uint8Array) {
  const view = new DataView(zip.buffer, zip.byteOffset, zip.byteLength)
  const end = zip.length - 22
  expect(view.getUint32(end, true)).toBe(0x06054b50)
  const count = view.getUint16(end + 10, true)
  let at = view.getUint32(end + 16, true)
  expect(at + view.getUint32(end + 12, true)).toBe(end)
  const files = []
  for (let i = 0; i < count; i++) {
    expect(view.getUint32(at, true)).toBe(0x02014b50)
    const crc = view.getUint32(at + 16, true)
    const size = view.getUint32(at + 24, true)
    const nameLength = view.getUint16(at + 28, true)
    const extraLength = view.getUint16(at + 30, true)
    const local = view.getUint32(at + 42, true)
    const name = new TextDecoder().decode(zip.subarray(at + 46, at + 46 + nameLength))
    const unixSeconds = view.getUint32(at + 46 + nameLength + 5, true)
    expect(view.getUint32(local, true)).toBe(0x04034b50)
    const dataAt = local + 30 + view.getUint16(local + 26, true) + view.getUint16(local + 28, true)
    files.push({ name, crc, unixSeconds, data: zip.subarray(dataAt, dataAt + size) })
    at += 46 + nameLength + extraLength
  }
  return files
}

function installPicker(impl?: () => Promise<unknown>) {
  const w = window as unknown as Record<string, unknown>
  if (impl) w.showSaveFilePicker = impl
  else delete w.showSaveFilePicker
}

function fileOf(name: string, modifiedMs: number, ...chunks: ArrayBuffer[]): ArchiveFile {
  return {
    name,
    modifiedMs,
    read: async (write) => {
      for (const chunk of chunks) await write(chunk)
    },
  }
}

afterEach(() => installPicker())

describe('createZipWriter', () => {
  it('writes files an unzipper finds whole, under their names and dates', async () => {
    const chunks: ArrayBuffer[] = []
    const zip = createZipWriter((chunk) => void chunks.push(chunk))
    const a = await zip.add('Trip/día 1.txt', 1_700_000_000_000)
    await a.write(bytes(1, 2, 3))
    await a.write(bytes(4))
    await a.end()
    const b = await zip.add('empty.bin', 1_600_000_000_000)
    await b.end()
    await zip.finish()

    const files = readZip(join(chunks))
    expect(files.map((f) => f.name)).toEqual(['Trip/día 1.txt', 'empty.bin'])
    expect([...files[0]!.data]).toEqual([1, 2, 3, 4])
    expect(files[0]!.unixSeconds).toBe(1_700_000_000)
    // CRC-32 of 01 02 03 04.
    expect(files[0]!.crc).toBe(0xb63cfbcd)
    expect(files[1]!.data.length).toBe(0)
    expect(files[1]!.crc).toBe(0)
  })
})

describe('archive paths', () => {
  it('cannot leave the archive or name a drive', () => {
    expect(archivePath('/Trip/../..//secret.txt')).toBe('Trip/secret.txt')
    expect(archivePath('C:\\Users\\x.txt')).toBe('C/Users/x.txt')
    expect(archivePath('..')).toBe('file')
  })

  it('gives a second file of the same name a name of its own, without regard to case', () => {
    const taken = new Set<string>()
    expect(uniqueArchivePath('F/a.txt', taken)).toBe('F/a.txt')
    expect(uniqueArchivePath('F/A.txt', taken)).toBe('F/A (1).txt')
    expect(uniqueArchivePath('F/a.txt', taken)).toBe('F/a (2).txt')
    expect(uniqueArchivePath('noext', taken)).toBe('noext')
    expect(uniqueArchivePath('noext', taken)).toBe('noext (1)')
  })

  it('refuses what a zip without zip64 cannot hold', () => {
    expect(fitsOneArchive(10, 1024)).toBe(true)
    expect(fitsOneArchive(1, ARCHIVE_MAX_BYTES)).toBe(false)
    expect(fitsOneArchive(70_000, 0)).toBe(false)
    // Each path is written twice, so long paths count against the ceiling.
    expect(fitsOneArchive(1, ARCHIVE_MAX_BYTES - 200)).toBe(true)
    expect(fitsOneArchive(1, ARCHIVE_MAX_BYTES - 200, 400)).toBe(false)
  })
})

describe('openSaveSink', () => {
  it('falls back to an in-memory download when the picker refuses, as in a cross-origin iframe', async () => {
    installPicker(() => Promise.reject(new DOMException('cross origin', 'SecurityError')))
    vi.spyOn(console, 'warn').mockImplementation(() => undefined)
    const sink = await openSaveSink('x.zip')
    expect(sink).not.toBe('cancelled')
    expect((sink as { streamed: boolean }).streamed).toBe(false)
  })

  it('reports a closed dialog as cancelled, not as a fallback', async () => {
    installPicker(() => Promise.reject(new DOMException('closed', 'AbortError')))
    expect(await openSaveSink('x.zip')).toBe('cancelled')
  })
})

describe('saveArchive', () => {
  function pickerInto(chunks: ArrayBuffer[], state: { closed: boolean; aborted: boolean }) {
    installPicker(async () => ({
      createWritable: async () => ({
        write: async (chunk: ArrayBuffer) => void chunks.push(chunk),
        close: async () => void (state.closed = true),
        abort: async () => void (state.aborted = true),
      }),
    }))
  }

  it('leaves out a file that never opens and saves the rest', async () => {
    const chunks: ArrayBuffer[] = []
    const state = { closed: false, aborted: false }
    pickerInto(chunks, state)
    const broken: ArchiveFile = { name: 'gone.txt', modifiedMs: 0, read: () => Promise.reject(new Error('no stream')) }

    const outcome = await saveArchive('Trip.zip', async () => [fileOf('a.txt', 1_700_000_000_000, bytes(9)), broken, fileOf('a.txt', 0, bytes(8))])

    expect(outcome).toEqual({ kind: 'saved', streamed: true, saved: 2, failed: 1 })
    expect(state).toEqual({ closed: true, aborted: false })
    expect(readZip(join(chunks)).map((f) => f.name)).toEqual(['a.txt', 'a (1).txt'])
  })

  it('discards the whole archive when a file breaks part-way', async () => {
    const chunks: ArrayBuffer[] = []
    const state = { closed: false, aborted: false }
    pickerInto(chunks, state)
    const truncated: ArchiveFile = {
      name: 'video.mov',
      modifiedMs: 0,
      read: async (write) => {
        await write(bytes(1, 2))
        throw new Error('read failed')
      },
    }

    const outcome = await saveArchive('x.zip', async () => [fileOf('a.txt', 0, bytes(1)), truncated])

    expect(outcome).toEqual({ kind: 'failed' })
    expect(state).toEqual({ closed: false, aborted: true })
  })

  it('publishes nothing when every file failed', async () => {
    const chunks: ArrayBuffer[] = []
    const state = { closed: false, aborted: false }
    pickerInto(chunks, state)
    const broken: ArchiveFile = { name: 'gone.txt', modifiedMs: 0, read: () => Promise.reject(new Error('x')) }

    expect(await saveArchive('x.zip', async () => [broken])).toEqual({ kind: 'failed' })
    expect(state).toEqual({ closed: false, aborted: true })
  })

  // The sink broke, not the file: skipping on would write the next file after a hole.
  it('ends the save when the very first write of a file is refused', async () => {
    const abort = vi.fn(async () => undefined)
    const close = vi.fn(async () => undefined)
    installPicker(async () => ({
      createWritable: async () => ({ write: async () => Promise.reject(new Error('disk full')), close, abort }),
    }))

    const outcome = await saveArchive('x.zip', async () => [fileOf('a.txt', 0, bytes(1)), fileOf('b.txt', 0, bytes(2))])

    expect(outcome).toEqual({ kind: 'failed' })
    expect(close).not.toHaveBeenCalled()
    expect(abort).toHaveBeenCalled()
  })

  it('is cancelled by a closed dialog before any file is read', async () => {
    installPicker(() => Promise.reject(new DOMException('closed', 'AbortError')))
    const list = vi.fn()
    expect(await saveArchive('x.zip', list)).toEqual({ kind: 'cancelled' })
    expect(list).not.toHaveBeenCalled()
  })

  it('opens the save dialog before it looks for the files', async () => {
    const order: string[] = []
    installPicker(async () => {
      order.push('dialog')
      return { createWritable: async () => ({ write: async () => undefined, close: async () => undefined, abort: async () => undefined }) }
    })
    await saveArchive('x.zip', async () => {
      order.push('list')
      return [fileOf('a', 0, bytes(1))]
    })
    expect(order).toEqual(['dialog', 'list'])
  })

  it('ends without an archive when the files cannot be listed, or do not fit', async () => {
    const state = { closed: false, aborted: false }
    pickerInto([], state)
    expect(await saveArchive('x.zip', () => Promise.reject(new Error('listing failed')))).toEqual({ kind: 'failed' })
    expect(await saveArchive('x.zip', () => Promise.reject(new ArchiveTooLarge()))).toEqual({ kind: 'tooLarge' })
    expect(state.closed).toBe(false)
  })
})
