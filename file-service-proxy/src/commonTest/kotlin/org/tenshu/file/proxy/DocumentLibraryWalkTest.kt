package org.tenshu.file.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.TResult
import org.tenshu.core.common.TenshuEnvironment
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.proxy.LocalTaskExecutor
import org.tenshu.core.common.request.LocalRequestChain
import org.tenshu.core.entity.DataId
import org.tenshu.core.file.File
import org.tenshu.core.file.FileService
import org.tenshu.core.file.system.createFolder
import org.tenshu.core.file.system.replaceFile
import org.tenshu.core.file.system.uploadFile
import org.tenshu.file.test.createFileProxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Which files a document pass is offered, and what the content search's read filter answers
 * (`drive-content-search.md` CS-1).
 *
 * ⚠⚠ This walk decides whose text is copied into a plaintext index, and [liveContentIdsAt] decides
 * whose text may be quoted back. A trashed document returned by either is a deletion that did not
 * hold — with the document's words attached.
 */
class DocumentLibraryWalkTest {

    private fun serviceOf(proxy: TestProxy): FileService {
        val executor = LocalTaskExecutor(proxy.executionContext)
        val env = TenshuEnvironment(
            taskExecutor = executor,
            schemaRegistry = proxy.schemaRegistry,
            requestChainFactory = { context -> LocalRequestChain(executor, context) },
            tContext = proxy.tContext,
        )
        return env.getService(FileService.ID)
    }

    private suspend fun FileService.upload(parent: String, name: String, bytes: ByteArray = byteArrayOf(1, 2, 3)) {
        assertTrue(
            defaultFileSystem.uploadFile(parent, name, bytes) is TResult.Success,
            "seeding $parent/$name should succeed",
        )
    }

    private val isText: (String) -> Boolean = { PlainTextExtractor().handles(it) }

    @Test
    fun everyTextFileInTheTreeIsFoundWithItsContentId() = runTest {
        val proxy = createFileProxy(backgroundScope)
        val service = serviceOf(proxy)
        service.defaultFileSystem.createFolder("/Notes")
        service.upload("/", "top.txt")
        service.upload("/Notes", "nested.md")

        val walk = proxy.executionContext.walkDocumentLibrary(isText)

        assertEquals(listOf("/Notes/nested.md", "/top.txt"), walk.files.map { it.path }.sorted())
        assertTrue(walk.files.all { !it.contentId.isNullOrEmpty() }, "an uploaded file carries a content id")
        assertNotEquals(walk.files[0].contentId, walk.files[1].contentId)
        assertTrue(walk.complete)
    }

    /** ⚠⚠ A trashed document is not indexed: otherwise a search quotes a file the user deleted. */
    @Test
    fun trashedDocumentsAreSkipped() = runTest {
        val proxy = createFileProxy(backgroundScope)
        val service = serviceOf(proxy)
        service.defaultFileSystem.createFolder("/Trash")
        service.upload("/", "kept.txt")
        service.upload("/Trash", "deleted.txt")

        val walk = proxy.executionContext.walkDocumentLibrary(isText)

        assertEquals(listOf("/kept.txt"), walk.files.map { it.path })
        assertTrue(walk.complete, "skipping the trash is a decision, not a gap")
    }

    /** What is wanted is the caller's answer about the NAME — the extractors' own list. */
    @Test
    fun onlyTheNamesTheCallerWantsAreReturned() = runTest {
        val proxy = createFileProxy(backgroundScope)
        val service = serviceOf(proxy)
        service.upload("/", "notes.txt")
        service.upload("/", "photo.jpg")
        service.upload("/", "report.pdf")

        assertEquals(listOf("/notes.txt"), proxy.executionContext.walkDocumentLibrary(isText).files.map { it.path })
        assertEquals(
            listOf("/report.pdf"),
            proxy.executionContext.walkDocumentLibrary { it.endsWith(".pdf") }.files.map { it.path },
        )
    }

