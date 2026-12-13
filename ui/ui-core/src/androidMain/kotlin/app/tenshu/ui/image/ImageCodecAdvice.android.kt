package app.tenshu.ui.image

/** Android's codecs are the system's own; there is nothing the user could install for one. */
actual suspend fun imageCodecAdvice(fileName: String): ImageCodecAdvice = ImageCodecAdvice.NONE
