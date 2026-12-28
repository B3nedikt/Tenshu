package org.tenshu.core.common

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Composite
import org.tenshu.core.Maybe
import org.tenshu.core.TString
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.search
import org.tenshu.core.collection.list.searchAll
import org.tenshu.core.collection.list.toList
import org.tenshu.core.collection.list.toTList
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.equalTo
import org.tenshu.core.fold
import org.tenshu.core.request.RequestObject
import org.tenshu.core.request.roProvider
import org.tenshu.core.schema.toType
import org.tenshu.core.toTString
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `searchAll` / `search` walk each row's `list(...)` fields as well as the rows themselves (the
 * folder tree search). A predicate on a field of the searched type must not fail on a list
 * **member** of another type that lacks that field — the shape of a Timeline `Moment` with
 * populated `sources`, which read back as an empty result.
 *
 * [SyntheticListHolder] carries `items: list(SyntheticTestData)`; `SyntheticTestData` has no
 * `SyntheticListHolder` `name` field.
 */
class SearchSkipsForeignListMembersTest {

    private lateinit var testProxy: TestProxy

    @BeforeTest
    fun setup() {
        testProxy = TestProxy(schemaRegistry = createSyntheticTestRegistry())
    }

    @Test
    fun searchAllMatchesRowsWhoseListMembersLackThePredicateField() = runTest {
        val results = holders().searchAll<SyntheticListHolder> {
            name equalTo "B".toTString(testProxy.tContext)
        }
        val result = (results as RequestObject).requestChain.getResult().fold(
            onSuccess = { it as TList<*> },
            onFailure = { error("searchAll failed on proxy: $it") },
        )
        assertEquals(listOf("B"), result.toList().map { holderName(it as Composite) })
    }

    @Test
    fun searchAllStillFindsNestedMembersOfTheSearchedType() = runTest {
        // The tree half: the walk still descends, and a member of the searched type matches.
        val results = holders().searchAll<SyntheticTestData> {
            name equalTo "b2".toTString(testProxy.tContext)
        }
        val result = (results as RequestObject).requestChain.getResult().fold(
            onSuccess = { it as TList<*> },
            onFailure = { error("searchAll failed on proxy: $it") },
        )
        assertEquals(listOf("b2"), result.toList().map { (it as SyntheticTestData).name.get() })
    }

    @Test
    fun searchMatchesARowAfterOneWhoseListMembersLackThePredicateField() = runTest {
        // "A" is tested first, misses, and the walk then descends into A's items before "B".
        val maybe = holders().search<SyntheticListHolder> {
            name equalTo "B".toTString(testProxy.tContext)
        }
        val result = (maybe as RequestObject).requestChain.getResult().fold(
            onSuccess = { it as Maybe<*> },
            onFailure = { error("search failed on proxy: $it") },
        )
        assertTrue(result is Maybe.Some<*>, "expected a match, got $result")
        assertEquals("B", holderName(result.value as Composite))
    }

    @Test
    fun searchStillFindsANestedMemberOfTheSearchedType() = runTest {
        val maybe = holders().search<SyntheticTestData> {
            name equalTo "b2".toTString(testProxy.tContext)
        }
        val result = (maybe as RequestObject).requestChain.getResult().fold(
            onSuccess = { it as Maybe<*> },
            onFailure = { error("search failed on proxy: $it") },
        )
        assertTrue(result is Maybe.Some<*>, "expected a match, got $result")
        assertEquals("b2", (result.value as Composite).getField<TString>(SyntheticTestData.Companion.Field.NAME).get())
    }

    private fun holderName(row: Composite): String =
        row.getField<TString>(SyntheticListHolder.Companion.Field.NAME).get()

    private fun holders(): TList<SyntheticListHolder> {
        val ctx = testProxy.tContext
        val a = SyntheticListHolder.Factory.create(
            ctx, "A",
            listOf(SyntheticTestData.Factory.create(ctx, "a1", 1L)),
        )
        val b = SyntheticListHolder.Factory.create(
            ctx, "B",
            listOf(
                SyntheticTestData.Factory.create(ctx, "b1", 2L),
                SyntheticTestData.Factory.create(ctx, "b2", 3L),
            ),
        )
        val chain = LocalRequestChain(testProxy.localTaskExecutor, ctx)
            .addArray(listOf(a, b).toTList(ctx))
        return ctx.roProvider().createRequestObject(
            type = TList.Schema.toType(),
            requestChain = chain,
            context = ctx,
        )
    }
}
