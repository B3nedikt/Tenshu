package org.tenshu.file.proxy.jvm

import app.tenshu.macos.ForeignSupport
import app.tenshu.macos.MacTextVision
import org.tenshu.file.proxy.OcrPiece
import org.tenshu.file.proxy.PageOcr

/**
 * [PageOcr] on macOS: Vision's text recogniser (`drive-content-search.md` CS5-D1), with its boxes
 * turned from Vision's normalised bottom-left frame into the page's pixels, top-left.
 *
 * ⚠ Bind it only where [isAvailable]: off macOS every [read] throws, which the PDF reader turns into
 * "not now" for every scan on every pass.
 */
object VisionPageOcr : PageOcr {

    /**
     * ⚠ FFM first: on a JDK without it (this module's tests run on 17) merely loading [MacTextVision]
     * throws an `Error`, so it is not touched until the runtime is known to have it.
     */
    val isAvailable: Boolean get() = ForeignSupport.isAvailable() && MacTextVision.isAvailable

    override val id: String = "vision${MacTextVision.REVISION}"

    override fun read(width: Int, height: Int, argb: IntArray): List<OcrPiece> =
        MacTextVision.recognize(width, height, argb).map { piece ->
            OcrPiece(
                text = piece.text,
                confidence = piece.confidence,
                left = piece.x * width,
                top = (1.0 - piece.y - piece.height) * height,
                width = piece.width * width,
                height = piece.height * height,
            )
        }
}
