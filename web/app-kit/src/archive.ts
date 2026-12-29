// Several files saved as ONE download: a store-only zip, written as the bytes arrive.
//
// Why a zip, and why here. An app in the apex is a cross-origin iframe, where the browser refuses
// every file and directory picker, so "write the tree into a folder the user picks" is not
// available in the hosted flow at all. A zip needs one ordinary download, keeps a folder's shape,
// and carries each file's own date, which a plain download cannot. The relay only holds
// ciphertext, so the archive is assembled in the tab.
//
// ⚠⚠ Store-only, on purpose: photos, videos and PDFs are compressed already, and deflating them
// in the tab would cost time for nothing.
// ⚠⚠ No zip64. An archive past 4 GiB, or one file past it, is refused ([ArchiveTooLarge]) rather
// than written wrong. Callers that know sizes check with [fitsOneArchive] before they start.
// ⚠ Where the save picker is refused or missing, the whole archive is held in memory once before
// the download starts. That is reported (`streamed: false`), never taken silently.

const LOCAL_HEADER = 0x04034b50
const DATA_DESCRIPTOR = 0x08074b50
const CENTRAL_HEADER = 0x02014b50
const END_OF_CENTRAL = 0x06054b50
// Bit 3: sizes follow the data (they are unknown until it has been read). Bit 11: names are UTF-8.
const FLAGS = 0x0808
const VERSION = 20
const TIMESTAMP_EXTRA = 0x5455

/** The most one archive, and one file in it, may hold. */
export const ARCHIVE_MAX_BYTES = 0xffffffff - 64 * 1024 * 1024
export const ARCHIVE_MAX_ENTRIES = 0xffff - 1

export class ArchiveTooLarge extends Error {
  constructor() {
    super('archive too large')
  }
}

/**
 * Whether [count] files of [totalBytes] in all can go into one archive. [nameBytes] is the UTF-8
 * length of all their paths together; each path is written twice.
 */
export function fitsOneArchive(count: number, totalBytes: number, nameBytes = 0): boolean {
  return count <= ARCHIVE_MAX_ENTRIES && totalBytes + count * ENTRY_OVERHEAD + 2 * nameBytes + 22 <= ARCHIVE_MAX_BYTES
}

// Local header 30 + its date field 9, descriptor 16, directory record 46 + its date field 9.
const ENTRY_OVERHEAD = 110

const CRC_TABLE = (() => {
  const table = new Uint32Array(256)
  for (let n = 0; n < 256; n++) {
    let c = n
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1
    table[n] = c >>> 0
  }
  return table
})()

function crc32(crc: number, bytes: Uint8Array): number {
  let c = crc ^ 0xffffffff
  for (let i = 0; i < bytes.length; i++) c = CRC_TABLE[(c ^ bytes[i]!) & 0xff]! ^ (c >>> 8)
  return (c ^ 0xffffffff) >>> 0
}

// DOS time is local wall time in two-second steps, from 1980. The UTC second rides along in the
// extended-timestamp field, which is what modern unzippers set the file's date from.
function dosTime(ms: number): { time: number; date: number } {
  const d = new Date(ms)
  const year = Math.min(Math.max(d.getFullYear(), 1980), 2107)
  return {
    time: (d.getHours() << 11) | (d.getMinutes() << 5) | (d.getSeconds() >> 1),
    date: ((year - 1980) << 9) | ((d.getMonth() + 1) << 5) | d.getDate(),
  }
}

interface Written {
  readonly name: Uint8Array
  readonly time: number
  readonly date: number
  readonly unixSeconds: number
  readonly crc: number
  readonly size: number
  readonly offset: number
}

export interface ZipEntryWriter {
  write(chunk: ArrayBuffer): Promise<void>
  end(): Promise<void>
}

