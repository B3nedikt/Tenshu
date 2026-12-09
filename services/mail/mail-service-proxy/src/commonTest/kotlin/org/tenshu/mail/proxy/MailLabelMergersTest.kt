package org.tenshu.mail.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.entity.Entity
import org.tenshu.core.number.TInteger
import org.tenshu.core.trait.ConflictStrategy
import org.tenshu.core.trait.Syncable
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailLabelEntry
import org.tenshu.mail.MailLabelEntryValues
import org.tenshu.mail.MailLabelValues
import org.tenshu.mail.test.createMailProxy
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [MailLabelEntryMerger] and [MailLabelMerger] (`mail-private-email-service.md` §3.6).
 *
 * ⚠⚠ Every case is merged **both ways round**, and the three-state cases in every order: two
 * devices call a merger with the arguments swapped, and must agree.
 */
class MailLabelMergersTest {

    private fun Data.field(id: String): Data = when (this) {
        is Entity<*> -> getFieldValue<Data>(id)
        is Composite -> getField<Data>(id)
        else -> error("not a row: $this")
    }

    private fun Data.s(id: String) = (field(id) as TString).get()
    private fun Data.l(id: String) = (field(id) as TInteger).get()
    private fun Data.b(id: String) = (field(id) as TBoolean).get()

    private fun Data.entry() = MailLabelEntry.Field.let { f ->
        MailLabelEntryValues(s(f.MESSAGE_ID), s(f.LABEL_ID), l(f.SORT_KEY), b(f.APPLIED), b(f.BY_USER), l(f.CHANGED_AT_EPOCH_MS))
    }

    private fun Data.label() = MailLabel.Field.let { f ->
        MailLabelValues(
            s(f.LABEL_ID), s(f.KIND), s(f.PARENT_ID), s(f.NAME), s(f.COLOR), b(f.NOTIFY),
            l(f.EDITED_AT_EPOCH_MS), l(f.ORDER), l(f.ORDER_CHANGED_AT_EPOCH_MS),
        )
    }

    private fun entry(applied: Boolean, byUser: Boolean, at: Long, sortKey: Long = 500L) =
        MailLabelEntryValues(messageId = "m1", labelId = "l-work", sortKey = sortKey, applied = applied, byUser = byUser, changedAtEpochMs = at)

    private val automatic = entry(applied = true, byUser = false, at = 0L)

    /** Merges both ways round, asserts the two answers agree and that merging again changes nothing. */
    private fun SessionContext.mergeEntries(vararg states: MailLabelEntryValues): MailLabelEntryValues {
        val merger = MailLabelEntryMerger()
        val results = permutations(states.toList()).map { order ->
            order.drop(1).fold(order.first()) { acc, next ->
                merger.merge(this, MailLabelEntry.create(context, acc), MailLabelEntry.create(context, next)).entry()
            }
        }.toSet()
        assertEquals(1, results.size, "the merge depends on the order: $results")
        val result = results.single()
        states.forEach { state ->
            assertEquals(result, merger.merge(this, MailLabelEntry.create(context, result), MailLabelEntry.create(context, state)).entry())
        }
        return result
    }

    private fun SessionContext.mergeLabels(vararg states: MailLabelValues): MailLabelValues {
        val merger = MailLabelMerger()
        val results = permutations(states.toList()).map { order ->
            order.drop(1).fold(order.first()) { acc, next ->
                merger.merge(this, MailLabel.create(context, acc), MailLabel.create(context, next)).label()
            }
        }.toSet()
        assertEquals(1, results.size, "the merge depends on the order: $results")
        return results.single()
    }

    private fun <T> permutations(items: List<T>): List<List<T>> =
        if (items.size <= 1) listOf(items) else items.indices.flatMap { i ->
            permutations(items.filterIndexed { j, _ -> j != i }).map { listOf(items[i]) + it }
        }

    @Test
    fun syncIsToldToMergeBothTypes() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        assertEquals(ConflictStrategy.Merge, ctx.traitResolver.getTrait<Syncable>(MailLabelEntry.ID, Syncable.ID)?.conflictStrategy)
        assertEquals(ConflictStrategy.Merge, ctx.traitResolver.getTrait<Syncable>(MailLabel.ID, Syncable.ID)?.conflictStrategy)
    }

    /** ⭐⭐ The user removed the label; another device's filter applied it later. The removal stands. */
    @Test
    fun aUsersRemovalBeatsALaterAutomaticApplication() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val removed = entry(applied = false, byUser = true, at = 100L)
        val result = ctx.mergeEntries(removed, automatic.copy(changedAtEpochMs = 9_999L))
        assertEquals(false, result.applied)
        assertEquals(true, result.byUser)
    }

    @Test
    fun aUsersApplicationBeatsAnAutomaticOne_andIsKeptAsTheUsers() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val result = ctx.mergeEntries(entry(applied = true, byUser = true, at = 100L), automatic)
        assertEquals(true, result.applied)
        assertEquals(true, result.byUser)
    }

    @Test
    fun betweenTwoUserChoices_theLaterWins() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        assertEquals(
            true,
            ctx.mergeEntries(entry(applied = false, byUser = true, at = 100L), entry(applied = true, byUser = true, at = 200L)).applied,
        )
        assertEquals(
            false,
            ctx.mergeEntries(entry(applied = true, byUser = true, at = 100L), entry(applied = false, byUser = true, at = 200L)).applied,
        )
    }

    @Test
    fun anExactTieIsSettledTheSameWayOnBothSides() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val result = ctx.mergeEntries(entry(applied = false, byUser = true, at = 100L), entry(applied = true, byUser = true, at = 100L))
        assertEquals(true, result.applied, "a tie goes to applied, whichever side holds it")
    }

    @Test
    fun theSortKeyIsTheGreaterOfTheTwo() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val result = ctx.mergeEntries(automatic.copy(sortKey = 10L), entry(applied = true, byUser = true, at = 1L, sortKey = 30L))
        assertEquals(30L, result.sortKey)
    }

    @Test
    fun threeDevices_inEveryOrder_agree() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val result = ctx.mergeEntries(
            automatic,
            entry(applied = false, byUser = true, at = 100L),
            entry(applied = true, byUser = true, at = 50L),
        )
        assertEquals(entry(applied = false, byUser = true, at = 100L), result)
    }

    // ── labels ───────────────────────────────────────────────────────────────

    private fun label(name: String = "Work", editedAt: Long = 100L, order: Long = 1_000L, orderAt: Long = 100L) = MailLabelValues(
        labelId = "l-work", kind = MailLabel.Kind.LABEL, name = name, color = "#336699",
        editedAtEpochMs = editedAt, order = order, orderChangedAtEpochMs = orderAt,
    )

    /** A rename on one device and a reorder on another both survive. */
    @Test
    fun aRenameAndAReorderOnTwoDevicesBothSurvive() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val result = ctx.mergeLabels(label(name = "Job", editedAt = 200L), label(order = 3_000L, orderAt = 300L))
        assertEquals("Job", result.name)
        assertEquals(3_000L, result.order)
    }

    @Test
    fun twoRenames_theLaterWins_inEveryOrder() = runTest {
        val ctx = createMailProxy(backgroundScope).sessionContext
        val result = ctx.mergeLabels(label(name = "A", editedAt = 200L), label(name = "B", editedAt = 300L), label(name = "C", editedAt = 250L))
        assertEquals("B", result.name)
    }
}
