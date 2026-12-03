package org.tenshu.core.common.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.InvalidParameter
import org.tenshu.core.Maybe
import org.tenshu.core.TString
import org.tenshu.core.TenshuException
import org.tenshu.core.collection.list.ExtremumOf
import org.tenshu.core.collection.list.SimpleTList
import org.tenshu.core.collection.list.SumOf
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toTList
import org.tenshu.core.common.SyntheticTestData
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.impl.TIntegerDto
import org.tenshu.core.common.module.tModule
import org.tenshu.core.common.module.valueProperty
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.number.TInteger
import org.tenshu.core.relation.StaticPropertyRelation
import org.tenshu.core.relation.valueProperty
import org.tenshu.core.request.RequestObject
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.toType
import org.tenshu.core.toTBoolean
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The aggregate engine (`core-chain-aggregates.md` A1), driven as [SortByOperationTest] drives
 * `sortBy`: a recorded selector callstack or a property handle, over an in-memory list and over
 * rows read back out of the store in both read shapes.
 *
 * ⚠ Every list is inserted in an order that is neither ascending nor descending, so a min or max
 * that returned the first or last element instead of the extreme one fails.
 */
class AggregateOperationTest {

    private lateinit var testProxy: TestProxy

    private val sizeProp = valueProperty<TInteger>("test/synthetic/aggregateSizeProp", TInteger.Schema)

    @BeforeTest
    fun setup() {
        val registry = createSyntheticTestRegistry()
        registry.registerConfig(
            tModule {
                valueProperty(fromId = SyntheticTestData.ID, property = sizeProp) { TIntegerDto(it as Long) }
            }
        )
        testProxy = TestProxy(schemaRegistry = registry)
    }

    // ── sumOf ──────────────────────────────────────────────────────────────────

    @Test
    fun sumsASelectedIntegerKey() = runTest {
        assertEquals(60L, sum(inMemory("A" to 30L, "B" to 10L, "C" to 20L), selector { value }))
    }

    @Test
    fun anEmptyListSumsToZero() = runTest {
        assertEquals(0L, sum(inMemory(), selector { value }))
    }

    @Test
    fun sumsAPropertyHandle_overBothStoredReadShapes() = runTest {
        // ⚠ `isEntity = false` is the ordinary case (`root.files`): rows come back without their
        // properties, and a key read that only looked at the row found nothing (SortByOperationTest).
        for (isEntity in listOf(false, true)) {
            val ref = stored(SIZED, isEntity, "test/sum-$isEntity")
            assertEquals(100L, sum(ref, propertyKey()), "isEntity=$isEntity")
        }
    }

    /**
     * ⚠ For a sum, skipping an absent key and adding 0 give the same total, so this pins only that
     * an absent key does not fail the sum. Skip-not-zero is pinned where it shows: [minAndMaxOfAPropertyHandle_skipAbsentKeys_overBothReadShapes].
     */
    @Test
    fun anElementWithoutTheKey_doesNotFailTheSum() = runTest {
        val ref = stored(listOf("bare" to null, "keyed" to 5L, "other" to 7L), isEntity = false, "test/sum-partial")
        assertEquals(12L, sum(ref, propertyKey()))
        // …and a list where no element has the key is still a sum, of nothing: 0.
        val none = stored(listOf("bare" to null), isEntity = false, "test/sum-none")
        assertEquals(0L, sum(none, propertyKey()))
    }

    @Test
    fun overflow_failsTyped_neverWraps() = runTest {
        val failure = assertFailsWith<TenshuException> {
            sum(inMemory("A" to Long.MAX_VALUE, "B" to 1L), selector { value })
        }
        val error = assertIs<InvalidParameter>(failure.error)
        assertEquals(InvalidParameter.Reasons.OUT_OF_RANGE, error.reason.get())
        assertEquals(SumOf.Params.SELECTOR, error.name.get())
    }

    @Test
    fun negativeOverflow_failsToo_butAMixedSignTotalNearTheEdgeDoesNot() = runTest {
        assertFailsWith<TenshuException> { sum(inMemory("A" to Long.MIN_VALUE, "B" to -1L), selector { value }) }
        assertEquals(Long.MAX_VALUE - 1, sum(inMemory("A" to Long.MAX_VALUE, "B" to -1L), selector { value }))
    }

    @Test
    fun aNonIntegerKey_isAnError_notSkipped() = runTest {
        val failure = assertFailsWith<IllegalStateException> { sum(inMemory("A" to 1L), selector { name }) }
        assertTrue("TInteger" in failure.message.orEmpty(), failure.message)
    }

    // ── minOf / maxOf ──────────────────────────────────────────────────────────

    @Test
    fun minAndMaxOfAnIntegerKey_returnTheValueTyped() = runTest {
        val list = inMemory("A" to 30L, "B" to 10L, "C" to 40L, "D" to 20L)
        assertEquals(10L, (extremum(list, selector { value }, max = false) as TInteger).get())
        assertEquals(40L, (extremum(list, selector { value }, max = true) as TInteger).get())
    }

