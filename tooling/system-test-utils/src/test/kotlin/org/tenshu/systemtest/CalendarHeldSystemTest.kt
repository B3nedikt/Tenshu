package org.tenshu.systemtest

import app.tenshu.error.ErrorCopyKey
import app.tenshu.error.errorCopyKey
import kotlinx.coroutines.runBlocking
import org.tenshu.calendar.Calendar
import org.tenshu.calendar.CalendarService
import org.tenshu.calendar.Event
import org.tenshu.calendar.client.calendarService
import org.tenshu.calendar.saveCalendar
import org.tenshu.calendar.saveEvent
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.module.ModuleConfiguration
import org.tenshu.core.common.module.schemaMigration
import org.tenshu.core.common.module.tModule
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.schema.migration.schemaMigration as migrationStep
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.File
import org.tenshu.core.file.system.uploadFile
import org.tenshu.core.schema.ServiceSchema
import org.tenshu.file.client.fileService
import org.tenshu.sync.SchemaFenceStatus
import org.tenshu.sync.SchemaHoldStatus
import org.tenshu.sync.ServiceHeldError
import org.tenshu.sync.SyncService
import org.tenshu.sync.heldServices
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.tenshu.core.common.module.service as registerService

/** Calendar as the next build ships it: the tree's own schema, one data version on. */
private fun calendarOneVersionOn(): ModuleConfiguration = tModule {
    registerService(
        object : ServiceSchema by CalendarService.Schema {
            override val version: Int get() = CalendarService.Schema.version + 1
        }
    )
    // The step the bump owes (HR 9): empty, as nothing is reshaped.
    schemaMigration(migrationStep(CalendarService.ID, fromVersion = CalendarService.Schema.version) {})
}

/**
 * Calendar's own declaration, over the real relay, pairing and scheduler
 * (`core-schema-fence-relaxation.md` §8.2, F5): a device one Calendar version behind holds
 * Calendar alone. `TwoBuildsOneRealmSystemTest` runs the same path with a stand-in service; this
 * one fails if `CalendarService.Schema` stops declaring `FenceScope.SERVICE`, because the older
 * device then fences the realm and the file never arrives.
 *
 * ⚠ Does not run the update (a device here cannot be rebuilt over its own store) or the apps'
 * unattended writers, which `TenshuCalendarRepositoryTest` and its siblings hold down (§8.7).
 */
class CalendarHeldSystemTest {

    @Test
    fun aDeviceOneCalendarVersionBehindHoldsCalendarAndKeepsSyncingFiles() = runBlocking {
        val system = TestSystem.builder().stepped().build()
        try {
            val newer = system.client("newer", TestClientRole.RealmHost, extraSchemaConfigs = listOf(calendarOneVersionOn()))
            val older = system.client("older", TestClientRole.JoiningDevice)
            system.pair(host = newer, joiner = older)

            // What the older build has from before anything is held.
            older.tenshuClient.calendarService.saveCalendar(MINE, "Mine", 0x4285F4).orFail("saveCalendar")
            system.syncUntil("the newer build reads a calendar an older build wrote") { row(newer, Calendar.ID, MINE) != null }

            val service = newer.tenshuClient.calendarService
            service.saveCalendar(THEIRS, "Theirs", 0x0B8043).orFail("saveCalendar")
            service.saveEvent(EVENT, "Standup", "2026-07-01T09:00", calendarId = THEIRS).orFail("saveEvent")
            newer.tenshuClient.fileService.defaultFileSystem
                .uploadFile(parentPath = "/", fileName = "after.txt", data = byteArrayOf(1, 2, 3))
                .orFail("uploadFile")

            system.syncUntil("a file written after the newer calendar reaches the older build") {
                row(older, File.ID, "/after.txt") != null
            }
            system.syncUntilQuiet()

            assertNull(row(older, Calendar.ID, THEIRS), "the newer build's calendar is kept, not applied")
            assertNotNull(row(newer, Event.ID, EVENT), "the event exists where it was written")
            assertNull(row(older, Event.ID, EVENT), "nor its event")
            assertNotNull(row(older, Calendar.ID, MINE), "what was here stays readable")
            assertEquals(
                listOf(CalendarService.ID),
                status<SchemaHoldStatus>(older, SyncService.Relations.SCHEMA_HOLD, SchemaHoldStatus.ID)?.heldServices(),
            )
            assertEquals(
                false,
                status<SchemaFenceStatus>(older, SyncService.Relations.SCHEMA_FENCE, SchemaFenceStatus.ID)?.fenced?.get(),
                "held is not fenced",
            )

            // A Calendar write on the held device is refused by name, and in the banner's words.
            val refused = older.tenshuClient.calendarService.saveCalendar(MINE, "Renamed", 0x4285F4)
            val error = assertIs<ServiceHeldError>(assertIs<TResult.Failure<*>>(refused).error)
            assertEquals(CalendarService.ID, error.serviceId.get())
            assertEquals(ErrorCopyKey.SERVICE_HELD, error.errorCopyKey())

            // Everything else on the held device still writes and still syncs.
            older.tenshuClient.fileService.defaultFileSystem
                .uploadFile(parentPath = "/", fileName = "from-older.txt", data = byteArrayOf(4))
                .orFail("uploadFile on the held device")
            system.syncUntil("a file from the held device reaches the newer build") {
                row(newer, File.ID, "/from-older.txt") != null
            }
            Unit
        } finally {
            system.shutdown()
        }
    }

    private fun row(client: TestClient, type: String, key: String): Data? =
        client.sessionContext.database.getData(
            DataId.StringDataId.create(context = client.sessionContext.context, type = type, keyValue = key)
        )

    private inline fun <reified T : Data> status(client: TestClient, relationId: String, elementId: String): T? =
        client.sessionContext.database.getArrayData(
            ArrayDatabaseReference(
                arrayId = DataId.RelationDataId.create(
                    context = client.sessionContext.context,
                    type = TList.ID,
                    relationId = relationId,
                ),
                isEntity = false,
                elementSchemaId = elementId,
            )
        )?.toList().orEmpty().filterIsInstance<T>().singleOrNull()

    private fun TResult<*>.orFail(what: String) {
        assertTrue(this is TResult.Success<*>, "$what failed: $this")
    }

    private companion object {
        const val MINE = "mine"
        const val THEIRS = "theirs"
        const val EVENT = "standup"
    }
}