export interface ZipWriter {
  /** Starts a file. ⚠ One at a time: [ZipEntryWriter.end] before the next [add]. */
  add(name: string, modifiedMs: number): Promise<ZipEntryWriter>
  /** Writes the directory. Without it the bytes written are not an archive. */
  finish(): Promise<void>
}

/** A zip written to [sink] as it is fed. The sink sees each byte once, in order. */
export function createZipWriter(sink: (chunk: ArrayBuffer) => Promise<void> | void): ZipWriter {
  const entries: Written[] = []
  let offset = 0

  async function emit(bytes: Uint8Array) {
    if (offset + bytes.length > ARCHIVE_MAX_BYTES) throw new ArchiveTooLarge()
    offset += bytes.length
    // A copy of exactly these bytes: the view may sit inside a larger buffer.
    await sink(bytes.slice().buffer)
  }

  return {
    async add(name, modifiedMs) {
      if (entries.length >= ARCHIVE_MAX_ENTRIES) throw new ArchiveTooLarge()
      const nameBytes = new TextEncoder().encode(name)
      // A date the row does not carry (0, or before 1980) becomes now: a zip cannot say "unknown".
      const at = modifiedMs > 315532800000 ? modifiedMs : Date.now()
      const { time, date } = dosTime(at)
      const unixSeconds = Math.floor(at / 1000)
      const start = offset

      const header = new DataView(new ArrayBuffer(30 + nameBytes.length + 9))
      header.setUint32(0, LOCAL_HEADER, true)
      header.setUint16(4, VERSION, true)
      header.setUint16(6, FLAGS, true)
      header.setUint16(8, 0, true)
      header.setUint16(10, time, true)
      header.setUint16(12, date, true)
      header.setUint16(26, nameBytes.length, true)
      header.setUint16(28, 9, true)
      new Uint8Array(header.buffer).set(nameBytes, 30)
      const extra = 30 + nameBytes.length
      header.setUint16(extra, TIMESTAMP_EXTRA, true)
      header.setUint16(extra + 2, 5, true)
      header.setUint8(extra + 4, 1)
      header.setUint32(extra + 5, unixSeconds, true)
      await emit(new Uint8Array(header.buffer))

      let crc = 0
      let size = 0
      return {
        async write(chunk) {
          const bytes = new Uint8Array(chunk)
          crc = crc32(crc, bytes)
          size += bytes.length
          await emit(bytes)
        },
        async end() {
          const descriptor = new DataView(new ArrayBuffer(16))
          descriptor.setUint32(0, DATA_DESCRIPTOR, true)
          descriptor.setUint32(4, crc, true)
          descriptor.setUint32(8, size, true)
          descriptor.setUint32(12, size, true)
          await emit(new Uint8Array(descriptor.buffer))
          entries.push({ name: nameBytes, time, date, unixSeconds, crc, size, offset: start })
        },
      }
    },

    async finish() {
      const directoryStart = offset
      for (const entry of entries) {
        const record = new DataView(new ArrayBuffer(46 + entry.name.length + 9))
        record.setUint32(0, CENTRAL_HEADER, true)
        record.setUint16(4, VERSION, true)
        record.setUint16(6, VERSION, true)
        record.setUint16(8, FLAGS, true)
        record.setUint16(10, 0, true)
        record.setUint16(12, entry.time, true)
        record.setUint16(14, entry.date, true)
        record.setUint32(16, entry.crc, true)
        record.setUint32(20, entry.size, true)
        record.setUint32(24, entry.size, true)
        record.setUint16(28, entry.name.length, true)
        record.setUint16(30, 9, true)
        record.setUint32(42, entry.offset, true)
        new Uint8Array(record.buffer).set(entry.name, 46)
        const extra = 46 + entry.name.length
        record.setUint16(extra, TIMESTAMP_EXTRA, true)
        record.setUint16(extra + 2, 5, true)
        record.setUint8(extra + 4, 1)
        record.setUint32(extra + 5, entry.unixSeconds, true)
        await emit(new Uint8Array(record.buffer))
      }
      const end = new DataView(new ArrayBuffer(22))
      end.setUint32(0, END_OF_CENTRAL, true)
      end.setUint16(8, entries.length, true)
      end.setUint16(10, entries.length, true)
      end.setUint32(12, offset - directoryStart, true)
      end.setUint32(16, directoryStart, true)
      await emit(new Uint8Array(end.buffer))
    },
  }
}

