// Download for a selection (photos-app.md §46): one zip of the originals, each under its capture
// date, written as the bytes arrive. One photograph still saves as itself (`downloadOriginal`).
import { saveArchive, type ArchiveOutcome } from '@tenshu/app-kit/archive'
import type { Photo } from '@tenshu/sdk/photos'
import { pump } from './download'
import { previewPathOf } from './media'

export const PHOTOS_ARCHIVE_NAME = 'Tenshu Photos.zip'

export function downloadPhotos(photos: readonly Photo[]): Promise<ArchiveOutcome> {
  return saveArchive(PHOTOS_ARCHIVE_NAME, async () =>
    photos.map((photo) => ({
      name: photo.name,
      modifiedMs: photo.capturedAtMs,
      // ⚠⚠ ED-3: an edited photo hands out its rendition, never the original (photos-editing.md §12.4).
      read: (write: (chunk: ArrayBuffer) => Promise<void>) => pump(previewPathOf(photo), write),
    })),
  )
}
