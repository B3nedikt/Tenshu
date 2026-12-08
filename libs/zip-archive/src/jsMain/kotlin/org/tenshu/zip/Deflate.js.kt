package org.tenshu.zip

/** The browser publishes no extracted text, and its `CompressionStream` is asynchronous. */
actual val platformDeflate: Deflate? = null
