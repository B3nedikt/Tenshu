package app.tenshu.drive.ui.common

/**
 * The bytes of a viewer's private file (`FilePreviewViewModel`'s store), or `null` if it can't be read into memory.
 * The image viewer decodes from it.
 */
expect fun readPreviewFile(filePath: String): ByteArray?
