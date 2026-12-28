package app.tenshu.mail.bench

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.tenshu.core.common.proxy.db.openSqliteObjectStore
import java.util.concurrent.Executors
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * **MR-0: the mailbox at a Takeout-sized mailbox, in-process on the JVM**
 * (`mail-mailbox-thread-index.md` §2.1). ⚠ Wall-clock, so it asserts nothing about time and is
 * **opt-in**, like `FilteredWindowFusionBenchmarkTest`:
 *
 * ```
 * TENSHU_MAIL_BENCH=10000,30000,100000 ./gradlew :mail-shared-logic:jvmTest \
 *     --tests app.tenshu.mail.bench.MailboxScaleBenchmarkTest
 * ```
 *
 * - `TENSHU_MAIL_BENCH_STORE` = `memory`, `sqlite` or both (default both). `sqlite` is the store
 *   Control binds on Android and desktop (`SqliteObjectStore` + `ReentrantLockDatabaseLock`).
 * - `TENSHU_MAIL_BENCH_RUNS` (default 3): each number is the first run and the median.
 * - `TENSHU_MAIL_BENCH_HEAP` (default `6g`): the test JVM's heap for the run.
 * - `TENSHU_MAIL_BENCH_LOG`: a file every line is also appended to as it is measured.
 *
 * Results print as `MAIL-BENCH` lines, then one table per store. ⚠⚠ **No IPC**: one process holds
 * Control and the repository. A device's numbers come from the runbook in §2.2.
 */
class MailboxScaleBenchmarkTest {

    @Test
    fun the_shape_is_the_size_asked_with_the_big_thread_newest_in_the_inbox() {
        val shape = MailboxShape.of(2_000)
        assertEquals(2_000, shape.messages.size)
        val big = shape.thread(shape.bigThreadId)
        assertEquals(40, big.size)
        assertEquals(shape.messages.maxOf { it.atEpochMs }, big.maxOf { it.atEpochMs })
        assertTrue(big.any { it.folder == "INBOX" } && big.any { it.folder == "SENT" })
        assertEquals(shape.messages.map { it.messageId }.toSet().size, 2_000)
        for (folder in listOf("INBOX", "SENT", "ARCHIVE", "SPAM", "TRASH") + shape.userFolders) {
            assertTrue(shape.messages.any { it.folder == folder }, folder)
        }
        assertTrue(shape.messages.any { !it.read } && shape.messages.any { it.labels.isNotEmpty() })
        assertEquals(MailboxShape.of(2_000).messages.map { it.messageId }, shape.messages.map { it.messageId }, "deterministic")
        // At every size the bench runs, the big thread is the newest: it is the Inbox's first row.
        for (size in listOf(10_000, 30_000, 100_000)) {
            val larger = MailboxShape.of(size)
            val newest = larger.messages.maxBy { it.atEpochMs }
            assertEquals(larger.bigThreadId, newest.threadId, "$size")
            assertEquals(size, larger.messages.size)
        }
        assertEquals("Thu, 01 Jan 1970 00:00:00 +0000", rfc5322Date(0))
        assertEquals("Thu, 17 Dec 2026 12:30:05 +0000", rfc5322Date(1_797_510_605_000))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun mailbox_at_takeout_size() {
        val sizes = System.getenv("TENSHU_MAIL_BENCH")?.split(',')?.mapNotNull { it.trim().toIntOrNull() } ?: return
        val stores = System.getenv("TENSHU_MAIL_BENCH_STORE")?.split(',')?.map { it.trim() }
            ?: listOf(MailboxScaleBench.MEMORY, MailboxScaleBench.SQLITE)
        val runs = System.getenv("TENSHU_MAIL_BENCH_RUNS")?.toIntOrNull() ?: 3
        // Lines as they come, for a run too long to wait on Gradle's report.
        val logFile = System.getenv("TENSHU_MAIL_BENCH_LOG")?.let { java.io.File(it) }
        val executor = Executors.newSingleThreadExecutor { Thread(it, "mail-bench-main").apply { isDaemon = true } }
        val main = executor.asCoroutineDispatcher()
        // The view model's scope is `Dispatchers.Main`: one thread of the harness's own stands for it.
        Dispatchers.setMain(main)
        val dir = createTempDirectory("mail-bench").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val bench = MailboxScaleBench(
                scope = scope,
                presenterContext = main,
                sqliteStore = { name, runScope -> openSqliteObjectStore(dir.resolve("$name.db").absolutePath, runScope) },
                runs = runs,
                timeoutMs = System.getenv("TENSHU_MAIL_BENCH_TIMEOUT_MS")?.toLongOrNull() ?: 600_000,
                gcMs = { java.lang.management.ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionTime.coerceAtLeast(0) } },
                log = { line -> println(line); logFile?.appendText(line + "\n") },
            )
            runBlocking {
                for (store in stores) for (size in sizes) bench.run(size, store)
            }
            println("MAIL-BENCH JVM ${System.getProperty("java.version")} on ${System.getProperty("os.arch")}, " +
                "${Runtime.getRuntime().availableProcessors()} cores, heap ${Runtime.getRuntime().maxMemory() / (1 shl 20)} MB")
            stores.forEach { store -> MailboxScaleBench.table(bench.results, store).let { println(it); logFile?.appendText(it + "\n") } }
        } finally {
            scope.cancel()
            Dispatchers.resetMain()
            executor.shutdownNow()
            dir.deleteRecursively()
        }
    }
}
