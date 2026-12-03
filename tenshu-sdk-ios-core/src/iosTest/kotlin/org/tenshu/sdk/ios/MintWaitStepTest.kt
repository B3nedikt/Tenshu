package org.tenshu.sdk.ios

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [mintWaitStep]: one step of a wait for the system session's mint
 * (`sync-runtime-process-owner.md`, "As built (P2c)"). The thread inside that initialisation may
 * be parked at the shared store's gate, which only the main thread reopens, so the main thread's
 * step asks for the store's protection itself, as its own refused access would.
 */
class MintWaitStepTest {

    private class Step(private val protected: Boolean) {
        var asked = 0
        val pauses = ArrayList<Long>()

        fun run(isMainThread: Boolean) = mintWaitStep(
            isMainThread = isMainThread,
            protect = {
                asked++
                protected
            },
            pause = { pauses += it },
        )
    }

    @Test
    fun onTheMainThread_theStepAsksForTheProtection_whichReopensTheGate() {
        val step = Step(protected = true)

        step.run(isMainThread = true)

        assertEquals(1, step.asked)
        assertEquals(listOf(MINT_WAIT_MS), step.pauses)
    }

    @Test
    fun onTheMainThread_refusedTheProtection_theStepPausesAsTheGatesOwnRetryDoes() {
        val step = Step(protected = false)

        step.run(isMainThread = true)

        assertEquals(1, step.asked)
        assertEquals(listOf(MINT_WAIT_UNPROTECTED_MS), step.pauses)
    }

    @Test
    fun offTheMainThread_theStepOnlyPauses() {
        val step = Step(protected = false)

        step.run(isMainThread = false)

        assertEquals(0, step.asked, "a thread that is not the main thread may not take the implicit token while latched")
        assertEquals(listOf(MINT_WAIT_MS), step.pauses)
    }
}
