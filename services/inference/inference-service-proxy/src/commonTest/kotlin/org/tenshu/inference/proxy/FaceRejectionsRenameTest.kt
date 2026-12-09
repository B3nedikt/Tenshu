package org.tenshu.inference.proxy

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** D6: a rename or merge carries "not Anna" over to the new name, so an answered No stays answered. */
class FaceRejectionsRenameTest {

    private fun no(path: String, name: String) = FaceRejection(path, name, 1, 2, 3, 4)

    @Test
    fun aRenameMovesEveryRejectionOfTheOldNameIgnoringCase() = runTest {
        val rejections = FaceRejections(file = null, path = null)
        rejections.add(listOf(no("/a.jpg", "Anna"), no("/b.jpg", "anna"), no("/c.jpg", "Bob")))

        assertEquals(2, rejections.rename("Anna", "Anne"))

        assertEquals(
            setOf(no("/a.jpg", "Anne"), no("/b.jpg", "Anne"), no("/c.jpg", "Bob")),
            rejections.all().toSet(),
        )
    }

    @Test
    fun aMergeOntoAnAnswerAlreadyGivenKeepsOne() = runTest {
        val rejections = FaceRejections(file = null, path = null)
        rejections.add(listOf(no("/a.jpg", "Anna"), no("/a.jpg", "Anne")))

        rejections.rename("Anna", "Anne")

        assertEquals(listOf(no("/a.jpg", "Anne")), rejections.all())
    }
}
