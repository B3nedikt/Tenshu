package org.tenshu.core.paging

import androidx.paging.PagingConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.Interactor
import org.tenshu.core.InteractorProvider
import org.tenshu.core.common.PureOperationRunnerImplementation
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.createTestContext
import org.tenshu.core.common.impl.TStringDto
import org.tenshu.core.common.proxy.TraitResolverImpl
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.core.core.TContext
import org.tenshu.core.request.RequestObject
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An open keyset listing keeps the reader where they are when something changes
 * (`mail-mailbox-thread-index.md` §10.2).
 *
 * ⚠⚠ The change observer is `changes()`, and `changes()` is invalidation **by relation, not by
 * result**: Control signals a signal-only stream for any write to an array the chain reads, whether
 * or not the row is one the listing's view shows. Mail's Inbox reads the same `listings` array as
 * Spam, and Photos' feed walks the whole realm, so a reader there gets a reload for every write
 * anywhere in it. Each such reload used to build a **new** `Pager`, which starts at the head: mail
 * arriving in Spam took a reader 120 rows deep in the Inbox back to the newest 20.
 *
 * What these pin is the reader's place across a reload, not that no reload happens: a reload per
 * write is what `changes()` costs, and it is one page read at the reader's position, not one at
 * the head plus a walk back down. The writes here are to rows the view leaves out, so nothing the
 * reader sees may move.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KeysetListingKeepsItsPlaceTest {

    private lateinit var tContext: TContext

    @BeforeTest
    fun setUp() {
        val registry = createCoreTestRegistry()
        val resolverContext = createTestContext(schemaRegistry = registry)
        val resolver = TraitResolverImpl { resolverContext }
        val pureExecutor = PureOperationRunnerImplementation({ resolverContext }) {
            OperationImplementationFactory { _ -> null }
        }

        @Suppress("UNCHECKED_CAST")
        val interactorProvider = object : InteractorProvider {
            override suspend fun <T : Data?> getInteractor(ro: RequestObject): Interactor<T> =
                ro as Interactor<T>
        }

        tContext = createTestContext(
            schemaRegistry = registry,
            traitResolver = resolver,
            pureOperationRunner = pureExecutor,
            additionalComponents = mapOf(InteractorProvider.COMPONENT_ID to interactorProvider),
        )
    }

    /** Mail's shape: placeholders off, so a reload that starts at the head shrinks the list to 20. */
    @Test
    fun aWriteOutsideTheView_doesNotTakeAReaderBackToTheHead_withoutPlaceholders() = runTest {
        val feed = ObservedList(tContext, mailbox())
        val presenter = present(feed, PagingConfig(pageSize = PAGE, initialLoadSize = PAGE, enablePlaceholders = false))
        feed.confirmSubscribe()
        settle()

        val reading = scrollTo(presenter, DEPTH)
        val readsBefore = feed.reads.pages

        writeToSpam(feed)

        assertTrue(feed.reads.pages > readsBefore, "the write was signalled and the listing reloaded")
        assertTrue(
            reading in presenter.snapshot.value,
            "the row the reader was on ($reading) is still presented after a write to Spam; " +
                "presented instead: ${presenter.snapshot.value.firstOrNull()} … " +
                "${presenter.snapshot.value.lastOrNull()} (${presenter.snapshot.value.size} rows)",
        )
    }

    /** Photos' shape: placeholders and a total, so a reload at the head leaves the reader on grey. */
    @Test
    fun aWriteOutsideTheView_keepsTheReadersRowLoadedAtItsRank_withPlaceholders() = runTest {
        val feed = ObservedList(tContext, mailbox())
        val presenter = present(feed, seekablePagingConfig(pageSize = PAGE), totalCount = true)
        feed.confirmSubscribe()
        settle()

        val reading = scrollTo(presenter, DEPTH)
        val readsBefore = feed.reads.pages

        writeToSpam(feed)

        assertTrue(feed.reads.pages > readsBefore, "the write was signalled and the listing reloaded")
        assertEquals(
            reading, presenter.window.value.itemAt(DEPTH),
            "the row at the reader's rank is still loaded after a write to Spam",
        )
    }

    /** The other half: re-anchoring must not cost the reactivity it exists beside. */
    @Test
    fun aWriteInsideTheView_stillReachesAReaderAtTheHead() = runTest {
        val feed = ObservedList(tContext, mailbox())
        val presenter = present(feed, PagingConfig(pageSize = PAGE, initialLoadSize = PAGE, enablePlaceholders = false))
        feed.confirmSubscribe()
        settle()
        presenter.get(0)

        feed.rows.add(0, "20000:inbox-new")
        feed.signalWrite()
        settle()

        assertEquals("20000:inbox-new", presenter.snapshot.value.firstOrNull())
    }

    // ── after the reload, the list is exactly right ─────────────────────────────────────────
    //
    // ⚠⚠ Keeping the reader's row is half of it. The reload is a new generation of a list that
    // CHANGED, so every page read after it — the prepends above the reader above all — must agree
    // with it: a key carried over from the old generation (a rank, a tie skip) re-serves a row,
    // which Mail's `LazyColumn` keys by and throws on, or skips one. Each test reads the whole list
    // back, up to the head and down to the end, and compares it row for row.

    /** A row archived above a deep reader: the prepend must not re-serve the reload's first row. */
    @Test
    fun aRowLeavingAboveADeepReader_leavesTheListExact_noDuplicateNoGap() = runTest {
        val feed = ObservedList(tContext, mailbox())
        val presenter = present(feed, PagingConfig(pageSize = PAGE, initialLoadSize = PAGE, enablePlaceholders = false))
        feed.confirmSubscribe()
        settle()
        scrollTo(presenter, DEPTH)

        feed.rows.remove(inboxRows(feed)[DEPTH - 30])
        changed(feed)

        assertExact(feed, presenter)
    }

    /** New mail at the head while the reader is deep: the prepend must not skip the row above them. */
    @Test
    fun aRowArrivingAtTheHeadOfADeepReader_leavesTheListExact_noDuplicateNoGap() = runTest {
        val feed = ObservedList(tContext, mailbox())
        val presenter = present(feed, PagingConfig(pageSize = PAGE, initialLoadSize = PAGE, enablePlaceholders = false))
        feed.confirmSubscribe()
        settle()
        scrollTo(presenter, DEPTH)

        feed.rows.add(0, "20000:inbox-new")
        changed(feed)

        assertExact(feed, presenter)
    }

    /**
     * The last row of the page above the reader's leaves (a reply moves it to the head, or it is
     * archived). A refresh that re-opens below that row's key, skipping the rows tied at it, now
     * skips its neighbour instead.
     */
    @Test
    fun theBoundaryRowAboveTheReaderLeaving_dropsNoNeighbour() = runTest {
        val feed = ObservedList(tContext, mailbox())
        val presenter = present(feed, PagingConfig(pageSize = PAGE, initialLoadSize = PAGE, enablePlaceholders = false))
        feed.confirmSubscribe()
        settle()
        scrollTo(presenter, DEPTH)

        // A reply moves the last row of the page above the reader's to the head. ⚠ Archiving it alone
        // is not enough to see the defect: a positional prepend from the old rank then re-reads the
        // skipped neighbour by accident.
        val boundary = inboxRows(feed)[DEPTH - 1]
        feed.rows.remove(boundary)
        feed.rows.add(0, "20000:" + boundary.substringAfter(':'))
        changed(feed)

        assertExact(feed, presenter)
    }

    /** A tie run at the page boundary above the reader gains a member: the old tie skip is now one short. */
    @Test
    fun aTieRunAtTheBoundaryGainingAMember_leavesTheListExact() = runTest {
        // 200 rows, newest first; rows 115..124 share one key, so a page boundary (at 120) cuts the run.
        val rows = (0 until 200).map { i ->
            val key = when {
                i < 115 -> 10_000L - i
                i <= 124 -> 9_000L
                else -> 8_000L - i
            }
            "$key:inbox$i"
        }.toMutableList()
        val feed = ObservedList(tContext, rows)
        val presenter = present(feed, PagingConfig(pageSize = PAGE, initialLoadSize = PAGE, enablePlaceholders = false))
        feed.confirmSubscribe()
        settle()
        scrollTo(presenter, DEPTH + 5)

        // A row from higher up takes the run's value (its conversation's time moved) and joins it.
        // ⚠ A brand-new tied row alone is masked on the old code: the positional prepend from the
        // old rank happens to land exactly. A member that LEAVES a place above the run is not.
        val joiner = feed.rows.removeAt(50)
        feed.rows.add(115, "9000:" + joiner.substringAfter(':'))
        changed(feed)

        assertExact(feed, presenter)
    }

    /**
     * Photos: a bulk delete leaves the list shorter than the reader's old rank. The reload must not
     * re-open past the end — that reports the old rank as rows before, and the grid and the scrubber
     * stay longer than the list.
     */
    @Test
    fun aBulkDeletePastTheReader_leavesTheCountAndRanksRight_withPlaceholders() = runTest {
        val feed = ObservedList(tContext, mailbox())
        val presenter = present(feed, seekablePagingConfig(pageSize = PAGE), totalCount = true)
        feed.confirmSubscribe()
        settle()
        scrollTo(presenter, 180)

        val keep = inboxRows(feed).take(50).toSet()
        feed.rows.retainAll { it in keep }
        changed(feed)

        val window = presenter.window.value
        assertEquals(50, window.size, "the list is as long as what is left")
        assertTrue(window.items.isNotEmpty(), "and the reload served rows, not an empty page past the end")
        window.items.forEachIndexed { i, row ->
            assertEquals(keep.toList()[window.placeholdersBefore + i], row, "row at rank ${window.placeholdersBefore + i}")
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────

    /**
     * ⚠ By the clock, not `advanceUntilIdle`: the listing is collected in `backgroundScope`, and
     * `TestScope.advanceUntilIdle` does not run background work, so it would load nothing.
     */
    private fun TestScope.settle() {
        advanceTimeBy(1_000)
        runCurrent()
    }

    /** Reads down the list the way a scrolling UI does, one access at a time; the row at [index]. */
    private fun TestScope.scrollTo(presenter: TenshuPagingPresenter<String>, index: Int): String {
        var i = 0
        while (i <= index) {
            presenter.get(i)
            settle()
            i++
        }
        val row = presenter.get(index)
        settle()
        return checkNotNull(row) { "row $index was never loaded (size ${presenter.size})" }
    }

    private fun TestScope.changed(feed: ObservedList) {
        feed.signalWrite()
        settle() // past the observer's debounce
    }

    private fun inboxRows(feed: ObservedList): List<String> = feed.rows.filter(::inInbox)

    /**
     * Reads the presented list back up to the head and down to the end, one access at a time, and
     * compares it row for row with the view as it now stands.
     */
    private fun TestScope.assertExact(feed: ObservedList, presenter: TenshuPagingPresenter<String>) {
        repeat(MAX_PAGES) {
            presenter.get(0)
            settle()
        }
        repeat(MAX_PAGES) {
            presenter.get(presenter.size - 1)
            settle()
        }
        val presented = presenter.snapshot.value
        val duplicates = presented.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
        assertTrue(duplicates.isEmpty(), "rows presented twice (a LazyColumn keyed by row throws): $duplicates")
        val expected = inboxRows(feed)
        assertEquals(
            expected, presented,
            "missing: ${expected - presented.toSet()}; unexpected: ${presented - expected.toSet()}",
        )
    }

    private fun TestScope.writeToSpam(feed: ObservedList) {
        feed.rows.add(0, "20000:spam-new")
        feed.signalWrite()
        settle() // past the observer's debounce
    }

    private fun TestScope.present(
        feed: ObservedList,
        config: PagingConfig,
        totalCount: Boolean = false,
    ): TenshuPagingPresenter<String> {
        val presenter = TenshuPagingPresenter<String>(
            backgroundScope,
            mainContext = StandardTestDispatcher(testScheduler),
        )
        presenter.collect(
            feed.keysetPagingSource(
                mapper = { (it as TStringDto).get() },
                cursorOf = { (it as TStringDto).get().substringBefore(':').toLong() },
                pagingConfig = config,
                totalCount = if (totalCount) ({ feed.rows.count(::inInbox) }) else null,
                window = { root, cursor ->
                    (root as ObservedList)
                        .whereRow(::inInbox)
                        .where { key -> cursor == null || key <= cursor }
                },
                projection = { it },
            ),
        )
        runCurrent()
        return presenter
    }

    /** 200 Inbox rows, newest first, with Spam rows between them that the Inbox view leaves out. */
    private fun mailbox(): MutableList<String> =
        (1..200).flatMap { i ->
            val inbox = "${10_000L - 2 * i}:inbox$i"
            if (i % 3 == 0) listOf(inbox, "${10_000L - 2 * i - 1}:spam$i") else listOf(inbox)
        }.toMutableList()

    private fun inInbox(row: String) = ":inbox" in row

    private companion object {
        const val PAGE = 20
        const val DEPTH = 120
        const val MAX_PAGES = 15
    }
}
