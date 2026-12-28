package org.tenshu.systemtest

import app.tenshu.calendar.data.CalendarDeviceIdentity
import app.tenshu.calendar.data.EventDraft
import app.tenshu.calendar.data.TenshuCalendarRepository
import app.tenshu.mia.data.TenshuConversationRepository
import app.tenshu.mia.model.MessageBody
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.tenshu.core.entity.DataId
import org.tenshu.core.collection.list.TList
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.mia.MiaService
import org.tenshu.sync.SchemaFenceStatus
import org.tenshu.calendar.CalendarService
import org.tenshu.sync.SchemaHoldStatus
import org.tenshu.sync.SyncService
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * **A fenced device says it is behind instead of "nothing matched"** (`mia-query-layer.md` §26),
 * through the real `TenshuConversationRepository` and its production fence read, over a proxy whose
 * own scheduler tick engaged the fence.
 *
 * ⚠⚠ Found on an iPhone: fenced for a week by a newer schema elsewhere in the realm, it answered
 * "where was I last friday" with "nothing matched" while the moments sat in the realm unreceived.
 * Its reads still run, so nothing below the chat could tell an empty store from an empty answer.
 */
class MiaFencedAnswerSystemTest {

    /** Wednesday 15 July 2026, 12:00 UTC. */
    private val now = 1_784_116_800_000L

    private class Fixture(
        val system: TestSystem,
        val phone: TestClient,
        val mia: TenshuConversationRepository,
        val calendars: TenshuCalendarRepository,
    )

    private suspend fun fixture(): Fixture {
        val system = TestSystem.builder().build()
        val phone = system.client(deviceId = "phone", role = TestClientRole.RealmHost)
        val calendars = TenshuCalendarRepository(
            client = phone.tenshuClient,
            deviceIdentity = CalendarDeviceIdentity { phone.syncManager.currentDeviceId },
            reachability = null,
            held = { false } /* test: nothing is held */,
        )
        calendars.ensureDefaultCalendar()
        val mia = TenshuConversationRepository(phone.tenshuClient, now = { now }, timeZoneId = { "UTC" })
        return Fixture(system, phone, mia, calendars)
    }

