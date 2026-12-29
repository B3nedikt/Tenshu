package app.tenshu.drive.data

import app.tenshu.ingest.foldContentHash

/**
 * The whole-file hash `UploadFileImplementation` stamps on `File.contentHash`, folded from a platform
 * stream. The construction is [foldContentHash]'s; this is Drive's name for it.
 */
fun foldPlatformContentHash(readChunk: (into: ByteArray) -> Int): String = foldContentHash(readChunk)
