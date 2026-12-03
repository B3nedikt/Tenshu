package org.tenshu.inference.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.collection.list.filter
import org.tenshu.core.collection.list.getAll
import org.tenshu.core.collection.list.maxOf
import org.tenshu.core.collection.list.sortBy
import org.tenshu.core.collection.list.sortByDescending
import org.tenshu.core.collection.list.sumOf
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.proxy.LocalTaskExecutor
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.contains
import org.tenshu.core.entity.Entity
import org.tenshu.core.equalTo
import org.tenshu.core.getOrNull
import org.tenshu.core.money.Amount
import org.tenshu.core.money.CurrencyCode
import org.tenshu.core.number.TInteger
import org.tenshu.core.resolve
import org.tenshu.inference.AmountMention
import org.tenshu.inference.InferenceService
import org.tenshu.inference.client.inferenceServiceClientModule
import org.tenshu.inference.common.inferenceServiceCommonModule
import org.tenshu.preference.common.preferenceServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * `AmountMention` rows (`core-chain-aggregates.md` A2) read through the inference service's
 * relation with the chain DSL — what A4's lowering will do: a filter on the line, a filter on the
 * nested currency, and a sum of the nested minor units.
 *
 * ⚠ Nothing writes mentions yet (A3). These rows are saved by hand, as the document pass will.
 */
class AmountMentionTest {

    private fun proxy(): TestProxy = TestProxy(
        schemaRegistry = createCoreTestRegistry().apply {
            registerConfig(preferenceServiceCommonModule)
            registerConfig(inferenceServiceCommonModule)
            registerConfig(inferenceServiceClientModule)
        },
    )

    private fun service(proxy: TestProxy): InferenceService {
        val executor = LocalTaskExecutor(proxy.executionContext)
        return TenshuEnvironment(
            taskExecutor = executor,
            schemaRegistry = proxy.schemaRegistry,
            requestChainFactory = { context -> LocalRequestChain(executor, context) },
            tContext = proxy.tContext,
        ).getService(InferenceService.ID)
    }

    private fun TestProxy.mention(
        contentId: String,
        position: Int,
        line: String,
        minor: Long,
        currency: String?,
        producedBy: String = "rules/1",
    ) {
        executionContext.saveData(
            Entity.create<AmountMention>(
                context = tContext,
                composite = AmountMention.create(
                    context = tContext,
                    contentId = contentId,
                    amount = Amount.create(tContext, minor, currency?.let { CurrencyCode.create(tContext, it) }),
                    position = position,
                    line = line,
                    role = null,
                    producedBy = producedBy,
                ),
            ),
        )
    }

    /** Two receipts with marmalade on them, one without, and a line in dollars of unknown kind. */
    private fun TestProxy.receipts() {
        mention("c-rewe", 10, "Marmalade 250g  2,49 EUR", 249, "EUR")
        mention("c-rewe", 40, "Bread  1,99 EUR", 199, "EUR")
        mention("c-rewe", 70, "Total  4,48 EUR", 448, "EUR")
        mention("c-edeka", 12, "marmalade, orange  3,10 EUR", 310, "EUR")
        mention("c-trip", 5, "marmalade jar \$4.00", 400, null)
    }

    @Test
    fun theSumOfAQuestionsLines_perCurrency_isWhatA4WillAsk() = runTest {
        val proxy = proxy().apply { receipts() }

        val eur = service(proxy).amountMentions
            .filter<AmountMention> { line.contains("marmalade", ignoreCase = true) }
            .filter<AmountMention> { amount.currency!! equalTo "EUR" }
            .sumOf { amount.minor }
            .resolve()

        // 249 + 310. ⚠ Not the dollar line: its currency is unknown, so it is in no currency's total.
        assertEquals(559L, assertIs<TInteger>(success(eur)).get())
    }

