package org.tenshu.core.common.util

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Source-text audit: production code must access wall time via `context.clock()`,
 * never `kotlin.time.Clock.System.now()` directly. Catches regressions where a new
 * file imports the system clock instead of using the injected one.
 */
class NoDirectClockAccessTest {

    @Test
    fun `no production source under target modules reads Clock_System_now`() {
        val violators = mutableListOf<String>()
        SOURCE_ROOTS.forEach { root ->
            val rootFile = File(root)
            // ⚠ A missing root would be skipped and the audit would pass having read nothing.
            assertTrue(rootFile.isDirectory, "no source root $root (from ${File("").absolutePath}): a module moved")
            rootFile.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { it.name != "SystemClock.kt" }
                .forEach { f ->
                    val text = f.readText()
                    if ("Clock.System.now" in text || "import kotlin.time.Clock" in text) {
                        violators += f.path
                    }
                }
        }
        assertTrue(
            violators.isEmpty(),
            "Production code must access wall time via context.clock(); offenders:\n" +
                    violators.joinToString("\n")
        )
    }

    @Test
    fun `no production source has centisecond residue near time identifiers`() {
        val centisecondPattern = Regex("""(/\s*100\b|\*\s*100\b)""")
        val timeKeyword = Regex("""(?i)time|millis|instant|timestamp|lastModified|hlc|epoch""")
        val violators = mutableListOf<String>()
        SOURCE_ROOTS.forEach { root ->
            val rootFile = File(root)
            // ⚠ A missing root would be skipped and the audit would pass having read nothing.
            assertTrue(rootFile.isDirectory, "no source root $root (from ${File("").absolutePath}): a module moved")
            rootFile.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .forEach { f ->
                    f.readLines().forEachIndexed { idx, line ->
                        if (centisecondPattern.containsMatchIn(line) &&
                            timeKeyword.containsMatchIn(line)
                        ) {
                            violators += "${f.path}:${idx + 1}: $line"
                        }
                    }
                }
        }
        assertTrue(
            violators.isEmpty(),
            "Centisecond residue (* 100 / / 100 near time identifier):\n" +
                    violators.joinToString("\n")
        )
    }

    companion object {
        // Modules whose production code SystemTests will load. The injected
        // `Clock` invariant must hold across all of them; see
        // `docs/proposals/testing-system-tests.md` §6 phase 0.
        private val SOURCE_ROOTS = listOf(
            "../core/src/commonMain",
            "../core-common/src/commonMain",
            "../../services/file/file-service/src/commonMain",
            "../../services/file/file-service-common/src/commonMain",
            "../../services/file/file-service-client/src/commonMain",
            "../../services/file/file-service-proxy/src/commonMain",
            "../../services/identity/identity-service/src/commonMain",
            "../../services/identity/identity-service-common/src/commonMain",
            "../../services/identity/identity-service-client/src/commonMain",
            "../../services/identity/identity-service-proxy/src/commonMain",
            "../../services/notification/notification-service/src/commonMain",
            "../../services/notification/notification-service-common/src/commonMain",
            "../../services/notification/notification-service-client/src/commonMain",
            "../../services/notification/notification-service-proxy/src/commonMain",
            "../../services/sync/sync-service/src/commonMain",
            "../../services/sync/sync-service-common/src/commonMain",
            "../../services/sync/sync-service-client/src/commonMain",
            "../../services/sync/sync-service-proxy/src/commonMain"
        )
    }
}
