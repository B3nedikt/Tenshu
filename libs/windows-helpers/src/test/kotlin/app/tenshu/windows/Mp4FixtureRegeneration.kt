package app.tenshu.windows

import org.junit.Assume.assumeTrue
import kotlin.test.Test

/**
 * Rewrites [Mp4Fixtures]' videos with [Mp4FixtureWriter] — only when `TENSHU_WRITE_MP4_FIXTURES`
 * names the directory to write them to (the module's `src/testFixtures/resources/app/tenshu/windows`),
 * and only on Windows; every other run skips. The HEVC one needs an HEVC encoder (the Store's *HEVC
 * Video Extensions* or the GPU's), and is left out where there is none.
 */
class Mp4FixtureRegeneration {

    @Test
    fun regenerate() {
        val directory = System.getenv("TENSHU_WRITE_MP4_FIXTURES")
        assumeTrue("set TENSHU_WRITE_MP4_FIXTURES to regenerate the MP4 fixtures", !directory.isNullOrBlank())
        assumeTrue("needs Media Foundation", MfVideoFrameExtractor.isAvailable())
        Mp4FixtureWriter.write(java.io.File(directory, Mp4Fixtures.H264_NAME), Mp4FixtureWriter.H264)
        runCatching { Mp4FixtureWriter.write(java.io.File(directory, Mp4Fixtures.HEVC_NAME), Mp4FixtureWriter.HEVC) }
            .onFailure { println("No HEVC fixture written: $it") }
    }
}
