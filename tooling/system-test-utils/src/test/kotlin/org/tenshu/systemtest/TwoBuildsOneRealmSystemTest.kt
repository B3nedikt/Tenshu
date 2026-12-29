package org.tenshu.systemtest

import kotlinx.coroutines.runBlocking
import org.tenshu.core.Data
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.TenshuException
import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.impl.CompositeDto
import org.tenshu.core.common.module.ModuleConfiguration
import org.tenshu.core.common.module.composite
import org.tenshu.core.common.module.tModule
import org.tenshu.core.common.module.trait
import org.tenshu.core.common.proxy.ArrayDatabaseReference
import org.tenshu.core.common.proxy.StringDataIdProviderImpl
import org.tenshu.core.core.create
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.file.system.uploadFile
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.FenceScope
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.service
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.toTString
import org.tenshu.core.trait.Syncable
import org.tenshu.file.client.fileService
import org.tenshu.sync.SchemaFenceStatus
import org.tenshu.sync.SchemaHoldStatus
import org.tenshu.sync.ServiceHeldError
import org.tenshu.sync.SyncService
import org.tenshu.sync.heldServices
import kotlin.test.Test
import app.tenshu.error.ErrorCopyKey
import app.tenshu.error.errorCopyKey
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.tenshu.core.common.module.reference as registerReference
import org.tenshu.core.common.module.service as registerService
import org.tenshu.core.schema.reference

private const val NOTES_SERVICE = "test/twoBuilds/notesService"
private const val NOTE_ID = "test/twoBuilds/note"
private const val NOTE_NAME = "$NOTE_ID/name"
private const val NOTE_TEXT = "$NOTE_ID/text"
private val NOTE_DATA_ID = stringDataId("$NOTE_ID/dataIdProvider", NOTE_NAME)
private val NOTE_SCHEMA: CompositeSchema = composite(
    id = NOTE_ID,
    traits = listOf(Syncable(), NOTE_DATA_ID),
    fields = {
        string(NOTE_NAME)
        string(NOTE_TEXT)
    },
)

private class NoteDto(fields: List<Data?>) : CompositeDto(fields) {
    override val schema: CompositeSchema get() = NOTE_SCHEMA
}

/** One app's service as a build at [version] ships it: alone in its module, and held alone. */
private fun notesModule(version: Int): ModuleConfiguration = tModule {
    composite(interfaceClass = NoteDto::class, dataSchema = NOTE_SCHEMA, dtoFactory = ::NoteDto)
    registerReference(reference(NOTE_NAME))
    registerReference(reference(NOTE_TEXT))
    trait(NOTE_SCHEMA, NOTE_DATA_ID) { context, schema ->
        StringDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
    }
    registerService(service(id = NOTES_SERVICE, version = version, fenceScope = FenceScope.SERVICE))
}

/**
 * Two builds in one realm, over the real relay, pairing and scheduler
 * (`core-schema-fence-relaxation.md` §4.16): a device one version behind on a service that is
 * held alone. The unit suites (`SchemaHoldTest`, `ScopedBlockStampTest`) cover each half with a
 * hand-sealed block; here the newer build seals its own, and the older one pulls it.
 *
 * ⚠ What this does not run: the update. A device here cannot be rebuilt over its own store, so
 * the ledger's replay after an update stays with `SchemaHoldTest`.
 */
class TwoBuildsOneRealmSystemTest {

    @Test
    fun theOlderBuildHoldsTheOneServiceAndTheRealmKeepsSyncing() = runBlocking {
        val system = TestSystem.builder().stepped().build()
        try {
            val newer = system.client("newer", TestClientRole.RealmHost, extraSchemaConfigs = listOf(notesModule(version = 2)))
            val older = system.client("older", TestClientRole.JoiningDevice, extraSchemaConfigs = listOf(notesModule(version = 1)))
            system.pair(host = newer, joiner = older)

            // The older build's own row, from before anything is held.
            older.sessionContext.saveData(note(older, "mine", "v1"))
            system.syncUntil("the newer build reads a row an older build wrote") { noteText(newer, "mine") == "v1" }

            newer.sessionContext.saveData(note(newer, "theirs", "new"))
            val upload = newer.tenshuClient.fileService.defaultFileSystem
                .uploadFile(parentPath = "/", fileName = "after.txt", data = byteArrayOf(1, 2, 3))
            assertTrue(upload is TResult.Success, "upload: $upload")

            system.syncUntil("a file written after the newer note reaches the older build") {
                older.sessionContext.database.getData(
                    DataId.StringDataId.create(older.sessionContext.context, org.tenshu.core.file.File.ID, "/after.txt")
                ) != null
            }
            system.syncUntilQuiet()

            assertNull(noteText(older, "theirs"), "the newer build's row is kept, not applied")
            assertEquals(listOf(NOTES_SERVICE), status<SchemaHoldStatus>(older, SyncService.Relations.SCHEMA_HOLD, SchemaHoldStatus.ID)?.heldServices())
            assertEquals(
                false,
                status<SchemaFenceStatus>(older, SyncService.Relations.SCHEMA_FENCE, SchemaFenceStatus.ID)?.fenced?.get(),
                "held is not fenced",
            )

            // Read-only on the older build: its frozen copy must not go out over the newer one.
            val refused = assertFailsWith<TenshuException> { older.sessionContext.saveData(note(older, "mine", "v2")) }
            assertEquals(NOTES_SERVICE, assertIs<ServiceHeldError>(refused.error).serviceId.get())
            // An app that knows a service is held words it without the error: the same key.
            assertEquals(ErrorCopyKey.SERVICE_HELD, refused.error.errorCopyKey())
            system.syncUntilQuiet()
            assertEquals("v1", noteText(newer, "mine"))
        } finally {
            system.shutdown()
        }
    }

    private fun note(client: TestClient, name: String, text: String): Data {
        val context = client.sessionContext.context
        return context.create(type = NOTE_ID, fields = listOf(name.toTString(context), text.toTString(context)))
    }

    private fun noteText(client: TestClient, name: String): String? =
        (client.sessionContext.database.getData(
            DataId.StringDataId.create(client.sessionContext.context, NOTE_ID, name)
        ) as? CompositeDto)?.getField<TString>(NOTE_TEXT)?.get()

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
}