    /**
     * ⚠⚠ The key on the way to `currency` is absent on one row: `maxOf` skips it rather than failing
     * or treating it as a value — the selector-path case A1 could not test (§4.1).
     */
    @Test
    fun aMentionWithNoCurrency_isSkippedByAKeyThatReadsIt() = runTest {
        val proxy = proxy().apply { mention("c-trip", 5, "marmalade jar \$4.00", 400, null) }
        val mentions = service(proxy).amountMentions

        assertEquals(null, success(mentions.maxOf { amount.currency!! }.resolve()))

        // ⚠ And a present one is still read: a key read that returned nothing for every row would
        // pass the line above.
        proxy.mention("c-rewe", 10, "Marmalade 2,49 EUR", 249, "EUR")
        assertEquals("EUR", assertIs<TString>(success(mentions.maxOf { amount.currency!! }.resolve())).get())
    }

    /**
     * ⚠ The engine change's behaviour change: `sortBy` over a key that meets an absent optional field
     * used to fail the read. It now orders the row as a missing key: last ascending, first descending.
     */
    @Test
    fun sortingByAnOptionalField_putsTheRowWithoutItLast_ascending_andFirst_descending() = runTest {
        val proxy = proxy().apply {
            mention("c-trip", 5, "no currency", 400, null)
            mention("c-a", 1, "in euros", 100, "EUR")
            mention("c-b", 2, "in dollars", 200, "USD")
        }
        val mentions = service(proxy).amountMentions

        suspend fun lines(descending: Boolean) =
            (if (descending) mentions.sortByDescending { amount.currency!! } else mentions.sortBy { amount.currency!! })
                .getAll().getOrNull()?.toList().orEmpty().map { (it as AmountMention).line.get() }

        assertEquals(listOf("in euros", "in dollars", "no currency"), lines(descending = false))
        assertEquals(listOf("no currency", "in dollars", "in euros"), lines(descending = true))
    }

    @Test
    fun theSameExtractorFindingTheSameAmountAgain_replacesItsRow_neverAddsOne() = runTest {
        val proxy = proxy().apply {
            mention("c-rewe", 10, "Marmalade 2,49 EUR", 249, "EUR")
            mention("c-rewe", 10, "Marmalade 2,49 EUR", 249, "EUR")
            mention("c-rewe", 10, "Marmalade 2,49 EUR", 249, "EUR", producedBy = "rules/2")
        }

        val keys = service(proxy).amountMentions.getAll().getOrNull()?.toList().orEmpty()
            .map { (it as AmountMention).mentionKey.get() }
            .sorted()

        // One row per (content, producer, position): a re-extraction folds, a new producer adds.
        assertEquals(listOf("c-rewe/rules/1/10", "c-rewe/rules/2/10"), keys)
    }

    @Test
    fun aLongLine_isCutToTheCap_byTheType() = runTest {
        val proxy = proxy().apply { mention("c-x", 0, "x".repeat(500), 1, "EUR") }

        val row = service(proxy).amountMentions.getAll().getOrNull()?.toList().orEmpty().single()

        assertEquals(AmountMention.MAX_LINE_CHARS, (row as AmountMention).line.get().length)
    }

    @Test
    fun aLineIsTextTheUserCanFilterOn_andTheCurrencyIsAString() = runTest {
        val proxy = proxy().apply { receipts() }

        val lines = service(proxy).amountMentions
            .filter<AmountMention> { amount.currency!! equalTo "EUR" }
            .filter<AmountMention> { line.contains("total", ignoreCase = true) }
            .getAll().getOrNull()?.toList().orEmpty()
            .map { (it as AmountMention).line.get() }

        assertEquals(listOf("Total  4,48 EUR"), lines)
    }
}

private fun success(result: TResult<*>): org.tenshu.core.Data? = when (result) {
    is TResult.Success<*> -> result.value
    is TResult.Failure<*> -> throw AssertionError("expected a success, got ${result.error.schema.id.get()}: ${result.error}")
    else -> throw AssertionError("unexpected $result")
}