/**
 * A path inside the archive: forward slashes, no leading slash, no `.` or `..`, nothing a file
 * system reads as a separator or a drive. Never empty.
 */
export function archivePath(path: string): string {
  const parts = path
    .split(/[\\/]/)
    // eslint-disable-next-line no-control-regex
    .map((part) => part.replace(/[\u0000-\u001f:*?"<>|]/g, '').replace(/[. ]+$/, ''))
    .filter((part) => part !== '' && part !== '.' && part !== '..')
  return parts.length > 0 ? parts.join('/') : 'file'
}

/** [path], or `name (1).ext` and so on where [taken] holds it already. Compared without case. */
export function uniqueArchivePath(path: string, taken: Set<string>): string {
  if (!taken.has(path.toLowerCase())) {
    taken.add(path.toLowerCase())
    return path
  }
  const slash = path.lastIndexOf('/')
  const folder = slash >= 0 ? path.slice(0, slash + 1) : ''
  const file = path.slice(slash + 1)
  const dot = file.lastIndexOf('.')
  const base = dot > 0 ? file.slice(0, dot) : file
  const extension = dot > 0 ? file.slice(dot) : ''
  for (let n = 1; ; n++) {
    const candidate = `${folder}${base} (${n})${extension}`
    if (!taken.has(candidate.toLowerCase())) {
      taken.add(candidate.toLowerCase())
      return candidate
    }
  }
}

// ── Where the bytes go ──────────────────────────────────────────────────────────────────────────

interface WritableFileStream {
  write(data: BufferSource): Promise<void>
  close(): Promise<void>
  abort(): Promise<void>
}
type SaveFilePicker = (options?: { suggestedName?: string }) => Promise<{ createWritable(): Promise<WritableFileStream> }>

export interface SaveSink {
  /** `true`: straight to disk. `false`: held in memory until [close]. */
  readonly streamed: boolean
  write(chunk: ArrayBuffer): Promise<void>
  /** Publishes the file. */
  close(): Promise<void>
  /** Drops it. ⚠ Never [close] a partial file: it would look complete. */
  abort(): Promise<void>
}

/**
 * A place to save one file named [suggestedName], or `'cancelled'` when the user closed the
 * dialog.
 *
 * ⚠⚠ Call it FIRST in the click handler, before any other `await`: the picker needs the click's
 * transient activation, which a slow read would let expire.
 * ⚠⚠ A picker that exists but refuses is not a failure. Inside the apex the app is a cross-origin
 * iframe, where the spec forbids file pickers (SecurityError); that is the normal hosted flow,
 * and it gets the in-memory download like a browser with no picker at all.
 */
export async function openSaveSink(suggestedName: string): Promise<SaveSink | 'cancelled'> {
  const show = (window as unknown as { showSaveFilePicker?: SaveFilePicker }).showSaveFilePicker
  if (typeof show === 'function') {
    try {
      const handle = await show({ suggestedName })
      const writable = await handle.createWritable()
      return {
        streamed: true,
        write: (chunk) => writable.write(chunk),
        close: () => writable.close(),
        abort: () => writable.abort().catch(() => undefined),
      }
    } catch (error) {
      if (error instanceof DOMException && error.name === 'AbortError') return 'cancelled'
      console.warn(`openSaveSink: save picker refused (${String(error)}), using an in-memory download`)
    }
  }
  const chunks: ArrayBuffer[] = []
  return {
    streamed: false,
    write: async (chunk) => {
      chunks.push(chunk)
    },
    close: async () => {
      const blob = new Blob(chunks, { type: 'application/octet-stream' })
      // The blob has its own copy; two of them is one too many for a large archive.
      chunks.length = 0
      const url = URL.createObjectURL(blob)
      try {
        const a = document.createElement('a')
        a.href = url
        a.download = suggestedName
        a.rel = 'noopener'
        document.body.appendChild(a)
        a.click()
        a.remove()
      } finally {
        // After the click has handed the URL to the download manager.
        setTimeout(() => URL.revokeObjectURL(url), 0)
      }
    },
    abort: async () => {
      chunks.length = 0
    },
  }
}

// ── Several files, one archive ──────────────────────────────────────────────────────────────────

export interface ArchiveFile {
  /** The path inside the archive; a `/` makes a folder. */
  readonly name: string
  /** The file's own date, epoch millis; 0 when the row has none. */
  readonly modifiedMs: number
  /** Feeds the file's bytes to [write] in order. Throws when it cannot. */
  read(write: (chunk: ArrayBuffer) => Promise<void>): Promise<void>
}

export type ArchiveOutcome =
  // [failed] files were left out because they could not be opened; the archive holds the rest.
  | { readonly kind: 'saved'; readonly streamed: boolean; readonly saved: number; readonly failed: number }
  | { readonly kind: 'cancelled' }
  | { readonly kind: 'tooLarge' }
  | { readonly kind: 'failed' }

/**
 * Saves [files] as one zip named [zipName].
 *
 * - A file that cannot be read before its first byte is left out and counted; the rest still save.
 * - A write that fails ends the save, whichever byte it was: the sink is what broke, not the file.
 * - ⚠⚠ A file that fails part-way ends the whole save: its bytes are already in the stream, and
 *   an archive holding a truncated file that looks whole is worse than none.
 * - With every file failed there is no archive: `failed`.
 *
 * ⚠⚠ [list] runs AFTER the save dialog: the dialog needs the click's activation, and finding the
 * files (walking a folder) is the slow read that would let it expire. A [list] that throws ends
 * the save; it may throw [ArchiveTooLarge].
 */
export async function saveArchive(
  zipName: string,
  list: () => Promise<readonly ArchiveFile[]>,
  onProgress?: (done: number, total: number) => void,
): Promise<ArchiveOutcome> {
  const sink = await openSaveSink(zipName)
  if (sink === 'cancelled') return { kind: 'cancelled' }
  // Whether anything of the current file reached the sink, or was refused by it.
  const current = { touched: false }
  const zip = createZipWriter((chunk) => {
    current.touched = true
    return sink.write(chunk)
  })
  const taken = new Set<string>()
  let saved = 0
  let failed = 0
  try {
    const files = await list()
    for (const [index, file] of files.entries()) {
      onProgress?.(index, files.length)
      let entry: ZipEntryWriter | null = null
      current.touched = false
      const name = uniqueArchivePath(archivePath(file.name), taken)
      try {
        await file.read(async (chunk) => {
          // The header goes out with the first byte, so a file that never opens leaves no trace.
          entry ??= await zip.add(name, file.modifiedMs)
          await entry.write(chunk)
        })
        // An empty file has no first byte.
        entry ??= await zip.add(name, file.modifiedMs)
        await (entry as ZipEntryWriter).end()
        saved += 1
      } catch (error) {
        if (current.touched || error instanceof ArchiveTooLarge) throw error
        failed += 1
      }
    }
    onProgress?.(files.length, files.length)
    if (saved === 0) {
      await sink.abort()
      return { kind: 'failed' }
    }
    await zip.finish()
    await sink.close()
    return { kind: 'saved', streamed: sink.streamed, saved, failed }
  } catch (error) {
    await sink.abort()
    return error instanceof ArchiveTooLarge ? { kind: 'tooLarge' } : { kind: 'failed' }
  }
}
