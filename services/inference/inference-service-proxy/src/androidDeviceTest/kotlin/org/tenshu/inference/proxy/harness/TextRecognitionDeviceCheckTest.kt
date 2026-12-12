package org.tenshu.inference.proxy.harness

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.Debug
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tenshu.inference.proxy.onnx.OnnxTextRecogniser
import org.tenshu.inference.proxy.onnx.TextDetection
import org.tenshu.inference.proxy.onnx.TextRecognitionFiles
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * The text model on Android's ONNX Runtime (`drive-content-search.md` §26.3, §26.7): that it reads a
 * drawn page, and its seconds and peak memory at the phone's detector cap and at desktop's. ⚠ On an
 * emulator the figures are the host's (§15.1) and must not be quoted; only a real phone's may.
 *
 * Peak memory is sampled every 5 ms while a page is read, as the process's resident set (`VmRSS`)
 * and the native heap, each above what it was just before that engine's first read.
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
    fun theModelReadsADrawnPage_andWhatItCosts() {
        val root = InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)
        val names = listOf("detector.onnx", "recogniser.onnx", "dictionary.txt").map { File(root, "ppocr-v5-mobile-latin.$it") }
        if (names.any { !it.isFile }) {
            println("CS-5c: skipped, no model under $root")
            return
        }
        val files = TextRecognitionFiles(names[0].absolutePath, names[1].absolutePath, names[2].absolutePath)
        println("CS-5c: ${if (DeviceMeasurement.isEmulator()) "EMULATOR (host figures, never quote)" else "device"} ${Build.MANUFACTURER} ${Build.MODEL} / ${Build.SOC_MODEL} / sdk ${Build.VERSION.SDK_INT} / ${Runtime.getRuntime().availableProcessors()} cores")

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

        for (cap in listOf(TextDetection.MAX_SIDE_PHONE, TextDetection.MAX_SIDE)) {
            val recogniser = OnnxTextRecogniser(locate = { files }, maxDetectorSide = cap)
            System.gc()
            val rssBefore = rssBytes()
            val heapBefore = Debug.getNativeHeapAllocatedSize()
            val timings = mutableListOf<Long>()
            var peakRss = 0L
            var peakHeap = 0L
            var read = ""
            repeat(RUNS) {
                val sampled = sampling { recogniser.read(width, height, argb) }
                timings += sampled.millis
                peakRss = maxOf(peakRss, sampled.peakRss)
                peakHeap = maxOf(peakHeap, sampled.peakHeap)
                read = sampled.result.joinToString(" | ") { it.text }
                for (line in lines) {
                    assertTrue("cap $cap missed \"$line\" in: $read", sampled.result.any { it.text.replace(" ", "") == line.replace(" ", "") })
                }
            }
            val warm = timings.drop(1).sorted()
            println(
                "CS-5c: cap $cap: cold ${timings.first()} ms, warm median ${warm[warm.size / 2]} ms (${warm.joinToString()}), " +
                    "peak RSS +${(peakRss - rssBefore) shr 20} MiB, peak native heap +${(peakHeap - heapBefore) shr 20} MiB",
            )
            println("CS-5c: cap $cap read: $read")
        }
    }

    private class Sampled<T>(val result: T, val millis: Long, val peakRss: Long, val peakHeap: Long)

    private fun <T> sampling(work: () -> T): Sampled<T> {
        val running = AtomicBoolean(true)
        val peakRss = AtomicLong(rssBytes())
        val peakHeap = AtomicLong(Debug.getNativeHeapAllocatedSize())
        val sampler = Thread {
            while (running.get()) {
                peakRss.accumulateAndGet(rssBytes(), ::maxOf)
                peakHeap.accumulateAndGet(Debug.getNativeHeapAllocatedSize(), ::maxOf)
                // wall-clock: the sampling interval of a measurement of real time and memory, never a wait for an outcome.
                Thread.sleep(5)
            }
        }.apply { start() }
        val started = System.nanoTime()
        val result = try {
            work()
        } finally {
            running.set(false)
            sampler.join()
        }
        return Sampled(result, (System.nanoTime() - started) / 1_000_000, peakRss.get(), peakHeap.get())
    }

    /** This process's resident set, from `/proc/self/status`. */
    private fun rssBytes(): Long =
        File("/proc/self/status").readLines().first { it.startsWith("VmRSS:") }
            .substringAfter(':').trim().substringBefore(' ').toLong() * 1024

    private companion object {
        /** One cold read, then warm ones: an index pass reads many pages on one open engine. */
        const val RUNS = 6
    }
}
