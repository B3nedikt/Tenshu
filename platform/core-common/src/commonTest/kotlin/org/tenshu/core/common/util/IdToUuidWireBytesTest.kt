package org.tenshu.core.common.util

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * ⚠⚠ **Pins the wire bytes of `idToUuid`.** Every stored row, synced block and IPC frame names its
 * types by these 16 bytes, so a change here is not a refactor — it is a format break with no
 * migration (`core-semantic-permissions.md` SP-D6). The expected values were computed by an
 * independent implementation (Python's `uuid.uuid3` over `uuid3`-style namespace
 * `md5("tenshu")` with version 3 / IETF variant set) and checked against the hashing as it stood
 * before the memo in `core-schema-id-precompute.md` step 1.
 *
 * The lengths straddle MD5's padding edges: namespace (16) + id of 39/40 bytes lands either side
 * of the 56-byte length-field boundary, 47/48 either side of one full block, and 119/120 do the
 * same one block later. Runs on every target, so the JS and iOS lanes are pinned too.
 *
 * `SchemaIdWireBytesEnforcementTest` (system-test-utils) does the same for every id registered
 * in the service graph, against a verbatim copy of the old code.
 */
class IdToUuidWireBytesTest {

    private val pinned = listOf(
        "" to "6600ef72146d33cd97e19c3d1754274c",
        "tenshu" to "f66d02e180cd3857824c709484c32d44",
        "tenshu/core/reference" to "2323a6a801f93450a78fc09010707f40",
        "tenshu/core/list" to "8dca8a3c1e263274b76ef3b2da7da972",
        "tenshu/core/entity" to "28f70b4884c13fc3becc9a941a2d70b1",
        "tenshu/core/string" to "fcc23256897d33619c8fb4eea1046abc",
        "tenshu/test/ünïcödé/日本語" to "000e5226ffda322199899112bcc1fe24",
        "a".repeat(39) to "89bcfe7736a9310cbcf3fca19654968e",
        "b".repeat(40) to "a74b49cae8db3ded88e58defa14e624c",
        "c".repeat(47) to "bcf000bd00c63ebfa130128c943f0fba",
        "d".repeat(48) to "7126ad612475385eb3723efb856ac055",
        "e".repeat(55) to "a91ab76e87b830df812ae3b0f480d6de",
        "f".repeat(56) to "1c3ef4884107317b87501c64b14115c7",
        "g".repeat(64) to "6ea523eeecb938b3930273b2664f43f9",
        "h".repeat(119) to "4bbee3361c143cb1bc77d21cb1fc9dbb",
        "i".repeat(120) to "79c27bad7f6a3c5cb13c7347b04ddd12",
        "tenshu/file/file/field/name" to "f43ffdbe52e43121b1907048171f6fd6",
    )

    @Test
    fun idToUuidBytesAreUnchanged() {
        pinned.forEach { (id, hex) -> assertEquals(hex, idToUuid(id).toHexString(), "idToUuid(\"$id\")") }
    }

    @Test
    fun aSecondLookupAnswersTheSame() {
        // The second pass is served from the memo, not the hash.
        repeat(2) {
            pinned.forEach { (id, hex) -> assertEquals(hex, idToUuid(id).toHexString(), "pass $it: \"$id\"") }
        }
    }

    @Test
    fun aCallerWritingIntoTheResultCannotCorruptTheNextAnswer() {
        val first = idToUuid("tenshu/core/list")
        first.fill(0)
        assertEquals("8dca8a3c1e263274b76ef3b2da7da972", idToUuid("tenshu/core/list").toHexString())
    }

    @Test
    fun aKotlinUuidCarriesTheSameBytes() {
        assertEquals("2323a6a801f93450a78fc09010707f40", idToKotlinUuid("tenshu/core/reference").toHexString().replace("-", ""))
    }
}