    @Test
    fun minAndMaxOfAStringKey_orderAsSortByDoes() = runTest {
        // Char-code order, as `sortBy`: 'B' < 'C' < 'a'.
        val list = inMemory("Charlie" to 1L, "alice" to 2L, "Bob" to 3L)
        assertEquals("Bob", (extremum(list, selector { name }, max = false) as TString).get())
        assertEquals("alice", (extremum(list, selector { name }, max = true) as TString).get())
    }

    @Test
    fun anEmptyList_hasNoExtreme() = runTest {
        assertIs<Maybe.Empty<*>>(extremumResult(inMemory(), selector { value }, max = true))
    }

    @Test
    fun minAndMaxOfAPropertyHandle_skipAbsentKeys_overBothReadShapes() = runTest {
        for (isEntity in listOf(false, true)) {
            val ref = stored(listOf("bare" to null) + SIZED, isEntity, "test/ext-$isEntity")
            assertEquals(10L, (extremum(ref, propertyKey(), max = false) as TInteger).get(), "isEntity=$isEntity")
            assertEquals(40L, (extremum(ref, propertyKey(), max = true) as TInteger).get(), "isEntity=$isEntity")
        }
    }

    @Test
    fun aListWhereNoElementHasTheKey_hasNoExtreme() = runTest {
        val ref = stored(listOf("bare" to null), isEntity = false, "test/ext-none")
        assertIs<Maybe.Empty<*>>(extremumResult(ref, propertyKey(), max = false))
    }

    @Test
    fun anIncomparableKey_failsEvenOnAOneElementList() = runTest {
        // A composite key: the element itself. ⚠ One element, so a check that only compared from
        // the second key on would hand the composite back as the answer.
        assertFailsWith<IllegalStateException> {
            extremum(inMemory("A" to 1L), selector { this }, max = true)
        }
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private fun inMemory(vararg items: Pair<String, Long>): TList<Data> {
        val context = testProxy.tContext
        @Suppress("UNCHECKED_CAST")
        return items.map { (name, value) -> SyntheticTestData.Factory.create(context, name, value) }
            .toTList(context) as TList<Data>
    }

    /** Rows in the store, read back through an [ArrayDatabaseReference] in the shape [isEntity] asks. */
    private fun stored(items: List<Pair<String, Long?>>, isEntity: Boolean, relationId: String): ArrayDatabaseReference {
        val context = testProxy.tContext
        val ref = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(context = context, type = TList.ID, relationId = relationId),
            isEntity = isEntity,
            elementSchemaId = SyntheticTestData.ID,
        )
        items.forEach { (name, size) ->
            val row = Entity.create<SyntheticTestData>(
                context = context,
                composite = SyntheticTestData.Factory.create(context, name, 0L),
            ) { size?.let { set(sizeProp, it) } }
            testProxy.database.addToArray(ref, row)
        }
        return ref
    }

    private fun sum(caller: Any, key: TList<Data>): Long =
        (testProxy.executionContext.execute<Data>(
            operationId = SumOf.ID,
            caller = caller,
            params = mapOf(SumOf.Params.SELECTOR to key),
        ) as TInteger).get()

    private fun extremumResult(caller: Any, key: TList<Data>, max: Boolean): Data =
        testProxy.executionContext.execute(
            operationId = ExtremumOf.ID,
            caller = caller,
            params = mapOf(
                ExtremumOf.Params.SELECTOR to key,
                ExtremumOf.Params.MAX to max.toTBoolean(testProxy.tContext),
            ),
        )

    private fun extremum(caller: Any, key: TList<Data>, max: Boolean): Data =
        assertIs<Maybe.Some<*>>(extremumResult(caller, key, max)).value

    private fun propertyKey(): TList<Data> = SimpleTList(listOf<Data>(sizeProp.selector() as StaticPropertyRelation))

    /** The selector callstack, recorded as the aggregate ROs record it. */
    private fun selector(selector: SyntheticTestData.() -> Data): TList<Data> {
        val context = testProxy.tContext
        val captured = LocalRequestChain(testProxy.localTaskExecutor, context)
            .addNestedArray { arrayChain ->
                val elementRo = context.roProvider().createRequestObject<SyntheticTestData>(
                    type = SyntheticTestData.Schema.toType(),
                    requestChain = arrayChain,
                    context = context,
                )
                (selector(elementRo) as RequestObject).requestChain
            }
        @Suppress("UNCHECKED_CAST")
        return captured.getCallstack().last() as TList<Data>
    }

    private companion object {
        val SIZED: List<Pair<String, Long?>> = listOf("A" to 30L, "B" to 10L, "C" to 40L, "D" to 20L)
    }
}
