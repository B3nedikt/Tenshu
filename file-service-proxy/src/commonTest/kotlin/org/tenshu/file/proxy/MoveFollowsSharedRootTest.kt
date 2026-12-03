package org.tenshu.file.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.TString
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.placement.Placement
import org.tenshu.core.file.system.CreateFolder
import org.tenshu.core.file.system.MoveFile
import org.tenshu.core.toTString
import org.tenshu.file.test.createFileProxy
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A shared folder that moves keeps its share (`shared-realm-lifecycle.md` §3.5, §3.6): the owner's `Placement` names the
 * new place, so the live folder follows it. Into Trash it does not, so the share pauses instead.
 */
class MoveFollowsSharedRootTest {

    @Test
    fun movingTheSharedFolder_orAFolderAboveIt_movesItsPlacement_butNotIntoTrash() = runTest {
        val proxy = createFileProxy(backgroundScope)
        suspend fun op(id: String, vararg params: Pair<String, String>) = proxy.executionContext.executeAsync<Data>(
            operationId = id,
            caller = null,
            params = params.associate { (k, v) -> k to v.toTString(proxy.tContext) },
        )
        suspend fun folder(path: String) = op(CreateFolder.ID, CreateFolder.Params.PATH to path)
        suspend fun move(from: String, to: String) =
            op(MoveFile.ID, MoveFile.Params.SOURCE_PATH to from, MoveFile.Params.TARGET_PATH to to)
        fun placement(): Pair<String, String> {
            val row = proxy.executionContext.database.getData(
                DataId.StringDataId.create(proxy.tContext, Placement.ID, "realm-1"), asEntity = true,
            ) as Entity<*>
            return row.getFieldValue<TString>(Placement.Field.PARENT_PATH).get() to row.getFieldValue<TString>(Placement.Field.NAME).get()
        }

        folder("/a")
        folder("/a/trip")
        folder("/elsewhere")
        folder("/Trash")
        proxy.executionContext.saveData(
            Entity.create<Placement>(proxy.tContext, Placement.create(proxy.tContext, "realm-1", "/a", "trip")),
        )

        move("/a/trip", "/a/holiday")
        assertEquals("/a" to "holiday", placement(), "a rename of the shared folder")

        move("/a", "/elsewhere/a")
        assertEquals("/elsewhere/a" to "holiday", placement(), "a move of a folder above it")

        move("/elsewhere/a/holiday", "/Trash/holiday")
        assertEquals("/elsewhere/a" to "holiday", placement(), "⚠⚠ into Trash the share pauses rather than follows")
    }
}
