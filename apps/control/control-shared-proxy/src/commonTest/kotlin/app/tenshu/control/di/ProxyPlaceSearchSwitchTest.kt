package app.tenshu.control.di

import app.tenshu.control.data.BundledAppIdentityResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.toTBoolean
import org.tenshu.core.toTString
import org.tenshu.preference.DeviceSetting
import org.tenshu.preference.common.preferenceServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The Control half of `forwardGeocode`'s gate (`photos-feature-onboarding.md` §19.3): Photos, and
 * only Photos, with this device's row on. Written the way Photos' preference writes it (an ordinary
 * [DeviceSetting]) and read back through the production gate, so an id or a storage-shape mismatch
 * fails here rather than refusing every lookup on a device.
 */
class ProxyPlaceSearchSwitchTest {

    private val device = "device-a"

    private fun CoroutineScope.proxy(): TestProxy = TestProxy(
        schemaRegistry = createCoreTestRegistry().apply { registerConfig(preferenceServiceCommonModule) },
        coroutineScope = this,
    )

    private suspend fun TestProxy.switchOn(deviceId: String = device, on: Boolean = true) {
        sessionContext.saveData(
            DeviceSetting.create(
                context = tContext,
                deviceId = deviceId,
                preferenceId = PHOTOS_PLACE_SEARCH_ONLINE_PREFERENCE_ID,
                value = on.toTBoolean(tContext),
            ),
        )
    }

    private fun gate(deviceId: String? = device) = photosPlaceSearchSwitch(
        identity = { BundledAppIdentityResolver() },
        currentDeviceId = { deviceId },
    )

    @Test
    fun photosOnAndroidWithTheRowOnIsAllowed() = runTest {
        val proxy = backgroundScope.proxy()
        proxy.switchOn()
        assertTrue(gate()(proxy.clientRegistry.getSessionContext("app.tenshu.photos.android")))
    }

    /**
     * OB-6b: on iOS route 1 this proxy runs inside Photos, whose session carries the route-1 client
     * id; macOS desktop Photos signs with the same identifier (the catalogue's `MacCodeSignature`).
     * ⚠ If that id stopped resolving to Photos, every Apple lookup would be refused and say nothing.
     */
    @Test
    fun photosOnIosRouteOneWithTheRowOnIsAllowed() = runTest {
        val proxy = backgroundScope.proxy()
        proxy.switchOn()
        assertTrue(gate()(proxy.clientRegistry.getSessionContext("app.tenshu.photos.ios")))
    }

    @Test
    fun noRowIsNo() = runTest {
        val proxy = backgroundScope.proxy()
        assertFalse(gate()(proxy.clientRegistry.getSessionContext("app.tenshu.photos.android")))
    }

    @Test
    fun theRowTurnedOffIsNo() = runTest {
        val proxy = backgroundScope.proxy()
        proxy.switchOn(on = false)
        assertFalse(gate()(proxy.clientRegistry.getSessionContext("app.tenshu.photos.android")))
    }

    @Test
    fun anotherAppCannotBorrowPhotosYes() = runTest {
        val proxy = backgroundScope.proxy()
        proxy.switchOn()
        assertFalse(gate()(proxy.clientRegistry.getSessionContext("app.tenshu.timeline.android")))
        assertFalse(gate()(proxy.clientRegistry.getSessionContext("unattested-1234")))
    }

    @Test
    fun anotherDevicesYesSaysNothingHere() = runTest {
        val proxy = backgroundScope.proxy()
        proxy.switchOn(deviceId = "device-b")
        assertFalse(gate()(proxy.clientRegistry.getSessionContext("app.tenshu.photos.android")))
    }

    @Test
    fun noDeviceIdIsNo() = runTest {
        val proxy = backgroundScope.proxy()
        proxy.switchOn()
        assertFalse(gate(deviceId = null)(proxy.clientRegistry.getSessionContext("app.tenshu.photos.android")))
    }

    @Test
    fun aNonBooleanValueIsNo() = runTest {
        val proxy = backgroundScope.proxy()
        proxy.sessionContext.saveData(
            DeviceSetting.create(
                context = proxy.tContext,
                deviceId = device,
                preferenceId = PHOTOS_PLACE_SEARCH_ONLINE_PREFERENCE_ID,
                value = "true".toTString(proxy.tContext),
            ),
        )
        assertFalse(gate()(proxy.clientRegistry.getSessionContext("app.tenshu.photos.android")))
    }
}
