package app.tenshu.ui.map

import org.maplibre.compose.map.RenderBackend
import org.maplibre.compose.map.RenderOptions

/**
 * How every Android map in this module renders: with OpenGL ES.
 *
 * ⚠⚠ maplibre-compose 0.22 picks the backend per map, and its default on Android is Vulkan wherever
 * the device advertises Vulkan 1.1 (OpenGL ES elsewhere). Once picked there is no fallback: a device or
 * emulator that advertises Vulkan but renders it badly draws no map. OpenGL ES is what this module has rendered with since 0.15 (then the
 * `maplibre-compose-runtime-opengl-android` artifact): it exists on every API level the apps ship to
 * (minSdk 24) and on the smoke gate's SwiftShader emulator (`scripts/android-smoke.sh`). Moving to
 * Vulkan is a separate change, with its own device and emulator checks.
 */
internal val AndroidMapRenderOptions: RenderOptions = RenderOptions(RenderOptions.Standard) {
    renderBackend = RenderBackend.OpenGl
}