    /**
     * Publishes the fence verdict exactly as `SchemaPullFence` does after a tick finds the realm's
     * epoch ahead of this device: the single `SchemaFenceStatus` row, upserted into
     * `SyncService.Relations.SCHEMA_FENCE`.
     *
     * ⚠ Written rather than ticked into being: a lone host's scheduler returns before the
     * fence (sync is not enabled until it pairs), and the producing side is pinned on its own by
     * `SchemaPullFenceTest` and `SchemaPullFenceSchedulerTest`. What this test owns is the other
     * half, Mia reading the row through the real client and proxy.
     */
    private fun Fixture.fence() {
        val execution = phone.sessionContext
        val context = execution.context
        val status = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(
                context = context,
                type = TList.ID,
                relationId = SyncService.Relations.SCHEMA_FENCE,
            ),
            isEntity = false,
            elementSchemaId = SchemaFenceStatus.ID,
        )
        execution.database.transaction {
            execution.database.addToArray(
                status,
                SchemaFenceStatus.create(context, fenced = true, fencedServiceIds = listOf(MiaService.ID)),
            )
        }
    }

    /** The hold's row, as `SchemaPullFence.publishHold` writes it: read through the real client. */
    private fun Fixture.hold(vararg serviceIds: String) {
        val execution = phone.sessionContext
        val status = ArrayDatabaseReference(
            arrayId = DataId.RelationDataId.create(
                context = execution.context,
                type = TList.ID,
                relationId = SyncService.Relations.SCHEMA_HOLD,
            ),
            isEntity = false,
            elementSchemaId = SchemaHoldStatus.ID,
        )
        execution.database.transaction {
            execution.database.addToArray(status, SchemaHoldStatus.create(execution.context, serviceIds.toList()))
        }
    }

    private suspend fun TenshuConversationRepository.reply(utterance: String): MessageBody {
        send(utterance)
        return messages().first().last().body
    }

    @Test
    fun anEmptyAnswerOnAFencedDeviceSaysItIsBehind() = runBlocking<Unit> {
        val f = fixture()
        try {
            f.fence()
            val said = assertIs<MessageBody.Text>(f.mia.reply("what's on my calendar next friday")).text
            assertTrue(said.endsWith(". Nothing matched here, but " + TenshuConversationRepository.FENCED_NOTE), said)
        } finally {
            f.system.shutdown()
        }
    }

    /** ⚠ Rows are still shown: they are real, only possibly not all of them. */
    @Test
    fun rowsOnAFencedDeviceKeepTheirCitations_andSayNewerOnesMayBeMissing() = runBlocking<Unit> {
        val f = fixture()
        try {
            f.calendars.saveEvent(
                EventDraft(
                    calendarId = f.calendars.defaultCalendar(),
                    title = "dentist",
                    startLocal = "2026-07-16T09:00",
                    endLocal = "2026-07-16T10:00",
                ),
            )
            f.fence()

            val cited = assertIs<MessageBody.Citations>(f.mia.reply("what's on my calendar tomorrow"))
            assertEquals(listOf("dentist"), cited.hits.map { it.title })
            assertTrue(cited.caption.endsWith(TenshuConversationRepository.FENCED_NOTE_WITH_HITS), cited.caption)
        } finally {
            f.system.shutdown()
        }
    }

    /** A held service: the answer says some data waits for an update, not that everything stopped. */
    @Test
    fun anAnswerOnADeviceHoldingAServiceSaysSomeDataWaitsForAnUpdate() = runBlocking<Unit> {
        val f = fixture()
        try {
            f.calendars.saveEvent(
                EventDraft(
                    calendarId = f.calendars.defaultCalendar(),
                    title = "dentist",
                    startLocal = "2026-07-16T09:00",
                    endLocal = "2026-07-16T10:00",
                ),
            )
            f.hold(CalendarService.ID)

            val empty = assertIs<MessageBody.Text>(f.mia.reply("what's on my calendar next friday")).text
            assertTrue(empty.endsWith(". Nothing matched here, but " + TenshuConversationRepository.HELD_NOTE), empty)
            val cited = assertIs<MessageBody.Citations>(f.mia.reply("what's on my calendar tomorrow"))
            assertEquals(listOf("dentist"), cited.hits.map { it.title })
            assertTrue(cited.caption.endsWith(TenshuConversationRepository.HELD_NOTE_WITH_HITS), cited.caption)
        } finally {
            f.system.shutdown()
        }
    }

    /** The fence says more than the hold and is the one said when both are set. */
    @Test
    fun aFencedDeviceThatAlsoHoldsAServiceSaysTheFence() = runBlocking<Unit> {
        val f = fixture()
        try {
            f.hold(CalendarService.ID)
            f.fence()
            val said = assertIs<MessageBody.Text>(f.mia.reply("what's on my calendar next friday")).text
            assertTrue(said.endsWith(". Nothing matched here, but " + TenshuConversationRepository.FENCED_NOTE), said)
        } finally {
            f.system.shutdown()
        }
    }

    /** The control: the same empty answer, unfenced, claims no staleness it was never told of. */
    @Test
    fun anUnfencedDeviceSaysNothingMatchedAndNothingMore() = runBlocking<Unit> {
        val f = fixture()
        try {
            val said = assertIs<MessageBody.Text>(f.mia.reply("what's on my calendar next friday")).text
            assertTrue(said.endsWith(". Nothing matched."), said)
            assertFalse(said.contains("stopped receiving"), said)
            assertFalse(said.contains("waiting for an update"), said)
        } finally {
            f.system.shutdown()
        }
    }
}
