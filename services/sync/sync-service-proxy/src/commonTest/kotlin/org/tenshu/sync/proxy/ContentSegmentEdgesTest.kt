package org.tenshu.sync.proxy

import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.content.ContentDeclarations
import org.tenshu.core.common.content.ContentEdge
import org.tenshu.core.common.content.ContentSegment
import org.tenshu.core.common.content.ContentSegmentBytes
import org.tenshu.core.common.content.LargestSegmentedContentBytes
import org.tenshu.core.common.content.MaxContentSegments
import org.tenshu.core.common.content.StoredContentReferences
import org.tenshu.core.common.content.contentEdgeOf
import org.tenshu.core.common.content.contentSegmentCount
import org.tenshu.core.common.content.contentSegmentsOf
import org.tenshu.core.common.content.segmentContentId
import org.tenshu.core.common.content.segmentOfPropertyId
import org.tenshu.core.common.content.segmentPropertyId
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.impl.UnixInstantDto
import org.tenshu.core.common.proxy.SchemaRegistry
import org.tenshu.core.common.util.FileContentChunkSizeBytes
import org.tenshu.core.common.util.LargestUploadBytes
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.ContentId
import org.tenshu.core.file.Data
import org.tenshu.core.file.File
import org.tenshu.core.file.Size
import org.tenshu.core.file.Thumbnail
import org.tenshu.core.health.ContentId
import org.tenshu.core.health.Workout
import org.tenshu.core.trait.ContentDerivationKind
import org.tenshu.file.common.fileServiceCommonModule
import org.tenshu.health.common.healthServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * `file-large-file-segments.md` §3: content over one content object is several, and the row names
 * each as an edge.
 *
 * ⚠⚠ The golden ids are the load-bearing half: a segment's id addresses its manifest and is in every
 * chunk's associated data, so a derivation that moves strands every stored segment. They were
 * computed outside Kotlin (Python's `hashlib.sha256(b"segment:cid-golden:<k>")`).
 */
class ContentSegmentEdgesTest {

    private val goldenSegmentIds = mapOf(
        0 to "c3212e7b512111275f29e28d61f7fe7657795800f1b63fc96cfc375d4948281f",
        1 to "561920fb7eb9f9ba564224c5950adf6ad8efb73eec84f073983331389559be81",
        247 to "208f07af14cd082a49079eef5471f0e8a9ba62d5fead23f652673261a8eda773",
    )

    private fun proxy() = TestProxy(
        schemaRegistry = createSyntheticTestRegistry().apply {
            registerConfig(fileServiceCommonModule)
            registerConfig(healthServiceCommonModule)
        },
    )

    private fun TestProxy.registry() = sessionContext.schemaProvider as SchemaRegistry

    private fun TestProxy.file(path: String, contentId: String?, size: Long?): Entity<File> =
        Entity.create<File>(context = tContext, composite = File.create(tContext, path)) {
            contentId?.let { set(File.ContentId, it) }
            size?.let { set(File.Size, it) }
        }

    @Test
    fun aSegmentsIdIsTheGoldenOne_byteForByte() {
        for ((index, golden) in goldenSegmentIds) assertEquals(golden, segmentContentId("cid-golden", index), "$index")
    }

    @Test
    fun theProductionCutIsTheLargestSingleUpload_onAChunkBoundary() {
        assertEquals(LargestUploadBytes, ContentSegmentBytes)
        assertEquals(0L, ContentSegmentBytes % FileContentChunkSizeBytes, "one hasher folds across a boundary")
        assertEquals(4_032L * 2 * 1024 * 1024, ContentSegmentBytes, "part of the address: it never moves")
    }

    @Test
    fun contentAtTheCutIsOneObject_andOneByteMoreIsTwoSegments() {
        assertEquals(0, contentSegmentCount(0, 100))
        assertEquals(0, contentSegmentCount(100, 100))
        assertEquals(
            listOf(
                ContentSegment(0, segmentContentId("c", 0), offset = 0, size = 100),
                ContentSegment(1, segmentContentId("c", 1), offset = 100, size = 1),
            ),
            contentSegmentsOf("c", 101, segmentBytes = 100),
        )
        val three = contentSegmentsOf("c", 300, segmentBytes = 100)
        assertEquals(listOf(100L, 100L, 100L), three.map { it.size })
        assertEquals(300L, three.sumOf { it.size })
    }

    @Test
    fun theSegmentsCoverTheContentExactlyOnce_atTheProductionCut() {
        val size = 3 * ContentSegmentBytes + 5
        val segments = contentSegmentsOf("c", size)
        assertEquals(4, segments.size)
        var next = 0L
        for (segment in segments) {
            assertEquals(next, segment.offset)
            next += segment.size
        }
        assertEquals(size, next)
        assertEquals(5L, segments.last().size)
    }

    @Test
    fun aSizeNoUploadCouldHaveMade_isOneObject_andNeverThrows() {
        // ⚠ A row is applied as a peer wrote it, and its edges are asked on the saving thread.
        for (size in listOf(Long.MAX_VALUE, Long.MAX_VALUE - ContentSegmentBytes, Long.MIN_VALUE, -1L, LargestSegmentedContentBytes + 1)) {
            assertEquals(0, contentSegmentCount(size), "$size")
            assertTrue(contentSegmentsOf("c", size).isEmpty(), "$size")
        }
        assertEquals(MaxContentSegments, contentSegmentCount(LargestSegmentedContentBytes))
        assertEquals(0, contentSegmentCount(Long.MAX_VALUE, segmentBytes = 1))

        val proxy = proxy()
        val declarations = ContentDeclarations.of(proxy.registry())
        val declared = declarations.byReceiver.getValue(File.ID).size
        assertEquals(declared, assertNotNull(declarations.edgesOf(proxy.file("/a", "cid", Long.MAX_VALUE))).size)
    }

    @Test
    fun aFileOfEverySegment_stillFitsOnePush() {
        // `MAX_PUSHED_EDGES` in the relay's `SyncRouting.kt`: over it the push is refused, every time.
        val declarations = ContentDeclarations.of(proxy().registry())
        val edges = assertNotNull(declarations.edgesOf(proxy().file("/a", "cid", LargestSegmentedContentBytes)))
        assertEquals(declarations.byReceiver.getValue(File.ID).size + MaxContentSegments, edges.size)
        assertTrue(edges.size <= 256, "${edges.size} edges: a property added to File lowers MaxContentSegments")
    }

    @Test
    fun atTheProductionCut_oneByteOverIsTwoSegments() {
        val proxy = proxy()
        val declarations = ContentDeclarations.of(proxy.registry())
        fun segments(size: Long) = assertNotNull(declarations.edgesOf(proxy.file("/a", "cid", size)))
            .count { segmentOfPropertyId(it.propertyId) != null }
        assertEquals(0, segments(ContentSegmentBytes))
        assertEquals(2, segments(ContentSegmentBytes + 1))
    }

    @Test
    fun aSegmentsPropertyIdRoundTrips_andNothingElseParsesAsOne() {
        val id = segmentPropertyId(File.Data.id, 12)
        assertEquals(File.Data.id to 12, segmentOfPropertyId(id))
        assertNull(segmentOfPropertyId(File.Data.id))
        assertNull(segmentOfPropertyId("${File.Data.id}/segment/"))
        assertNull(segmentOfPropertyId("${File.Data.id}/segment/x"))
        assertNull(segmentOfPropertyId("${File.Data.id}/segment/-1"))
        assertNull(segmentOfPropertyId("${File.Data.id}/segment/01"), "one spelling per segment")
        assertNull(segmentOfPropertyId("/segment/1"))
    }

    @Test
    fun aFileOfOneObject_hasExactlyTheEdgesItAlwaysHad() {
        val proxy = proxy()
        val declarations = ContentDeclarations.of(proxy.registry(), segmentBytes = 100)
        val declared = declarations.byReceiver.getValue(File.ID).size
        for (size in listOf(null, 0L, 100L)) {
            val edges = assertNotNull(declarations.edgesOf(proxy.file("/a", "cid", size)))
            assertEquals(declared, edges.size, "size $size")
            assertTrue(edges.none { segmentOfPropertyId(it.propertyId) != null })
        }
    }

    @Test
    fun aLargerFile_namesEverySegment_afterItsOwnEdges_neverRegenerable() {
        val proxy = proxy()
        val declarations = ContentDeclarations.of(proxy.registry(), segmentBytes = 100)
        val declared = declarations.byReceiver.getValue(File.ID).size
        val edges = assertNotNull(declarations.edgesOf(proxy.file("/a", "cid", 250)))

        assertEquals("cid", edges.single { it.propertyId == File.Data.id }.contentId, "the index sits at the content id")
        assertEquals(
            listOf(0, 1, 2).map { ContentEdge(segmentPropertyId(File.Data.id, it), segmentContentId("cid", it), regenerable = false) },
            edges.drop(declared),
        )
        assertEquals(edges.size, edges.map { it.propertyId }.toSet().size, "the relay refuses a property named twice")
    }

    @Test
    fun aRowThatNamesNoContent_hasNoSegments_whateverItsSize() {
        val proxy = proxy()
        val declarations = ContentDeclarations.of(proxy.registry(), segmentBytes = 100)
        val edges = assertNotNull(declarations.edgesOf(proxy.file("/a", contentId = null, size = 250)))
        assertTrue(edges.all { it.contentId == null })
        assertTrue(edges.none { segmentOfPropertyId(it.propertyId) != null })
    }

    @Test
    fun aTypeThatBindsNoSize_isNeverSegmented() {
        val proxy = proxy()
        val workout = Entity.create<Workout>(
            context = proxy.tContext,
            composite = Workout.create(
                context = proxy.tContext, workoutId = "w", activityType = "run", source = "test",
                start = UnixInstantDto(1_000L), end = UnixInstantDto(2_000L), durationSec = 1_000L,
            ),
        ) { set(Workout.ContentId, "cid") }
        val edges = assertNotNull(ContentDeclarations.of(proxy.registry(), segmentBytes = 1).edgesOf(workout))
        assertEquals(1, edges.size)
    }

    @Test
    fun aSegmentsPropertyId_declaresItsDerivation_onlyUnderAPrimaryProperty() {
        val registry = proxy().registry()
        val declaration = assertNotNull(ContentDeclarations.declarationOf(registry, segmentPropertyId(File.Data.id, 3)))
        assertEquals(ContentDerivationKind.Derived, declaration.kind)
        assertFalse(declaration.regenerable)
        assertEquals(segmentContentId("cid", 3), declaration.contentIdFor("cid"))

        assertNull(ContentDeclarations.declarationOf(registry, segmentPropertyId(File.Thumbnail.id, 0)), "a thumbnail has no segments")
        assertNull(ContentDeclarations.declarationOf(registry, segmentPropertyId("no/such/property", 0)))
    }

    @Test
    fun theOneEdgeOfASegmentsPropertyId_isThatSegment() {
        val proxy = proxy()
        val edge = assertNotNull(contentEdgeOf(proxy.registry(), proxy.file("/a", "cid", ContentSegmentBytes + 1), segmentPropertyId(File.Data.id, 1)))
        assertEquals(ContentEdge(segmentPropertyId(File.Data.id, 1), segmentContentId("cid", 1), regenerable = false), edge)
    }

    @Test
    fun theOneEdgeOfASegmentTheRowDoesNotHave_isNone() {
        val proxy = proxy()
        val small = proxy.file("/a", "cid", 10)
        assertNull(assertNotNull(contentEdgeOf(proxy.registry(), small, segmentPropertyId(File.Data.id, 7))).contentId)
        val large = proxy.file("/a", "cid", ContentSegmentBytes + 1)
        assertNotNull(assertNotNull(contentEdgeOf(proxy.registry(), large, segmentPropertyId(File.Data.id, 1))).contentId)
        assertNull(assertNotNull(contentEdgeOf(proxy.registry(), large, segmentPropertyId(File.Data.id, 2))).contentId)
    }

    @Test
    fun aBareSaveOverAnOrdinaryFile_keepsItsSize_andAddsNoEdge() {
        val proxy = proxy()
        proxy.sessionContext.saveData(proxy.file("/a", "cid", 10))
        val kept = StoredContentReferences(proxy.registry(), proxy.sessionContext.database, proxy.tContext)
            .keptAcross(File.create(proxy.tContext, "/a")) { proxy.sessionContext.getDataId(it) }
        val declarations = ContentDeclarations.of(proxy.registry())
        assertEquals(declarations.byReceiver.getValue(File.ID).size, assertNotNull(declarations.edgesOf(kept)).size)
        assertEquals(10L, (kept as Entity<*>).getProperty<org.tenshu.core.number.TInteger>(File.Size.id)?.get())
    }

    @Test
    fun aBareSaveOverALargeFile_keepsTheSizeWithTheContentId_soItsSegmentsStayNamed() {
        val proxy = proxy()
        val stored = proxy.file("/a", "cid", 250)
        proxy.sessionContext.saveData(stored)
        val bare = File.create(proxy.tContext, "/a")

        val kept = StoredContentReferences(proxy.registry(), proxy.sessionContext.database, proxy.tContext)
            .keptAcross(bare) { proxy.sessionContext.getDataId(it) }

        val edges = assertNotNull(ContentDeclarations.of(proxy.registry(), segmentBytes = 100).edgesOf(kept))
        assertEquals(3, edges.count { segmentOfPropertyId(it.propertyId) != null })
    }
}
