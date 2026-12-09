package app.tenshu.drive.ui.navigation

import kotlin.test.Test
import kotlin.test.assertEquals

class MovePickerBackStackTest {

    private val sources = listOf("/a/b/c/photo.jpg")

    private fun pickerStack(vararg folders: String): MutableList<Destination> =
        (listOf<Destination>(Destination.Home) + folders.map { Destination.MovePicker(sources, it) })
            .toMutableList()

    @Test
    fun popsToTheTappedAncestorsLevel() {
        val stack = pickerStack("/", "/a", "/a/b", "/a/b/c")

        stack.popMovePickerTo("/a")

        assertEquals(pickerStack("/", "/a"), stack)
    }

    @Test
    fun aPathWithNoLevelOnTheStackPopsNothing_ratherThanClosingThePicker() {
        val stack = pickerStack("/", "/a", "/a/b")

        stack.popMovePickerTo("/elsewhere")

        assertEquals(pickerStack("/", "/a", "/a/b"), stack)
    }

    @Test
    fun neverPopsAnEntryThatIsNotAPickerLevel() {
        val stack = mutableListOf<Destination>(Destination.MovePicker(sources, "/"), Destination.Home)

        stack.popMovePickerTo("/")

        assertEquals(listOf(Destination.MovePicker(sources, "/"), Destination.Home), stack)
    }
}
