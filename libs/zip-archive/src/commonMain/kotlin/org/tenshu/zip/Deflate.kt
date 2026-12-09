package org.tenshu.zip

/** Bytes → raw DEFLATE (no zlib wrapper), which [inflateRaw] reads back on every platform. */
typealias Deflate = (bytes: ByteArray) -> ByteArray

/**
 * This platform's own compressor, or `null` where none is bound (`drive-content-search.md` CS3-D7):
 * `java.util.zip` on the JVM and Android, the system zlib on Apple platforms, nothing in the browser.
 *
 * ⚠ Only the **decoder** has to run everywhere, and it does ([inflateRaw], in common code). An
 * encoder runs only where something publishes, and the platform's is the full DEFLATE (dynamic
 * Huffman codes), about a quarter smaller on kilobyte texts than a fixed-code one written here.
 * Two encoders may write different bytes for one input; every reader accepts both.
 */
expect val platformDeflate: Deflate?