    /** ⚠⚠ A tree the walk could not read is partial, and a partial walk reconciles nothing. */
    @Test
    fun aRowTheWalkCannotReadMakesItIncomplete() = runTest {
        val proxy = createFileProxy(backgroundScope)
        val service = serviceOf(proxy)
        service.upload("/", "kept.txt")
        assertTrue(proxy.executionContext.walkDocumentLibrary(isText).complete, "precondition")

        proxy.executionContext.database.deleteData(
            DataId.StringDataId.create(context = proxy.tContext, type = File.ID, keyValue = "/"),
        )
        val walk = proxy.executionContext.walkDocumentLibrary(isText)

        assertEquals(emptyList(), walk.files)
        assertFalse(walk.complete)
    }

    /**
     * ⚠⚠ Generalising the walk must not have changed the image walk: the same files, the same
     * order, the same completeness.
     */
    @Test
    fun theImageWalkStillReturnsImagesOnly() = runTest {
        val proxy = createFileProxy(backgroundScope)
        val service = serviceOf(proxy)
        service.defaultFileSystem.createFolder("/Trash")
        service.upload("/", "notes.txt")
        service.upload("/", "photo.jpg")
        service.upload("/Trash", "deleted.jpg")

        val images = proxy.executionContext.walkImageLibrary()

        assertEquals(listOf("/photo.jpg"), images.paths)
        assertTrue(images.complete)
    }

    @Test
    fun aLiveFilesContentIdIsAnsweredAndAMissingOrTrashedOneIsNot() = runTest {
        val proxy = createFileProxy(backgroundScope)
        val service = serviceOf(proxy)
        service.defaultFileSystem.createFolder("/Trash")
        service.upload("/", "kept.txt")
        service.upload("/Trash", "deleted.txt")
        val walked = proxy.executionContext.walkDocumentLibrary(isText).files.single()

        val live = proxy.executionContext.liveContentIdsAt(listOf("/kept.txt", "/Trash/deleted.txt", "/never-existed.txt"))

        assertEquals(mapOf("/kept.txt" to walked.contentId), live)
        assertEquals(emptyMap(), proxy.executionContext.liveContentIdsAt(emptyList()))
    }

    /**
     * ⚠⚠ The half `livePathsAmong` does not have: after an overwrite the path is still live, and
     * carries OTHER content. A caller comparing ids sees that; one asking only "is it live" would
     * quote the old text for the new file.
     */
    @Test
    fun anOverwriteChangesTheContentIdAtTheSamePath() = runTest {
        val proxy = createFileProxy(backgroundScope)
        val service = serviceOf(proxy)
        service.upload("/", "notes.txt", "first".encodeToByteArray())
        val before = assertNotNull(proxy.executionContext.liveContentIdsAt(listOf("/notes.txt"))["/notes.txt"])

        assertTrue(
            service.defaultFileSystem.replaceFile("/", "notes.txt", "second, and different".encodeToByteArray()) is TResult.Success,
        )
        val after = assertNotNull(proxy.executionContext.liveContentIdsAt(listOf("/notes.txt"))["/notes.txt"])

        assertNotEquals(before, after)
        assertTrue("/notes.txt" in proxy.executionContext.livePathsAmong(listOf("/notes.txt")), "the path itself stayed live")
    }

    /** ⚠⚠ A store that cannot answer throws: "no row" from a store mid-wipe is not "all dead". */
    @Test
    fun aStoreThatCannotAnswerThrowsRatherThanSayingEverythingIsDead() = runTest {
        val proxy = createFileProxy(backgroundScope)
        val service = serviceOf(proxy)
        service.upload("/", "kept.txt")
        proxy.executionContext.database.deleteData(
            DataId.StringDataId.create(context = proxy.tContext, type = File.ID, keyValue = "/"),
        )

        assertFailsWith<LivenessUnanswered> { proxy.executionContext.liveContentIdsAt(listOf("/kept.txt")) }
    }
}
