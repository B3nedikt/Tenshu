package app.tenshu.control.di

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Source-text audit of the preview backfill's wiring (`suite-sync-status.md` §14.2, SS-4b), in
 * [ThumbnailBackfillWiringTest]'s shape: every seam is optional and defaults to "do nothing", so an
 * omission compiles and fails only on a phone, as a grid that never fills ahead of the scroll.
 *
 * - `fileServiceProxyImplementationFactory(largePreviewBackfill = …)` — without it the op is a no-op.
 * - `registerLargePreviewBackfillSchedule()` — without it nothing dispatches the op.
 * - the `indexPreviewPullGate` binding — without it the index pass pulls `XLARGE` before the
 *   `LARGE` pass is done (SS-D12).
 */
class LargePreviewBackfillWiringTest {

    @Test
    fun `android and desktop wire the seams, the schedule and the index pull gate`() {
        val violations = MODULES.flatMap { (platform, path) ->
            val module = File(path)
            assertTrue(module.isFile, "the $platform PlatformProxyModule moved; this test is no longer guarding.")
            val text = module.readText()
            buildList {
                val factory = Regex("""(?<![A-Za-z0-9_])fileServiceProxyImplementationFactory\(""").find(text)
                if (factory == null) {
                    add("$platform: no fileServiceProxyImplementationFactory invocation — the scan is stale.")
                } else {
                    val rest = text.substring(factory.range.last + 1)
                    val end = Regex("""\n\s*\?:\s""").find(rest)?.range?.first ?: rest.length
                    if ("largePreviewBackfill = controlLargePreviewBackfill(" !in rest.substring(0, end)) {
                        add("$platform: the file factory is built without `largePreviewBackfill =`, so the pass never runs.")
                    }
                }
                if ("registerLargePreviewBackfillSchedule()" !in text) {
                    add("$platform: registerLargePreviewBackfillSchedule() is never called, so nothing dispatches the pass.")
                }
                if (!Regex("""single<IndexPreviewPullGate>\(named\("indexPreviewPullGate"\)\)""").containsMatchIn(text)) {
                    add("$platform: no indexPreviewPullGate binding, so indexing pulls before the LARGE pass (SS-D12).")
                }
            }
        }
        assertTrue(violations.isEmpty(), "The preview backfill is wired to do nothing:\n" + violations.joinToString("\n"))
    }

    /**
     * The gate is bound per platform but consumed in common code: without `previewPullGate =` on
     * `controlMediaSource(`, the binding exists and nothing asks it (SS-D12).
     */
    @Test
    fun `the media source is handed the index pull gate`() {
        val module = File("src/commonMain/kotlin/app/tenshu/control/di/ProxyModule.kt")
        assertTrue(module.isFile, "ProxyModule moved; this test is no longer guarding.")
        val text = module.readText()
        val call = Regex("""(?<![A-Za-z0-9_.])controlMediaSource\(""").find(text)
        assertTrue(call != null, "ProxyModule no longer calls controlMediaSource( — the scan is stale.")
        val rest = text.substring(call.range.last + 1)
        val args = rest.substring(0, Regex("""\n\s*\)""").find(rest)?.range?.first ?: rest.length)
        assertTrue(
            Regex("""previewPullGate\s*=\s*getOrNull<IndexPreviewPullGate>\(named\("indexPreviewPullGate"\)\)""")
                .containsMatchIn(args),
            "controlMediaSource( is built without the indexPreviewPullGate, so indexing pulls before the LARGE pass (SS-D12).",
        )
    }

    /**
     * ⚠⚠ **iOS deliberately runs no preview backfill yet, and this pins it as a decision.** SS-D9 says
     * unmetered networks only, and iOS wires no metered signal (`MeteredNetworkSignal`'s KDoc): the
     * pass would fetch on cellular. And a `ScheduleItem` there is dispatched by every route-1
     * process's drain loop, so Photos must drive the pass from its own runtime
     * (`suite-sync-status.md` §15). If iOS gains it, this fails and §15's "owed" list is what to update
     * — together with the index pull gate, which must then be contributed there too.
     */
    @Test
    fun `ios runs no preview backfill until it has a metered signal`() {
        val module = File("src/iosMain/kotlin/app/tenshu/control/di/PlatformProxyModule.kt")
        assertTrue(module.isFile, "the iOS PlatformProxyModule moved; this test is no longer guarding.")
        val text = module.readText()
        assertTrue("registerLargePreviewBackfillSchedule()" !in text, "iOS now schedules the preview backfill — see the KDoc.")
        assertTrue("largePreviewBackfill =" !in text, "iOS now wires the preview backfill — see the KDoc.")
        assertTrue("indexPreviewPullGate" !in text, "iOS gates its index pulls on a pass it does not run.")
    }

    private companion object {
        val MODULES = listOf(
            "Android" to "src/androidMain/kotlin/app/tenshu/control/di/PlatformProxyModule.kt",
            "desktop" to "src/desktopMain/kotlin/app/tenshu/control/di/PlatformProxyModule.kt",
        )
    }
}
