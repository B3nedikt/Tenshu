package app.tenshu.ui.map.desktop

import kotlin.test.Test
import kotlin.test.assertFalse

class WindowsVulkanProbeTest {
    /** A PC with no Vulkan loader gets "Map not available": the probe answers no, and never throws. */
    @Test
    fun noLoaderMeansNoDevice() {
        assertFalse(WindowsVulkanProbe.hasDevice("tenshu-no-such-vulkan-loader.dll"))
    }

    /** Off Windows there is no `vulkan-1.dll` by that name; the probe must still only answer. */
    @Test
    fun theRealLoaderIsAskedWithoutThrowing() {
        WindowsVulkanProbe.hasDevice("vulkan-1.dll")
    }
}
