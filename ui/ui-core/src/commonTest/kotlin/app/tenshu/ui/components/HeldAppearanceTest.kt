package app.tenshu.ui.components

import kotlin.test.Test
import kotlin.test.assertEquals

/** The bars' icons across screens that need them light: `light` stands for the window's setting. */
class HeldAppearanceTest {
    private var light = false
    private val held = HeldAppearance()

    private fun enter() = held.hold {
        val was = light
        light = true
        val restore = { light = was }
        restore
    }

    @Test
    fun aScreenThatEntersBeforeTheLastOneLeavesKeepsTheAppearance() {
        enter() // the viewer
        enter() // the editor, drawn over it
        held.release() // the viewer leaves
        assertEquals(true, light, "the editor still needs it")

        enter() // back to the viewer
        held.release() // the editor leaves
        assertEquals(true, light, "the viewer still needs it")

        held.release()
        assertEquals(false, light, "back to what was there before the first")
    }

    @Test
    fun itCanBeTakenUpAgainAfterEveryoneLeft() {
        enter(); held.release()
        enter()
        assertEquals(true, light)
        held.release()
        assertEquals(false, light)
    }
}
