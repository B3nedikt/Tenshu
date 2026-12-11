package org.tenshu.inference.proxy.harness

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Debug
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith
import org.tenshu.inference.proxy.onnx.OnnxTextRecogniser
import org.tenshu.inference.proxy.onnx.TextDetection
import org.tenshu.inference.proxy.onnx.TextRecognitionFiles
import java.io.File
import org.junit.Assert.assertTrue

/**
 * The text model on Android's ONNX Runtime, at the phone's detector cap (`drive-content-search.md`
 * §26.7): that it loads and reads a drawn page at all. ⚠ A check, not a measurement: it prints its
 * seconds and native memory, and on an emulator those are the host's (§15.1), so only a real phone's
 * may be quoted (§26.3).
 *
 * ⚠⚠ **Not a gate**: it skips, with a printed reason, when the model is not pushed. Run it as
 * [DeviceMeasurementTest] says, with the three side-load files instead of the photos:
 * ```
 * P=/sdcard/Android/data/org.tenshu.inference.proxy.test/files
 * adb push ppocr-v5-mobile-latin.{detector.onnx,recogniser.onnx,dictionary.txt} $P/
 * adb shell am instrument -w -e class org.tenshu.inference.proxy.harness.TextRecognitionDeviceCheckTest \
 *   org.tenshu.inference.proxy.test/androidx.test.runner.AndroidJUnitRunner
 * adb logcat -d | grep CS-5c
 * ```
 */
@RunWith(AndroidJUnit4::class)
class TextRecognitionDeviceCheckTest {

    @Test
    fun theModelReadsADrawnPageAtThePhonesCap() {
        val root = InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)
        val names = listOf("detector.onnx", "recogniser.onnx", "dictionary.txt").map { File(root, "ppocr-v5-mobile-latin.$it") }
        if (names.any { !it.isFile }) {
            println("CS-5c: skipped, no model under $root")
            return
        }
        val files = TextRecognitionFiles(names[0].absolutePath, names[1].absolutePath, names[2].absolutePath)
        val recogniser = OnnxTextRecogniser(locate = { files }, maxDetectorSide = TextDetection.MAX_SIDE_PHONE)

        // An A4 page at 200 dpi, as the PDF reader renders one, with a receipt's lines on it.
        val width = 1652
        val height = 2338
        val lines = listOf("Grocery Market", "Bread 2.49", "Coffee beans 11.90", "TOTAL 14.39 EUR")
        val page = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(page).apply {
            drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 48f; typeface = Typeface.SANS_SERIF }
            lines.forEachIndexed { i, line -> drawText(line, 200f, 300f + 90f * i, paint) }
        }
        val argb = IntArray(width * height).also { page.getPixels(it, 0, width, 0, 0, width, height) }
        page.recycle()

        val before = Debug.getNativeHeapAllocatedSize()
        val started = System.nanoTime()
        val pieces = recogniser.read(width, height, argb)
        val millis = (System.nanoTime() - started) / 1_000_000
        val read = pieces.joinToString(" | ") { it.text }
        println("CS-5c: ${if (DeviceMeasurement.isEmulator()) "EMULATOR (host figures)" else "device"}: ${millis} ms, native heap +${(Debug.getNativeHeapAllocatedSize() - before) shr 20} MiB after, revision ${recogniser.revision()}")
        println("CS-5c: read: $read")
        for (line in lines) assertTrue("missed \"$line\" in: $read", pieces.any { it.text.replace(" ", "") == line.replace(" ", "") })
    }
}
