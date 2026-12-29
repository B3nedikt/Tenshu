package org.tenshu.core.common.schema

import org.tenshu.core.common.TENSHU_CORE_API_FLOOR
import org.tenshu.core.common.TENSHU_CORE_API_VERSION
import org.tenshu.core.common.TENSHU_STORAGE_FORMAT_VERSION
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * `:core`'s API numbers are plain constants, so nothing but this holds what `service(...)`
 * refuses at declaration for a service (`core-schema-fence-relaxation.md` §3.10). Which number a
 * core change owes is the shape baseline's business, as for any service.
 */
class CoreApiNumbersTest {

    @Test
    fun theCoreApiVersionIsNeverBehindTheStorageFormatVersion() {
        assertTrue(
            TENSHU_CORE_API_VERSION >= TENSHU_STORAGE_FORMAT_VERSION,
            "TENSHU_STORAGE_FORMAT_VERSION moved to $TENSHU_STORAGE_FORMAT_VERSION and " +
                "TENSHU_CORE_API_VERSION is still $TENSHU_CORE_API_VERSION. Every data change is an API " +
                "change too: bump TENSHU_CORE_API_VERSION, and TENSHU_CORE_API_FLOOR with it, or an app " +
                "built on the old core is admitted and misreads what was reshaped.",
        )
    }

    @Test
    fun theCoreFloorLiesWithinTheCoreApiVersion() {
        assertTrue(
            TENSHU_CORE_API_FLOOR in 1..TENSHU_CORE_API_VERSION,
            "TENSHU_CORE_API_FLOOR ($TENSHU_CORE_API_FLOOR) must lie in 1..$TENSHU_CORE_API_VERSION",
        )
    }
}
