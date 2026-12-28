package org.tenshu.sync.common

/**
 * Records [serviceId] in a realm's epoch as [version], although this device declares a higher one
 * (`core-schema-evolution.md` §7.12).
 *
 * The epoch is what stops an older device from pulling, so a runtime that ships ahead of the released
 * apps stops every one of them with its first write. Where the versions since [version] only ADDED
 * types, a write without any of them has the bytes an app at [version] writes itself, and [version] is
 * the true answer to "what must a reader understand".
 *
 * A block's stamp follows the same rule ([BlockStampScope]): the epoch stops a pull, the stamp
 * holds or fences block by block, and a cap that reached only one of them would leave the other
 * stopping the apps it exists for.
 *
 * ⚠⚠ Only for additive steps: [typesSince] names every stored type added after [version], and a write
 * containing one records the declared version. A step that changed an existing type's layout cannot be
 * capped. `scripts/check-web-schema-versions.py` holds both against the released apps' own layouts.
 */
class RecordedVersionCap(
    val serviceId: String,
    val version: Int,
    val typesSince: Set<String>,
)
