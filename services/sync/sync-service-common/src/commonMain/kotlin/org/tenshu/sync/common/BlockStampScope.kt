package org.tenshu.sync.common

import org.tenshu.core.Data
import org.tenshu.core.common.TENSHU_STORAGE_FORMAT_VERSION
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.proxy.SchemaRegistry
import org.tenshu.core.common.schema.ServiceVersion
import org.tenshu.core.common.schema.VersionVector
import org.tenshu.core.common.schema.containedTypeIds
import org.tenshu.core.core.SchemaProvider
import org.tenshu.core.app.AppService
import org.tenshu.core.collection.list.toList
import org.tenshu.core.core.TContext
import org.tenshu.sync.DataBlockPayload
import org.tenshu.sync.DeltaBatchPayload
import org.tenshu.sync.FileContentManifestPayload
import org.tenshu.sync.SyncDelta
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The block stamp, scoped to what a block holds (`core-schema-fence-relaxation.md` §4.2): the
 * frozen `VersionVector` restricted to the services whose types the payload's values contain,
 * each at this build's data version, plus the core number.
 *
 * A stamp naming every service the emitter has says nothing about one block, so a reader behind
 * on one service cannot tell that service's blocks from the rest. A scoped stamp can be read as
 * "this block is ahead for S iff it names S above my version". It is the same composite with
 * fewer elements, so a reader that predates it reads it as it always has: a service absent from
 * a stamp is one whose types the payload does not carry.
 *
 * What counts as contained: every composite and entity type in the value graph, every constant
 * and value type a service owns ([containedTypeIds]), and the property a wrapper carries a value
 * of. The payload wrapper is itself in the graph, so its service is always named.
 *
 * A runtime that ships ahead of the released apps names a service at its cap where the block
 * holds nothing added since ([RecordedVersionCap]), as the realm's epoch row does.
 *
 * A stamp may name more than the block holds, never less (§4.16):
 *  - a type of a module that registers several services names all of them
 *    (`SchemaRegistry.owningServicesOf`), since nothing says which one it belongs to;
 *  - a value deeper than the walk goes names every service this build declares.
 *
 * ⚠ A type no service owns contributes nothing; the core number covers it.
 * ⚠ Without a [SchemaRegistry] nothing can be attributed, and every stamp is the full vector.
 *
 * Safe to share between sealing threads: both caches are replaced whole, and a lost race costs
 * one repeated lookup.
 */
@OptIn(ExperimentalAtomicApi::class)
class BlockStampScope(
    private val schemas: SchemaProvider,
    private val context: TContext,
    /**
     * Services this runtime stamps below its declared version ([RecordedVersionCap]). Every
     * sealer of one runtime passes the same list, or a reseal undoes what the first seal said.
     */
    versionCaps: List<RecordedVersionCap>,
) {
    private val registry: SchemaRegistry? = schemas as? SchemaRegistry

    /** serviceId to this build's data version. */
    private val declared: Map<String, Int> by lazy {
        registry?.serviceSchemas()?.associate { it.id.get() to it.version }.orEmpty()
    }

    private val capByService: Map<String, RecordedVersionCap> = versionCaps.associateBy { it.serviceId }

    private val fullStamp: ByteArray by lazy { BlockPayloadEnvelope.stampOf(schemas, context) }

    /** typeId to the services of its module. Schema-sized. */
    private val owners = AtomicReference<Map<String, List<String>>>(emptyMap())

    /** Named services and versions to their serialized stamp. A build emits a handful. */
    private val stamps = AtomicReference<Map<Map<String, Int>, ByteArray>>(emptyMap())

    /** The services of [typeId]'s module, remembered. Empty with no registry. */
    fun ownersOf(typeId: String): List<String> = registry?.let { ownersOf(it, typeId) }.orEmpty()

    private fun ownersOf(registry: SchemaRegistry, typeId: String): List<String> =
        owners.load()[typeId]
            ?: registry.owningServicesOf(typeId).also { found -> owners.store(owners.load() + (typeId to found)) }

    /** The services whose types [value] contains. Every declared service when the walk was cut short. */
    fun servicesOf(value: Data): Set<String> = versionsOf(value).keys

    /**
     * The services whose types [value] contains, each at the version its stamp names: this
     * build's, or a cap's where the value holds none of the types added since the cap
     * ([RecordedVersionCap]). Every declared service at its declared version when the walk was
     * cut short, since what was not walked may hold any type.
     */
    fun versionsOf(value: Data): Map<String, Int> {
        val registry = registry ?: return emptyMap()
        // ⚠ A core scalar (a plain string, a number) is answered for by the core number. Counting
        // it would put the app service, which core types are attributed to, in every stamp.
        val serviceOwned = { typeId: String -> ownersOf(registry, typeId).let { it.isNotEmpty() && AppService.ID !in it } }
        var cutShort = false
        val typeIds = containedTypeIds(value, includeScalar = serviceOwned, onCutShort = { cutShort = true })
        if (cutShort) return declared
        val held = typeIds + propertyIdsOf(value)
        return held
            .flatMap { typeId -> ownersOf(registry, typeId) }
            .filter { it in declared }
            .distinct()
            .associateWith { serviceId -> stampedVersionOf(serviceId, held) }
    }

    /** What a block holding [typeIds] requires of a reader of [serviceId]. */
    private fun stampedVersionOf(serviceId: String, typeIds: Collection<String>): Int {
        val declaredVersion = declared.getValue(serviceId)
        val cap = capByService[serviceId] ?: return declaredVersion
        if (typeIds.any { it in cap.typesSince }) return declaredVersion
        return minOf(declaredVersion, cap.version)
    }

    /** The stamp to seal [payload] with. */
    fun stampFor(payload: Data): ByteArray {
        if (registry == null) return fullStamp
        return stampOf(versionsOf(payload))
    }

    /**
     * The properties a payload wrapper carries values of. A property block holds a bare value, so
     * the property's id is the only thing in it that says whose it is.
     */
    private fun propertyIdsOf(value: Data): List<String> = when (value) {
        is DataBlockPayload -> listOfNotNull(value.propertyId?.get())
        is SyncDelta -> listOfNotNull(value.propertyId?.get())
        is FileContentManifestPayload -> listOf(value.propertyId.get())
        is org.tenshu.sync.FileSegmentIndexPayload -> listOf(value.propertyId.get())
        is DeltaBatchPayload -> value.deltas.toList().mapNotNull { it.propertyId?.get() }
        else -> emptyList()
    }

    /** The stamp naming exactly [versions]: a map [versionsOf] returned. */
    fun stampOf(versions: Map<String, Int>): ByteArray {
        if (registry == null) return fullStamp
        stamps.load()[versions]?.let { return it }
        val built = BinarySerializer().serialize(
            VersionVector.create(
                context = context,
                coreVersion = TENSHU_STORAGE_FORMAT_VERSION,
                services = versions.keys.sorted().map { ServiceVersion.create(context, it, versions.getValue(it)) },
            )
        )
        stamps.store(stamps.load() + (versions to built))
        return built
    }
}
