package app.tenshu.drive.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [inRankOrder]: the picture index ranks paths, the file plane returns rows in tree order, and the
 * search bar must show the index's order over the file plane's rows.
 */
class PictureSearchRankOrderTest {

    private fun file(path: String) =
        FileModel.File(path, path.substringAfterLast('/'), "1 MB", FileIcon.GenericFile)

    @Test
    fun rowsComeBackInTheOrderTheIndexRankedThem() {
        val ranked = listOf("/z/best.jpg", "/a/second.jpg", "/m/third.jpg")
        val rows = listOf(file("/a/second.jpg"), file("/m/third.jpg"), file("/z/best.jpg"))

        assertEquals(ranked, inRankOrder(ranked, rows).map { it.path })
    }

    @Test
    fun aRankedPathWithNoRow_isDropped_notShownAsARowThatOpensNothing() {
        val ranked = listOf("/gone.jpg", "/here.jpg")

        assertEquals(listOf("/here.jpg"), inRankOrder(ranked, listOf(file("/here.jpg"))).map { it.path })
    }

    @Test
    fun aTrashedPicture_isNotASearchResult() {
        val ranked = listOf("/Trash/deleted.jpg", "/kept.jpg")
        val rows = listOf(file("/Trash/deleted.jpg"), file("/kept.jpg"))

        assertEquals(listOf("/kept.jpg"), inRankOrder(ranked, rows).map { it.path })
    }

    @Test
    fun aPathThatNamesAFolderNow_isNotAPictureHit() {
        val folder = FileModel.Folder("/was-a-picture.jpg", "was-a-picture.jpg", "0 files", FileIcon.Folder)

        assertEquals(
            listOf("/kept.jpg"),
            inRankOrder(listOf("/was-a-picture.jpg", "/kept.jpg"), listOf(folder, file("/kept.jpg"))).map { it.path },
        )
    }

    @Test
    fun aRowTheIndexDidNotRank_isNotAdded() {
        assertTrue(inRankOrder(emptyList(), listOf(file("/stray.jpg"))).isEmpty())
    }
}
