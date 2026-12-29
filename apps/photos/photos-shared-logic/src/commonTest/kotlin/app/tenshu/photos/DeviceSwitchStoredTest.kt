package app.tenshu.photos

import app.tenshu.photos.settings.stored
import kotlinx.coroutines.test.runTest
import org.tenshu.core.GenericError
import org.tenshu.core.TResult
import org.tenshu.core.TString
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.core.create
import org.tenshu.core.toTString
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * When a switch counts as stored (`photos-feature-onboarding.md` §22). ⚠⚠ Control's refusal is returned,
 * not thrown: taken for stored, the setup sheet's yes is lost with nothing tried again.
 */
class DeviceSwitchStoredTest {

    private val context = TestProxy(createCoreTestRegistry()).tContext

    @Test
    fun aReturnedFailureIsNotStored() = runTest {
        assertFalse(stored { TResult.Failure.create<TString>(context, GenericError.create(context, "the store is not ready")) })
    }

    @Test
    fun aThrowIsNotStored() = runTest {
        assertFalse(stored { error("no channel") })
    }

    @Test
    fun aSuccessIsStored() = runTest {
        assertTrue(stored { TResult.Success.create(context, "row".toTString(context)) })
    }
}
