package app.tenshu.control.bench

import app.tenshu.control.di.coreSchemaConfigurations
import org.tenshu.core.common.createCoreTestRegistry
import org.tenshu.core.common.util.idToUuid
import kotlin.test.Test

/**
 * Cold cost of building Control's schema graph on the JVM — the work a cold Control start does
 * on its main thread before `ProxyService` can bind (`core-schema-id-precompute.md` §1).
 * **Skipped unless `TENSHU_SCHEMA_ID_BENCH=1`**; run it alone so the module vals are still
 * uninitialised when it starts:
 *
 * ```
 * TENSHU_SCHEMA_ID_BENCH=1 ./gradlew :control-shared-proxy:desktopTest \
 *     --tests '*CoreSchemaConfigurationsBench*' --rerun
 * ```
 */
class CoreSchemaConfigurationsBench {

    @Test
    fun coldBuildAndRegister() {
        if (System.getenv("TENSHU_SCHEMA_ID_BENCH") != "1") return
        // Warm the hashing code path on a throwaway id so its JIT/class-load cost is not
        // charged to the graph build (the device pays it once either way).
        idToUuid("tenshu/bench/warmup")

        val t0 = System.nanoTime()
        val configs = coreSchemaConfigurations()
        val buildMs = (System.nanoTime() - t0) / 1e6

        val t1 = System.nanoTime()
        val registry = createCoreTestRegistry()
        configs.forEach(registry::registerConfig)
        val anyBytes = configs.first().typeMapping.keys.first()
        registry.getTypeId(anyBytes)
        val registerMs = (System.nanoTime() - t1) / 1e6

        val mappings = configs.sumOf { it.typeMapping.size }
        val distinct = configs.flatMap { it.typeMapping.values }.toSet()

        // Re-hash every distinct id: the per-id cost with everything warm.
        val t2 = System.nanoTime()
        var sink = 0
        repeat(20) { distinct.forEach { sink += idToUuid(it)[0] } }
        val rehashNs = (System.nanoTime() - t2) / (20.0 * distinct.size)

        println(
            "BENCH coreSchemaConfigurations cold=${"%.0f".format(buildMs)}ms " +
                "register+index=${"%.0f".format(registerMs)}ms modules=${configs.size} " +
                "typeMappings=$mappings distinctIds=${distinct.size} " +
                "idToUuid(real ids, warm)=${"%.0f".format(rehashNs)}ns/op sink=$sink",
        )
    }
}
