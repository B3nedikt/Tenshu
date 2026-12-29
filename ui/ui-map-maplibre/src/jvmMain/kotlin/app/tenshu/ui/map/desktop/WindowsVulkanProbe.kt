package app.tenshu.ui.map.desktop

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout

/**
 * Whether this PC has a Vulkan device, asked before a Windows map is drawn (`desktop-basemap-renderer.md` §11).
 *
 * ⚠⚠ Without one the engine fails inside its render thread ("Failed to create a Vulkan instance: Unable to find
 * a Vulkan driver"), reports no style failure, and leaves an empty map under an OSM credit. So a window with no
 * device gets "Map not available" instead, the same as a window that cannot present the map. That is a VM with
 * no GPU driver, a Remote Desktop session on some drivers, or a GPU too old for Vulkan.
 *
 * The probe is the loader's own minimum: `vulkan-1.dll` loads, an instance is created, and it lists at least one
 * physical device. It runs once, when a map is first composed (D2), and creates nothing it does not destroy.
 * Any failure, including an exception, answers no. ⚠ The answer is kept for the process: an app started where
 * Vulkan is missing (a Remote Desktop session, say) keeps "Map not available" until it restarts. ⚠ Creating an
 * instance loads every installed driver and implicit layer (~90 ms on a warm PC): the photo map answers it off the
 * UI thread through `MapLibreDesktopBasemap.warmUp` (`photos-places-map.md` §6.1b); the heroes still answer it on
 * the thread that composes the first map. ⚠ It is weaker than the engine's needs: a device that cannot share a texture with the window's Direct3D 12
 * device passes it and still draws nothing (`desktop-basemap-renderer.md` §11).
 */
internal object WindowsVulkanProbe {
    val hasDevice: Boolean by lazy { hasDevice("vulkan-1.dll") }

    internal fun hasDevice(loader: String): Boolean = runCatching { probe(loader) }.getOrDefault(false)

    private fun probe(loader: String): Boolean = Arena.ofConfined().use { arena ->
        // The loader stays loaded (a global arena): the engine loads it again moments later, and some implicit
        // layers misbehave when it is unloaded under them.
        val vulkan = runCatching { SymbolLookup.libraryLookup(loader, Arena.global()) }.getOrNull() ?: return false
        val linker = Linker.nativeLinker()
        fun function(name: String, descriptor: FunctionDescriptor) =
            vulkan.find(name).map { linker.downcallHandle(it, descriptor) }.orElse(null)
        val createInstance = function(
            "vkCreateInstance",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
        ) ?: return false
        val enumerateDevices = function(
            "vkEnumeratePhysicalDevices",
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
        ) ?: return false
        val destroyInstance = function(
            "vkDestroyInstance",
            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS),
        ) ?: return false

        // VkInstanceCreateInfo on x64: 64 bytes, all zero but sType. No application info means Vulkan 1.0, no
        // layers and no extensions: enough to list the devices.
        val createInfo = arena.allocate(INSTANCE_CREATE_INFO_SIZE, 8)
        createInfo.set(ValueLayout.JAVA_INT, 0, STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
        val instanceOut = arena.allocate(ValueLayout.ADDRESS)
        val created = createInstance.invokeWithArguments(createInfo, MemorySegment.NULL, instanceOut) as Int
        if (created != SUCCESS) return false
        val instance = instanceOut.get(ValueLayout.ADDRESS, 0)
        try {
            val count = arena.allocate(ValueLayout.JAVA_INT)
            val listed = enumerateDevices.invokeWithArguments(instance, count, MemorySegment.NULL) as Int
            listed == SUCCESS && count.get(ValueLayout.JAVA_INT, 0) > 0
        } finally {
            destroyInstance.invokeWithArguments(instance, MemorySegment.NULL)
        }
    }

    private const val SUCCESS = 0
    private const val STRUCTURE_TYPE_INSTANCE_CREATE_INFO = 1
    private const val INSTANCE_CREATE_INFO_SIZE = 64L
}
