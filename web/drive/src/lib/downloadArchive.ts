// Download for a folder or for several files: one zip, written as the bytes arrive
// (`drive-web-download.md`). A folder keeps its tree and every file its own "Modified" date.
//
// The row menu's and the selection bar's Download come here whenever there is more than one file
// to save or a folder among them; one plain file still goes through `downloadFile`.
import { ArchiveTooLarge, fitsOneArchive, saveArchive, type ArchiveFile } from '@tenshu/app-kit/archive'
import type { File } from '@tenshu/sdk/files'
import i18n from '../i18n'
import { basename } from './paths'
import { closeContentStream, getData, listFiles, openContentStream, readContentRange } from './proxy'
import { STREAM_RESPONSE_WINDOW } from './streamProtocol'

/** Resolves null when saved or cancelled, else a sentence to show. */
export async function downloadArchive(entries: readonly File[], zipName: string): Promise<string | null> {
  const outcome = await saveArchive(zipName, () => plan(entries))
  switch (outcome.kind) {
    case 'cancelled':
      return null
    case 'saved':
      // ⚠ Both numbers: an archive with files missing must not read as the whole thing.
      return outcome.failed > 0 ? i18n.t('download.archivePartial', { saved: outcome.saved, failed: outcome.failed }) : null
    case 'tooLarge':
      return i18n.t('download.archiveTooLarge')
    case 'failed':
      return i18n.t('download.archiveFailed')
  }
}

/** The name of the zip for [entries]: the one folder's own name, else the app's. */
export function archiveName(entries: readonly File[]): string {
  const only = entries.length === 1 ? entries[0] : undefined
  return `${only?.isFolder ? basename(only.path) : 'Tenshu Drive'}.zip`
}

// Every file under the chosen rows. A folder keeps its own name as the first segment, so two
// chosen folders do not pour into one.
// ⚠⚠ A folder that could not be read is not an empty folder, and an archive missing a subtree
// would look complete. The list op answers a failed read with no rows, never a rejection, so the
// row's own count is the check: a folder that says it holds something and lists nothing ends the
// download. ⚠ A folder holding only empty folders counts 0 either way and is not caught.
async function plan(entries: readonly File[]): Promise<readonly ArchiveFile[]> {
  const files: ArchiveFile[] = []
  let bytes = 0
  let nameBytes = 0
  const utf8 = new TextEncoder()
  async function walk(row: File, into: string) {
    const name = into + basename(row.path)
    if (!row.isFolder) {
      bytes += row.size
      nameBytes += utf8.encode(name).length
      files.push({ name, modifiedMs: row.lastModified, read: (write) => pump(row.path, write) })
      return
    }
    const children = await listFiles(row.path)
    if (children.length === 0 && row.itemCount > 0) throw new Error(`unlisted folder ${row.path}`)
    for (const child of children) await walk(child, `${name}/`)
  }
  for (const entry of entries) await walk(entry, '')
  if (!fitsOneArchive(files.length, bytes, nameBytes)) throw new ArchiveTooLarge()
  return files
}

// One file's bytes, a window at a time. A file with no stream (not synced yet) is read whole,
// which is the only form it has.
async function pump(path: string, write: (chunk: ArrayBuffer) => Promise<void>): Promise<void> {
  const stream = await openContentStream(path)
  if (!stream.ok) {
    const read = await getData(path)
    if (!read.ok || !read.bytes) throw new Error(`no bytes for ${path}`)
    await write(detach(read.bytes))
    return
  }
  try {
    let written = 0
    // Bounded by the stream's own size. ⚠ A short stream throws: this file is already part-way
    // into the archive, and the archive must not be published with it truncated.
    while (written < stream.totalSize) {
      const want = Math.min(STREAM_RESPONSE_WINDOW, stream.totalSize - written)
      const read = await readContentRange(stream.handle, written, want)
      if (!read.ok || !read.bytes || read.bytes.length === 0) throw new Error(`short read for ${path}`)
      await write(detach(read.bytes))
      written += read.bytes.length
    }
  } finally {
    await closeContentStream(stream.handle).catch(() => undefined)
  }
}

// Out of the Kotlin/JS heap's shared buffer before the bytes are handed on.
function detach(bytes: Int8Array): ArrayBuffer {
  const copy = new Uint8Array(bytes.length)
  copy.set(bytes)
  return copy.buffer
}
