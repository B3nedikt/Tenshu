package org.tenshu.file.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.Data
import org.tenshu.core.TByteArray
import org.tenshu.core.TString
import org.tenshu.core.common.TestProxy
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.common.proxy.FileDatabase
import org.tenshu.core.common.proxy.executor.OperationImplementationFactory
import org.tenshu.file.impl.GetStoredTextImplementation
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.File
import org.tenshu.core.file.GetStoredText
import org.tenshu.core.file.system.UploadFile
import org.tenshu.core.schema.propertyRef
import org.tenshu.core.toTByteArray
import org.tenshu.core.toTString
import org.tenshu.file.test.createFileProxy
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** `drive-content-search.md` §24: the extracted-text slot's resolver reads local bytes only. */
class GetStoredTextTest {

    @Test
    fun readsTheBlobStoredUnderTheFilesContent() = runTest {
        val proxy = createFileProxy()
        val contentId = proxy.upload("a.pdf")
        val blob = byteArrayOf(1, 0, 0, 0, 0, 0, 0, 0)
        proxy.fileDatabase.writeRawByteArray(FileBytesPropertyWriter.textPath(contentId, GetStoredText.KIND_LAYER), blob)

        assertContentEquals(blob, proxy.read("/a.pdf", GetStoredText.KIND_LAYER)?.get())
    }

    @Test
    fun nothingStoredHere_isNull() = runTest {
        val proxy = createFileProxy()
        proxy.upload("a.pdf")
        assertNull(proxy.read("/a.pdf", GetStoredText.KIND_LAYER))
    }

    @Test
    fun anUnknownKind_isNull_neverAPathBuiltFromIt() = runTest {
        // ⚠ The kind is a path segment: a caller must not be able to address an arbitrary `/.text/…` key.
        val proxy = createFileProxy()
        val contentId = proxy.upload("a.pdf")
        proxy.fileDatabase.writeRawByteArray("/.text/$contentId/other", byteArrayOf(7))
        assertNull(proxy.read("/a.pdf", "other"))
        assertNull(proxy.read("/a.pdf", "../${GetStoredText.KIND_LAYER}"))
    }

    @Test
    fun aContentIdWithADotSegment_isNeverRead() = runTest {
        // ⚠ The content id is synced row data: a peer that wrote `..` into it must not reach outside
        // `/.text/`. Asserted on what is ASKED of the store, because only an on-disk store resolves `..`.
        val proxy = createFileProxy()
        proxy.sessionContext.saveData(
            Entity.create<File>(context = proxy.tContext, composite = File.create(proxy.tContext, "/b.pdf")) {
                set(File.ContentId, "../.text/x")
            }
        )
        val asked = mutableListOf<String>()
        val recording = object : FileDatabase by proxy.fileDatabase {
            override fun readBytes(filePath: String): TByteArray? {
                asked += filePath
                return proxy.fileDatabase.readBytes(filePath)
            }
        }
        val answer = GetStoredTextImplementation(recording).execute<TByteArray?>(
            sessionContext = proxy.sessionContext,
            operationContext = null,
            implementationFactory = OperationImplementationFactory { null },
            caller = File.create(proxy.tContext, "/b.pdf"),
            params = mapOf(GetStoredText.Params.KIND to GetStoredText.KIND_LAYER.toTString()),
        )
        assertNull(answer)
        assertEquals(emptyList(), asked, "the store must not be asked for a dot-segment path")
    }

    private suspend fun TestProxy.upload(name: String): String {
        sessionContext.executeAsync<Data>(
            operationId = UploadFile.ID,
            caller = null,
            params = mapOf<String, Data>(
                UploadFile.Params.PARENT_PATH to "/".toTString(),
                UploadFile.Params.FILE_NAME to name.toTString(),
                UploadFile.Params.DATA to byteArrayOf(1, 2, 3).toTByteArray(tContext),
            ),
        )
        val row = assertNotNull(sessionContext.database.getData(DataId.StringDataId.create(tContext, File.ID, "/$name")))
        return assertNotNull((sessionContext.resolveProperty(row, propertyRef(File.ContentId.id)) as? TString)?.get())
    }

    private fun TestProxy.read(path: String, kind: String): TByteArray? =
        sessionContext.execute<TByteArray?>(
            operationId = GetStoredText.ID,
            caller = File.create(tContext, path),
            params = mapOf(GetStoredText.Params.KIND to kind.toTString()),
        )
}
