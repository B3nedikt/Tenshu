package app.tenshu.ingest

import org.tenshu.core.common.util.wholeFileHashOfStream

/**
 * Fold a platform stream into the **same** whole-file hash `UploadFileImplementation` stamps on
 * `File.contentHash`, so an ingest-time skip compares like with like.
 *
 * ⚠⚠ This exists because the alternative is three platform implementations each folding their own
 * way, and the failure mode of getting it subtly wrong — a different chunk boundary, a missed
 * final partial chunk — is a hash that never matches anything. Nothing crashes; the duplicate
 * skip simply never fires, and the setting silently does nothing. One construction, three callers
 * that only have to supply bytes.
 *
 * ⚠ Here, not in an app: Drive's backup and Photos' *Add Photos* both ask the realm "do you hold
 * these bytes?", and neither app may link the other.
 *
 * [readChunk] fills [into] from the current position and returns how many bytes it wrote, or `-1`
 * at end of stream — the `InputStream.read` shape, expressed without a JVM type so iOS can use it.
 *
 * ⚠⚠ A short read is **not** end of stream, and this is where the first draft was wrong. A real
 * stream — notably one over an Android content provider — routinely returns fewer bytes than asked
 * for while more remain, so folding whatever one read returned would cut the chain at the wrong
 * boundary and produce a hash that matches nothing. Bytes are therefore accumulated into a full
 * chunk before folding, and only the final partial chunk is short. `PlatformContentHashTest`
 * dribbles a file out 64 bytes at a time precisely to hold this.
 *
 * ⚠ An empty file folds a **single empty chunk**, matching the emitter's `chunkCount >= 1` rule
 * for a 0-byte file. Folding nothing at all would give the `H_0` of a file with no content, which
 * is a different value from the one that is stored.
 */
fun foldContentHash(readChunk: (into: ByteArray) -> Int): String = wholeFileHashOfStream(readChunk = readChunk)
