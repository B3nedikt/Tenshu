package org.tenshu.inference.proxy.onnx

/**
 * Bytes `ImageIO` has no reader for — a HEIC's `ftyp` box — so a decode falls through to the platform
 * fallback. ⚠ Not the real HEIC of `:windows-helpers`' `HeicFixtures`: this module never depends on that
 * one (the fallback is injected), and these tests fake the fallback anyway.
 */
internal val HEIC_LIKE: ByteArray = byteArrayOf(0, 0, 0, 0x18) + "ftypheic".encodeToByteArray() + ByteArray(12)
