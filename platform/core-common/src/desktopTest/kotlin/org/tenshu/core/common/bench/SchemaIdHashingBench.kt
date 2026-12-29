package org.tenshu.core.common.bench

import org.tenshu.core.collection.list.TList
import org.tenshu.core.collection.list.toList
import org.tenshu.core.common.SyntheticTestData
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.createTestContext
import org.tenshu.core.common.parser.BinaryParser
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.util.idToUuid
import org.tenshu.core.common.util.md5Hash
import org.tenshu.core.core.dataFactory
import org.tenshu.core.entity.Entity
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The JVM numbers behind `core-schema-id-precompute.md` §2 (step 1). **Skipped unless
 * `TENSHU_SCHEMA_ID_BENCH=1`** — a timing is not a test, and the gate must not pay for it.
 *
 * ```
 * TENSHU_SCHEMA_ID_BENCH=1 ./gradlew :core-common:desktopTest --tests '*SchemaIdHashingBench*' --rerun
 * ```
 * Results print to stdout and land in the test XML's `system-out`.
 */
class SchemaIdHashingBench {

    private val enabled = System.getenv("TENSHU_SCHEMA_ID_BENCH") == "1"

    @Test
    fun idToUuidAndMd5() {
        if (!enabled) return
        // The shape of the real set: ~2,200 distinct ids, each looked up many times.
        val ids = List(2_200) { "tenshu/bench/service/type-$it/field" }
        repeat(3) { round ->
            // First pass over fresh ids: what registration pays per id.
            val freshIds = List(2_200) { "tenshu/bench/round-$round/type-$it/field" }
            val t0 = System.nanoTime()
            var sink = 0
            freshIds.forEach { sink += idToUuid(it)[0] }
            val firstNs = (System.nanoTime() - t0) / freshIds.size

            val iterations = 2_000_000
            ids.forEach { idToUuid(it) }
            val t1 = System.nanoTime()
            for (i in 0 until iterations) sink += idToUuid(ids[i % ids.size])[3]
            val warmNs = (System.nanoTime() - t1).toDouble() / iterations

            val input = "tenshu/core/reference-plus-some-length".encodeToByteArray()
            val t2 = System.nanoTime()
            for (i in 0 until iterations) sink += md5Hash(input)[i and 15]
            val md5Ns = (System.nanoTime() - t2).toDouble() / iterations
            println(
                "BENCH round=$round idToUuid.first=${firstNs}ns/op idToUuid.warm=" +
                    "${"%.1f".format(warmNs)}ns/op md5Hash(38B)=${"%.1f".format(md5Ns)}ns/op sink=$sink",
            )
        }
    }

    @Test
    fun parseAndSerialize() {
        if (!enabled) return
        val registry = createSyntheticTestRegistry()
        val context = createTestContext(registry)
        val serializer = BinarySerializer()
        val parser = BinaryParser(registry, registry)
        // A few hundred entities in a list: a listing page's worth of composites, each with its
        // reference-carrying entity envelope.
        val list = context.dataFactory().createList<Entity<SyntheticTestData>>(
            List(300) { i ->
                Entity.create<SyntheticTestData>(
                    context,
                    SyntheticTestData.Factory.create(context, "row-$i", i.toLong()),
                )
            },
        )
        val bytes = serializer.serialize(list)
        assertEquals(300, (parser.parse(bytes) as TList<*>).toList().size)
        repeat(3) { round ->
            val n = 300
            var sink = 0
            repeat(50) { sink += serializer.serialize(list).size; sink += (parser.parse(bytes) as TList<*>).toList().size }
            val t0 = System.nanoTime()
            repeat(n) { sink += serializer.serialize(list).size }
            val serUs = (System.nanoTime() - t0) / n / 1_000.0
            val t1 = System.nanoTime()
            repeat(n) { sink += (parser.parse(bytes) as TList<*>).toList().size }
            val parseUs = (System.nanoTime() - t1) / n / 1_000.0
            println(
                "BENCH round=$round payload=${bytes.size}B (300 entities) serialize=" +
                    "${"%.0f".format(serUs)}us/op parse=${"%.0f".format(parseUs)}us/op sink=$sink",
            )
        }
    }
}
