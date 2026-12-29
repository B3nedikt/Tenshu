package org.tenshu.sync.proxy

import org.tenshu.core.common.content.contentSegmentBytes
import org.tenshu.core.TenshuException
import org.tenshu.sync.ReadNeedsUpdateError
import org.tenshu.core.Composite
import org.tenshu.core.Data
import org.tenshu.core.common.parser.BinaryParser
import org.tenshu.sync.common.keyScopedManifestRefOf
import org.tenshu.sync.common.manifestKeyTag
import org.tenshu.core.common.proxy.RefusedFilePathException
import org.tenshu.core.common.proxy.SessionContext
import org.tenshu.core.common.proxy.SchemaRegistry
import org.tenshu.core.common.schema.migration.PayloadUpcaster
import org.tenshu.core.common.util.HlcStamp
import org.tenshu.core.common.util.HLCManager
import org.tenshu.core.time.HybridLogicalClock
import org.tenshu.core.common.proxy.DELETE_CASCADE_SLICE_ROWS
import org.tenshu.core.common.proxy.WriteOrigin
import org.tenshu.core.common.proxy.externalPropertyWriter
import org.tenshu.core.common.util.compare
import org.tenshu.core.core.dataFactory
import org.tenshu.core.entity.DataId
import org.tenshu.core.entity.DataId.StringDataId
import org.tenshu.core.entity.Entity
import org.tenshu.core.entity.getDataIdHash
import org.tenshu.core.id
import org.tenshu.core.schema.isSubtypeOf
import org.tenshu.core.number.TInteger
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.core.trait.ConflictStrategy
import org.tenshu.core.trait.Syncable
import org.tenshu.core.common.util.sha256
import org.tenshu.identity.Device
import org.tenshu.identity.EntitlementSignature
import org.tenshu.identity.EntitlementUnverifiedError
import org.tenshu.core.collection.list.toList
import org.tenshu.sync.DeltaBatchPayload
import org.tenshu.sync.DeleteBlock
import org.tenshu.core.common.content.segmentContentId
import org.tenshu.sync.FileContentManifestPayload
import org.tenshu.sync.FileSegmentIndexPayload
import org.tenshu.sync.SyncBlock
import org.tenshu.sync.DataBlockPayload
import org.tenshu.sync.common.BlockPayloadEnvelope
import org.tenshu.sync.common.EnvelopeAuth
import org.tenshu.sync.common.RetiredRealmKeys
import org.tenshu.sync.common.SemanticMerger
import org.tenshu.sync.common.SemanticMergerRegistry
import org.tenshu.sync.common.SubtreeReapOrdering
import org.tenshu.sync.common.SyncManager
import org.tenshu.sync.common.SyncMetadata

/**
 * Pseudo-operation id for errors raised during *ingest*, which has no invoking operation.
 * ⚠ Named rather than blank so the error stream stays greppable by origin — a blank id would
 * collapse ingest failures in with everything else that has no operation.
 */
private const val ENTITLEMENT_VERIFY_OPERATION_ID = "tenshu/sync/ingest/entitlementVerify"

/**
 * D-c skew allowance (`sync-envelope-authentication.md` §3.5): a retired-key block is accepted when
 * its HLC physical time is below `retiredAt` plus this. Covers writes queued by a member's clock
 * slightly ahead of the rotating device's, at the cost of five minutes of backdating headroom.
 */
internal const val RETIRED_KEY_SKEW_MS: Long = 5 * 60 * 1000L

/**
 * Component responsible for decrypting, parsing, and saving SyncBlocks to the local database.
 *
 * Tombstones (DeleteBlock) take a separate ingest path via [processDeleteBlock]. Entities that
 * have been tombstoned at HLC ≥ an incoming SyncBlock's HLC are short-circuited in
 * [resolveConflictAndSave] before the merger runs.
 */
class SyncProcessor(
    private val sessionContext: SessionContext,
    private val syncManager: SyncManager,
    private val cryptoManager: SyncCryptoManager,
    private val mergerRegistry: SemanticMergerRegistry = SemanticMergerRegistry(),
    /**
     * EI-1: the ONE resolver the whole sync layer names entities with.
     *
     * ⚠⚠ Injected rather than built here, because two independently-built resolvers gave one entity
     * two names: this one saw `realmRegistry` and `SyncProcessor`'s did not, so a shared-realm
     * entity was named under the shared key by the emit and the personal key by the ingest.
     */
    /**
     * The ONE resolver the whole sync layer names entities with.
     *
     * ⚠⚠ **Required, with no default.** A nullable one lets a caller omit it and get a realm-BLIND
     * rebuild — which names a shared-realm entity under the personal key while the emit side uses
     * the shared one. The registry below provably closes over a resolver the caller supplied.
     */
    private val wireIdResolver: WireIdResolver,
    private val tombstoneRegistry: TombstoneRegistry = TombstoneRegistry(
        sessionContext,
        // ⚠⚠ The default registry MUST name entities the way this processor does. Building one
        // without a naming is what let an index and its reader disagree, and the failure was
        // resurrection rather than an assertion.
        // ⚠⚠ ONE resolver, captured — not `{ WireIdResolver(...).ofOrNull(it) }`, which built a new
        // one per call and so paid an HKDF for every indexed row. That is the object store's hot
        // path: it was slow enough to take the test JVM down.
        wireIdFor = wireIdResolver::ofOrNull,
    ),
    /**
     * Two-plane file-content read path (`docs/adr/0017-file-content-two-plane-channel.md`
     * P2). Null in legacy/test wirings without a content store — a
     * received [FileContentManifestPayload] then stays a clean no-op
     * (the documented P1→P2 gap; the legacy single-block path, where
     * still wired, is unaffected). Non-null wirings apply the manifest
     * **only** on the suspend OnDemand path ([processSyncBlockAsync]);
     * the eager non-suspend drain ([processSyncBlock]) never fetches
     * chunk bytes — that is what keeps selective-fetch intact.
     */
    private val manifestApplier: FileContentManifestApplier? = null,
    /**
     * SR-M.1b-pull (`sync-multi-realm-runtime.md`): when non-null, this processor
     * decrypts inbound blocks under a *fixed* realm's symmetric keys instead of
     * the device's personal realm (`syncManager.currentRealmContext()`).
     * [RealmRegistry] builds one such processor per shared realm so each realm's
     * ingest is structurally isolated — there is no per-block key selection in the
     * crypto hot path; a processor only ever holds one realm's key. `null` (the
     * default) = the personal processor, byte-identical to the single-realm world.
     */
    private val realmKeys: SyncCryptoManager.DerivedKeys? = null,
    /**
     * GR-7 retained keyring (`shared-realm-membership-grant.md` §13.4): this shared
     * realm's *retired* keys, each with its retirement time. After a member-removal
     * rotation, blocks written under the old `Kr` stay encrypted under it (ADR-0017,
     * no bulk re-encryption), so [decryptAndParse] tries [realmKeys] first and falls
     * back across these on AEAD failure. Empty for the personal realm (never rotates)
     * and a freshly-registered shared realm; the per-realm processor factory supplies
     * `RealmContext.retiredKeys`.
     *
     * ⭐ D-c (`sync-envelope-authentication.md` §3.5): a block that opens only under a retired
     * key is accepted only if its HLC predates that key's retirement (+[RETIRED_KEY_SKEW_MS]) —
     * otherwise a removed member would keep authoring power for ever.
     */
    private val realmRetiredKeys: List<RetiredRealmKeys> = emptyList(),
    /**
     * GR-7: called when a **shared-realm** block opens under no key this processor holds — the sign this device was
     * not sent a newer realm key (its re-key expired in the mailbox, or it was offline past the TTL). ⚠ Only a hint:
     * a forged or corrupt block looks the same, so all it may cause is a rate-limited request for the current key,
     * whose answer is checked like any re-key (`SharedRealmGrantManager.applyRekey`).
     */
    private val onUnopenableBlock: ((blockPhysicalTime: Long) -> Unit)? = null,
    /**
     * SR-M.1b-pull: the HLC this processor advances on every ingested block. A
     * shared realm keeps its own clock so a shared-realm block never bumps the
     * personal HLC (which would leak shared-realm activity into the personal
     * realm's tip). `null` (the default) ⇒ the personal `syncManager.hlcManager`.
     */
    private val realmHlcManager: HLCManager? = null,
    /**
     * Puts back content whose blobs the relay has freed, when this device still has the plaintext
     * (`drive-upload-stop-and-reclamation.md` §4.18). `null` — the default — leaves a dangling
     * reference as it is: the file does not surface and the resolve retries.
     */
    private val contentRepair: ContentRepair? = null,
    /**
     * The shared realm this processor ingests, set exactly when [realmKeys] is: a processor holding a
     * realm's key always enforces that realm's [RealmWriteBoundary].
     */
    private val realmId: String? = null,
    /**
     * Sets aside a block this build cannot read yet, or one of a held service
     * (`core-schema-fence-relaxation.md` §4.3). `null` ingests every block that opens, as a
     * processor built without one always did.
     */
    internal val schemaHold: SchemaHold? = null,
    /** Where content is cut into segments; anything but the default is a test's. */
    private val contentSegmentBytes: Long = sessionContext.context.contentSegmentBytes(),
) {

    init {
        require((realmKeys == null) == (realmId == null)) { "A shared-realm processor needs both its keys and its id" }
    }

    private val writeBoundary: RealmWriteBoundary? = realmId?.let { RealmWriteBoundary(it, sessionContext) }

    /**
     * The tombstones and reap points this processor records, read by `SliceSnapshotReader` so a slice
     * never recreates a row the drain already deleted (`sync-device-catch-up.md` §11.4.4).
     */
    internal val deletionPoints: SubtreeReapOrdering get() = tombstoneRegistry

    /**
     * EI-1: an entity's relay-visible name. ⚠⚠ Every row keyed here is compared against a value
     * that arrived from the relay — `SyncMetadata`'s HLC, `LocalWriteMetadata`'s protection, a
     * tombstone's target — so all of them use the wire name. Keying some locally and some on the
     * wire is the bug class this seam removes: the two never match, and nothing says so.
     */
    private val wireIds = wireIdResolver
    private val parser = BinaryParser(
        sessionContext.schemaProvider,
        sessionContext.context.dataFactory()
    )

    /**
     * E2c history upcast (`core-schema-evolution.md` §8.2): built lazily, and
     * ONLY when the registered module graph carries migration chains — with
     * none registered the stamp is never even parsed and ingest is byte-for-byte
     * the pre-E2c path. ⚠ Production graphs do register chains (core, sync,
     * calendar, health, mia), so that branch is the exception. Requires the
     * schema provider to be a [SchemaRegistry] (every production wiring;
     * chains ride module registration, so a bare provider cannot have any).
     *
     * deviceId for [org.tenshu.core.common.schema.migration.MigrationContext]:
     * the realm context's device id, read per migration invocation — the
     * honest source this processor can reach (`SyncManager.currentRealmContext`;
     * a shared-realm processor shares the device identity). Empty only before
     * the realm is enabled, when nothing decrypts anyway.
     */
    private val payloadUpcaster: PayloadUpcaster? by lazy {
        val schemas = sessionContext.schemaProvider as? SchemaRegistry ?: return@lazy null
        if (schemas.schemaMigrations().isEmpty()) return@lazy null
        PayloadUpcaster(
            live = schemas,
            context = sessionContext.context,
            deviceIdProvider = { syncManager.currentRealmContext()?.deviceId ?: "" },
        )
    }

    /** The HLC this processor advances — the realm's own clock, else the personal one. */
    private fun hlcManager(): HLCManager = realmHlcManager ?: syncManager.hlcManager

    /**
     * Roster "last seen" ([DeviceLastSeenRecorder]) — fed from the same block HLCs the clock is
     * advanced with, so it costs no wire field and no extra read.
     */
    private val lastSeenRecorder = DeviceLastSeenRecorder(
        sessionContext = sessionContext,
        ownDeviceId = { syncManager.currentRealmContext()?.deviceId ?: "" },
    )

    /**
     * Advance the local clock for an ingested block **and** record that we heard from its author.
     * The two always happen together — every path that accepts a foreign HLC is by definition a
     * sighting of the device that minted it — so pairing them here keeps a future ingest path from
     * silently omitting the sighting.
     */
    private fun observe(hlc: HybridLogicalClock) {
        hlcManager().update(hlc)
        lastSeenRecorder.record(hlc)
    }

    /**
     * The current HLC of this processor's realm — read without advancing. Used by
     * [SyncScheduler.pullSharedRealms] to build the signed tip a shared realm's
     * `getChanges` poll piggybacks (the shared realm's clock, not the personal one).
     */
    fun currentRealmHlc(): HybridLogicalClock = hlcManager().current()

    /**
     * Polymorphic ingest entry point. Routes [SyncBlock]s through the existing merge
     * pipeline and [DeleteBlock]s through the tombstone path.
     */
    fun process(block: Composite) {
        when (block) {
            is DeleteBlock -> processDeleteBlock(block)
            is SyncBlock -> processSyncBlock(block)
            else -> error("SyncProcessor.process: unknown block kind ${block.schema.id.get()}")
        }
    }

    /**
     * Ingest a tombstone: record it in the registry and, if the entity is locally known,
     * delete it from the database. Subsequent SyncBlocks at HLC < the tombstone's HLC will
     * be short-circuited in [resolveConflictAndSave]; SyncBlocks at HLC > the tombstone's
     * HLC are accepted and treat the entity as recreated (standard CRDT tombstone semantics).
     */
    fun processDeleteBlock(block: DeleteBlock) {
        // ⭐⭐ FIRST, before anything reads the block (`sync-envelope-authentication.md` §3.4): a forged
        // tombstone must move neither the clock (`observe`) nor the realm epoch (`record` counts Device
        // tombstones), and must delete nothing. Tombstones travel only on the personal stream, so they
        // verify under exactly one key — there is no retired keyring to trial (§3.6).
        val identityKey = (realmKeys ?: syncManager.currentRealmContext()?.derivedKeys)?.sharedIdentityKey
        if (identityKey == null || !EnvelopeAuth.verifyTombstone(block, identityKey)) {
            EnvelopeRejections.record(EnvelopeRejections.Kind.TOMBSTONE_TAG, block.blockId.get())
            return
        }
        applyVerifiedDeleteBlock(block)
    }

    /**
     * The tombstone is recorded in one transaction, and everything it then removes goes in bounded
     * slices, each its own transaction.
     *
     * ⚠⚠ Why slices: run inside the tombstone's transaction, a folder's whole subtree went at once. A
     * pulled tombstone for a big `/Backup` folder ran past the iOS replica's `HOLD_MAX`, the store
     * fenced, and the next pull re-served the same tombstone and fenced it again, for good. Both outcomes
     * are sliced: a delete drains its cascade first ([SessionContext.drainDeleteCascade]), and a
     * tombstone that lost to a newer re-create reaps the old members slice by slice
     * ([reapSupersededMembers]).
     *
     * Safe because the tombstone is recorded first: from then on the gate refuses every block at or
     * below its HLC for anything beneath the target, so nothing re-enters the subtree between slices.
     * A crash between slices is resumed on restart: the page was never acknowledged, so the tombstone
     * is served again.
     */
    private fun applyVerifiedDeleteBlock(block: DeleteBlock) {
        val (target, deletes) = sessionContext.database.transaction { recordAndDecide(block) } ?: return
        if (!deletes) {
            reapSupersededMembers(target, block.hlc)
            return
        }
        sessionContext.drainDeleteCascade(target, origin = WriteOrigin.SYNC_INGEST)
        val lost = sessionContext.database.transaction {
            // ⚠ Re-decided: a local write may have landed between the slices, and the guard is "newer
            // than the entity's last write of ANY origin" at the moment of the delete. If it now loses,
            // the slices already reaped by the reaper's rule, which reaps a member with no version where
            // `reapSupersededMembers` would keep it. That is the outcome of the tombstone arriving first,
            // which ingest already allows; it is not the outcome of the write arriving first.
            if (supersedes(target, block)) {
                sessionContext.deleteData(target, origin = WriteOrigin.SYNC_INGEST)
                false
            } else {
                true
            }
        }
        if (lost) reapSupersededMembers(target, block.hlc)
    }

    /**
     * Records [block] and returns the entity it names with whether it deletes it, or null when it
     * touches nothing: an unknown target or an append-only type. `false` is an entity newer than the
     * tombstone, whose members from before it are still reaped ([reapSupersededMembers]).
     */
    private fun recordAndDecide(block: DeleteBlock): Pair<DataId, Boolean>? {
        observe(block.hlc)
        val idHash = block.targetEntityIdHash.get()
        // ⚠⚠ Before it is recorded or applied: the root folder is never deleted. No op emits a
        // tombstone for it; anyone with the realm key can author one. ⚠ The container gate does not
        // rest on this drop: [TombstoneRegistry.deletionPointOf] answers null for the root even when
        // a tombstone for it is stored.
        if (idHash == structuralRootWireName()) {
            println("SyncProcessor: dropping tombstone ${block.blockId.get()} — it names the root folder, which is never deleted")
            return null
        }
        tombstoneRegistry.record(block)

        val dataId = tombstoneRegistry.resolveDataId(idHash) ?: return null
        // ⚠⚠ §5b R6b: the device-record set is append-only. Anyone with the realm key can author a
        // tombstone, so honouring one here would let them erase a removal and bring the device back.
        if (dataId.type.get() == org.tenshu.identity.DeviceRecord.ID) return null
        // MR-2: membership records are append-only for the same reason.
        if (dataId.type.get() == org.tenshu.identity.MembershipRecord.ID) return null
        return dataId to supersedes(dataId, block)
    }

    /**
     * The wire name of the root folder's row, the one structural folder
     * ([org.tenshu.core.file.isStructuralFolderPath]); null while this device has no realm key, when
     * nothing can be matched against it.
     */
    private fun structuralRootWireName(): String? = wireIds.ofOrNull(
        StringDataId.create(sessionContext.context, org.tenshu.core.file.File.ID, org.tenshu.core.file.ROOT_PATH)
    )

    /** Whether [block] is newer than [dataId]'s last write of any origin, so it deletes it. */
    private fun supersedes(dataId: DataId, block: DeleteBlock): Boolean {

        // Order-independence (`sync-lane-cursor-split.md` L1a). The block path already
        // handles "tombstone first, newer recreate second" — [resolveConflictAndSave]'s
        // short-circuit explicitly lets `hlc > tombstone.hlc` fall through as a recreate.
        // This is the missing mirror: "recreate first, older tombstone second". Without it
        // a delete applied out of order silently destroys a *newer* entity.
        //
        // ⚠ Why it matters: the two inbound lanes are pulled and applied separately —
        // every block in a tick is applied before any tombstone in that tick, whatever the
        // relay_seq order — and with per-lane cursors (L1b) the lanes may drift arbitrarily
        // far apart. Ordering can therefore never be relied on; the guard has to be here.
        //
        // ⚠⚠ The comparison is against the entity's last write of ANY origin, which takes two
        // records. [SyncMetadata] covers only the last *ingested* write — reading it alone is
        // the "ghost file" data loss: a local write after the last ingest is invisible there,
        // so a tombstone newer than that stale HLC deletes a strictly newer row.
        //
        // ⚠ Two shapes, one comparison. The device pulls its own pushed tombstone back from the
        // relay and applies it here (the block's own `hlc.deviceId` shows it), which is what
        // makes a single device destroy a folder it just recreated. That echo is not filtered, deliberately: a
        // device that wipes its store rehydrates from its own blocks, and dropping its own
        // tombstones on that path would resurrect everything it ever deleted. The HLC guard is
        // the right instrument, and it also covers the case with no echo at all — peer B's
        // delete racing device A's local recreate.
        //
        // ⚠ Absence still means "unprotected", correctly: an entity this device has neither
        // ingested nor written since [LocalWriteMetadata] existed has no HLC to compare, and a
        // tombstone for it deletes.
        val idHashString = wireIds.of(dataId)
        val metadataId = StringDataId.create(
            sessionContext.context,
            SyncMetadata.ID,
            idHashString
        )
        val ingestedHlc = (sessionContext.database.getData(metadataId) as? SyncMetadata)?.hlc
        val localHlc = tombstoneRegistry.localWriteHlc(idHashString)
        val existingHlc = when {
            ingestedHlc == null -> localHlc
            localHlc == null -> ingestedHlc
            else -> if (localHlc.compare(ingestedHlc) > 0) localHlc else ingestedHlc
        }
        return existingHlc == null || existingHlc.compare(block.hlc) <= 0
    }

    /**
     * Whether some container of [element] — up its chain of entity-field relations (`Folder.FILES`) —
     * was deleted at or after [hlc]: a tombstone for it, or the point it was reaped at in a cascade.
     *
     * This is the `SubtreeReapOrdering` rule, applied at the gate rather than only by a reaper: a
     * descendant at or below its container's deletion point T is dead, on every device and in every
     * order. A reaper alone covers only the members a device already holds when the tombstone lands;
     * a member whose block arrives afterwards — the common case for a joiner, and the old children of a
     * folder re-created at the same path — has nothing else to refuse it.
     *
     * ⚠ The walk ends early only on a device that has recorded no tombstone that could be for a
     * container of this type ([TombstoneRegistry.anyTombstoneCouldTarget]). A peer's tombstone
     * carries the narrowed wire type and not the row's, so one ingested delete of any non-device
     * row is enough to keep the walk: from then on a block costs a keyed hash and two point reads
     * per ancestor, since a miss is not cached.
     */
    private fun diedWithAContainer(element: Data, hlc: HybridLogicalClock): Boolean {
        var current: Data = element
        var typeId = if (element is Entity<*>) element.type.get() else element.id
        repeat(MAX_CONTAINER_DEPTH) {
            val parent = containerOf(current, typeId) ?: return false
            if (!tombstoneRegistry.anyTombstoneCouldTarget(parent.type.get())) return false
            val point = tombstoneRegistry.deletionPointOf(parent)
            if (point != null && point.compare(hlc) >= 0) return true
            current = parent
            typeId = parent.type.get()
        }
        return false
    }

    private fun containerOf(element: Data, typeId: String): DataId.EntityDataId? {
        val schema = sessionContext.schemaProvider.getSchema(typeId) ?: return null
        return sessionContext.relationRegistry.specs.firstNotNullOfOrNull { spec ->
            val scope = spec.scope as? org.tenshu.core.common.relation.RelationScope.EntityField
                ?: return@firstNotNullOfOrNull null
            if (!schema.isSubtypeOf(spec.elementTypeId)) return@firstNotNullOfOrNull null
            runCatching { scope.parentOf(sessionContext, element) }.getOrNull()
        }
    }

    /**
     * The tombstone lost to a newer re-create of [dataId], so the entity stays — but what it held at
     * [point] was deleted with it, and that half of the tombstone still applies here.
     *
     * ⚠⚠ Returning without this resurrected a deleted folder's children on every peer that applied
     * the tombstone after the re-create (incident 2026-11-20: a folder `rm -rf`'d and re-`rsync`'d
     * through the macOS File Provider showed its old files again on a phone). The deleting device
     * cascades locally and emits one tombstone (ADR 0006 #7); this is the peer's replay of that
     * cascade for the order in which the tombstone deletes nothing. The merger owns what "held"
     * means (`SemanticMerger.reapMembersDeletedAt`); the registry supplies versions and reap points.
     */
    private fun reapSupersededMembers(dataId: DataId, point: HybridLogicalClock) {
        // ⚠⚠ One slice per transaction, never the whole reap in one: a re-created folder's old members
        // and the subtrees under them are as big as the deleted folder was (see [applyVerifiedDeleteBlock]).
        // The row is read again in each slice, so a slice never works from a row another write replaced.
        var cursor: Any? = null
        var slices = 0
        do {
            // ⚠ A backstop, not the bound: a merger whose cursor stopped moving would otherwise spin this
            // pull for ever. ⚠⚠ Past it, the whole reap in one transaction, never a stop: the page is
            // acknowledged after this, so the tombstone is not served again and a stop would leave the
            // old members listed for good.
            if (++slices > MAX_REAP_SLICES) {
                println("WARN SyncProcessor: superseded reap of $dataId passed $MAX_REAP_SLICES slices; reaping it whole")
                sessionContext.database.transaction {
                    val row = sessionContext.database.getData(dataId, asEntity = true) ?: return@transaction
                    val typeId = if (row is Entity<*>) row.type.get() else row.id
                    mergerRegistry.getMerger(typeId)?.reapMembersDeletedAt(sessionContext, row, point, tombstoneRegistry)
                }
                return
            }
            cursor = sessionContext.database.transaction {
                val row = sessionContext.database.getData(dataId, asEntity = true) ?: return@transaction null
                val typeId = if (row is Entity<*>) row.type.get() else row.id
                mergerRegistry.getMerger(typeId)?.reapMembersDeletedAtSlice(
                    sessionContext, row, point, tombstoneRegistry, DELETE_CASCADE_SLICE_ROWS, cursor,
                )
            }
        } while (cursor != null)
    }

    /**
     * Decrypt + parse [block]'s payload. Both the entity/property
     * variant ([org.tenshu.sync.DataBlockPayload]) and the
     * file-content-manifest variant ([FileContentManifestPayload])
     * decrypt under the shared identity key and parse from the same
     * serialized bytes — the concrete composite type is recovered from
     * the wire tag (P1 made the manifest a *distinct* type so the
     * `as?` casts at the call sites discriminate them). Returns the
     * parsed payload `Data`, or `null` if keys are missing / decrypt
     * or parse fails (the caller then drops the block, as before).
     *
     * Also advances local HLC state — kept here so both the sync and
     * async ingest paths update the clock exactly once per block.
     */
    private fun decryptAndParse(block: SyncBlock, beforeParse: StampCheck? = null): Data? {
        // ⭐⭐ Open FIRST, observe after (`sync-envelope-authentication.md` §3.4). The envelope — and
        // so `block.hlc` — is authenticated only by a successful bound open; observing before it let a
        // relay drag every device's clock with a block that never decrypted.
        val opened = openBoundPayload(block, beforeParse) ?: return null
        observe(block.hlc)
        return opened
    }

    /**
     * [block]'s payload, opened with its envelope bound and parsed — or `null` (dropped). Trial order:
     * the current identity key, then each retired one; a retired-key open is accepted only under the
     * D-c rule. A wrong-key candidate that yields garbage is rejected at the stamp or parse and the
     * next is tried, exactly as before.
     */
    private fun openBoundPayload(block: SyncBlock, beforeParse: StampCheck? = null): Data? {
        if (block.encryptedPayload.get().isEmpty()) return null // body-dropped by the relay: not a forgery
        val keys = realmKeys ?: (syncManager.currentRealmContext()?.derivedKeys ?: return null)
        var anyOpened = false
        var refused = false
        fun tryKey(identityKey: ByteArray, retiredCutoff: Long? = null): Data? {
            val plain = EnvelopeAuth.openSyncBlock(cryptoManager, block, identityKey) ?: return null
            anyOpened = true
            beforeParse?.openedUnderAKey = true
            // A retired key's block past its cutoff is rejected below whatever it says of itself.
            // It is not judged first: its stamp would otherwise put it in the ledger, where a
            // removed member's block could fence the realm.
            if (retiredCutoff != null && block.hlc.physicalTime.get() >= retiredCutoff) return openAndParse(plain)
            // The stamp is authentic once the bound open succeeded, and it is read before anything
            // in the payload is: a block that is ahead of this build is not parsed at all.
            if (beforeParse != null) {
                val envelope = BlockPayloadEnvelope.open(plain) ?: return null
                if (!beforeParse.judge(envelope)) {
                    refused = true
                    return null
                }
            }
            return openAndParse(plain)
        }
        tryKey(keys.sharedIdentityKey)?.let { return it }
        if (refused) return null
        for (retired in realmRetiredKeys) {
            val cutoff = retired.retiredAtMs + RETIRED_KEY_SKEW_MS
            val parsed = tryKey(retired.keys.sharedIdentityKey, retiredCutoff = cutoff)
            if (refused) return null
            parsed ?: continue
            // ⚠⚠ Every clock the payload will be merged at, not just the envelope's: a `DeltaBatchPayload`
            // applies each delta at its OWN inner HLC (`applyDeltaBatch`), so a removed member could
            // otherwise backdate the container and carry post-retirement deltas inside it — overwriting
            // newer writes and dragging the clock.
            val innerClocks = (parsed as? DeltaBatchPayload)?.deltas?.toList()?.map { it.hlc }.orEmpty()
            if ((listOf(block.hlc) + innerClocks).any { it.physicalTime.get() >= cutoff }) {
                EnvelopeRejections.record(
                    EnvelopeRejections.Kind.RETIRED_KEY_AFTER_RETIREMENT,
                    block.blockId.get(),
                )
                return null
            }
            return parsed
        }
        if (!anyOpened) {
            EnvelopeRejections.record(EnvelopeRejections.Kind.BLOCK_ENVELOPE, block.blockId.get())
            if (realmKeys != null) onUnopenableBlock?.invoke(block.hlc.physicalTime.get())
        }
        return null
    }

    /**
     * The row a queued **whole-row** block of this device carries, decrypted — the only
     * way back from a refused block's wire name to the local holder it names. Null for a property block,
     * a batch, or anything unreadable (`content-plane-cr2-b4-spec.md` §2.2).
     */
    fun rowOfOwnBlock(block: SyncBlock): Data? {
        val payload = runCatching { openBoundPayload(block) }.getOrNull()
            as? DataBlockPayload ?: return null
        if (payload.propertyId != null) return null
        return payload.value
    }

    /**
     * Decrypt + parse a raw identity-key-encrypted payload — the block-independent core
     * of [decryptAndParse], reused by the content-plane manifest read path
     * ([resolveContentManifest]) where the ciphertext arrives as a content blob, not a
     * [SyncBlock], and there is no HLC to advance.
     *
     * SR-M.1a/1b: decrypt under this processor's realm keys. A shared-realm processor is
     * constructed with fixed [realmKeys] (SR-M.1b-pull); the personal processor falls
     * back to the device's single `currentRealmContext()`. Trial-decrypt (GR-7): the
     * current identity key first, then each retired key — a payload written before a
     * rotation stays under the old Kr. A candidate wins only if decrypt *and* envelope-
     * open *and* parse all succeed: a wrong key that yields garbage (the AEAD tag rejects
     * in production, but a non-throwing failure must not be treated as the answer) is
     * rejected at the stamp or at parse and the next key is tried.
     *
     * E0 (`core-schema-evolution.md` §5): the decrypted plaintext begins with the
     * producing format version ([BlockPayloadEnvelope]); the composite bytes follow.
     *
     * E2c (§8.2): when migration chains are registered ([payloadUpcaster]), the stamp
     * routes the payload through the version-keyed upcast — a below-current block
     * decodes under the *producing* schemas and is upcast to the current shape before
     * materialization; a below-floor stamp, or a migration deciding to drop a value,
     * drops BY DECISION with a named log line rather than a silent parse-to-null. With
     * no chains registered the stamp is not even parsed. A payload with no readable stamp is
     * still dropped like any other parse failure.
     */
    private fun decryptAndParseCipher(cipher: ByteArray, ahead: MutableSet<String>? = null): Data? {
        val keys = realmKeys ?: (syncManager.currentRealmContext()?.derivedKeys ?: return null)
        // ⚠ Content-plane manifest blobs only (no envelope, no HLC): the retired keyring is tried
        // without the D-c rule, which needs a block HLC to judge by.
        val candidateIdentityKeys = if (realmRetiredKeys.isEmpty()) {
            listOf(keys.sharedIdentityKey)
        } else {
            listOf(keys.sharedIdentityKey) + realmRetiredKeys.map { it.keys.sharedIdentityKey }
        }
        return candidateIdentityKeys.firstNotNullOfOrNull { identityKey ->
            val decryptedData = try {
                cryptoManager.decrypt(cipher, identityKey)
            } catch (_: Exception) {
                null
            } ?: return@firstNotNullOfOrNull null
            openAndParse(decryptedData, ahead)
        }
    }

    /** Envelope-open + parse a decrypted payload; `null` when either fails under this candidate key. */
    private fun openAndParse(decryptedData: ByteArray, ahead: MutableSet<String>? = null): Data? {
        val opened = BlockPayloadEnvelope.open(decryptedData) ?: return null
        // A read that asks why reads the stamp first: what is ahead of this build is named and
        // not parsed, since its bytes mean something else under this build's schemas.
        if (ahead != null) {
            val services = schemaHold?.aheadOf(opened).orEmpty()
            if (services.isNotEmpty()) {
                ahead += services
                return null
            }
        }
        return try {
            parsePayload(opened)
        } catch (_: Exception) {
            // Malformed under this candidate key (wrong-key garbage on the
            // GR-7 trial-decrypt path, or genuinely corrupt) — try the next.
            null
        }
    }

    /**
     * The one parse funnel behind the envelope: routes through the E2c
     * [PayloadUpcaster] when chains exist, else today's live parse. Dropped-BY-
     * DECISION verdicts are logged here and yield `null` (block dropped);
     * nested per-value drops (e.g. a retired-type delta removed from a
     * surviving batch) are logged and the rest of the payload applies.
     */
    private fun parsePayload(opened: BlockPayloadEnvelope.Opened): Data? {
        val upcaster = payloadUpcaster ?: return parser.parse<Data>(opened.payloadBytes)
        return when (val result = upcaster.upcast(opened.payloadBytes, opened.stampBytes)) {
            is PayloadUpcaster.UpcastResult.Current -> {
                result.droppedValues.forEach { reason ->
                    println("WARN SyncProcessor: payload value dropped BY DECISION — $reason")
                }
                result.payload
            }
            is PayloadUpcaster.UpcastResult.Dropped -> {
                println(
                    "WARN SyncProcessor: block payload (stamped format v${opened.formatVersion}) " +
                        "dropped BY DECISION — ${result.reason}"
                )
                null
            }
        }
    }

    /**
     * The chunk refs [contentId] owns, or `null` if they cannot be named.
     *
     * For the reclamation sweep (`drive-upload-stop-and-reclamation.md` §4.17), which has to
     * tell the relay *which* blobs to drop, and a manifest is the only thing that lists them. This
     * is the first half of [resolveContentManifest] — fetch, decrypt, parse — stopping short of the
     * `apply` that writes bytes, because the sweep wants the names and not the file.
     *
     * ⚠⚠ **`null` means "cannot name them", never "there are none".** The sweep drops a candidate it
     * cannot resolve, leaking those bytes deliberately rather than deleting on a guess. An empty
     * list is a manifest that genuinely lists no chunks, and the two must not collapse.
     *
     * ⚠ Read-only: advances no clock, records no sighting, writes nothing. Unlike
     * [resolveContentManifest] there is no entity to apply against — asking what a content owns is
     * not the same as fetching it, and the sweep must be able to ask about content this device
     * never held.
     */
    suspend fun contentChunkRefs(contentId: String): List<String>? {
        val applier = manifestApplier ?: return null
        val manifest = when (val found = fetchContentManifest(applier, contentId)) {
            is ManifestLookup.Opened -> found.manifest
            // Segmented content has no chunks of its own, only its index at the manifest's address:
            // each segment is content of its own id (`file-large-file-segments.md` §3.2).
            is ManifestLookup.Segmented -> return emptyList()
            else -> return null
        }
        return runCatching { manifest.chunks.toList().map { it.ref.get() } }.getOrNull()
    }

    /** [cipher] opened as [contentId]'s manifest; `null` if unreadable or it names other content. */
    private fun openContentManifest(
        cipher: ByteArray,
        contentId: String,
        ahead: MutableSet<String>,
    ): ManifestLookup? = describing(decryptAndParseCipher(cipher, ahead), contentId)

    /** [opened] as what describes [contentId]: its manifest, or the index of its segments. */
    private fun describing(opened: Data?, contentId: String): ManifestLookup? = when (opened) {
        is FileContentManifestPayload -> opened.ifManifestOf(contentId)?.let { ManifestLookup.Opened(it) }
        is FileSegmentIndexPayload -> opened.ifIndexOf(contentId, contentSegmentBytes)?.let { ManifestLookup.Segmented(it) }
        else -> null
    }

    /** What [fetchContentManifest] found. */
    private sealed interface ManifestLookup {
        class Opened(val manifest: FileContentManifestPayload) : ManifestLookup
        /** The content is stored as segments, and this is their index (`file-large-file-segments.md`). */
        class Segmented(val index: FileSegmentIndexPayload) : ManifestLookup
        /** No manifest at any address: what a dangling reference, or an upload in flight, looks like. */
        data object Absent : ManifestLookup
        /** A manifest exists, and none this device holds a key for opens as [contentId]'s. */
        data object Refused : ManifestLookup
        /** A manifest opened under a key here and is stamped ahead of this build: it waits for an update. */
        class Ahead(val services: Set<String>) : ManifestLookup
    }

    /**
     * [contentId]'s manifest, as this device can open it (`shared-realm-lifecycle.md` §5.6, SL-3).
     *
     * The original at [manifestContentRef] first: it is what every unrotated realm and every content written since
     * the last rotation is read from, so they cost no extra request. Then, in a **shared** realm only, the key-scoped
     * copy an owner device re-sealed after a rotation, for each key this processor holds, newest first. That is how a
     * member who joined after a removal (it never held the key the original is sealed under) opens what was written
     * before it, and how a member who adopted a newer key before the owner finished re-sealing for it still opens
     * everything through the copy under its older key.
     *
     * ⚠ Each copy is opened under **its own** key only, and must name [contentId] ([ifManifestOf]), like the original.
     * Which of them the relay serves is the relay's choice either way (T-R-09): the order is a cost decision.
     */
    private suspend fun fetchContentManifest(applier: FileContentManifestApplier, contentId: String): ManifestLookup {
        var sawAny = false
        val ahead = HashSet<String>()
        applier.fetchManifestCiphertext(contentId)?.let { cipher ->
            sawAny = true
            openContentManifest(cipher, contentId, ahead)?.let { return it }
        }
        val current = realmKeys
        if (current != null) {
            for (keys in listOf(current) + realmRetiredKeys.map { it.keys }) {
                val ref = keyScopedManifestRefOf(contentId, manifestKeyTag(keys.sharedIdentityKey))
                val cipher = applier.fetchCiphertext(ref) ?: continue
                sawAny = true
                openKeyScopedManifest(cipher, contentId, keys, ahead)?.let { return it }
            }
        }
        // ⚠ Before Absent and Refused: an ahead manifest is there and is this device's to read
        // after an update, so it is neither repaired nor reported as "not synced".
        if (ahead.isNotEmpty()) return ManifestLookup.Ahead(ahead)
        return if (sawAny) ManifestLookup.Refused else ManifestLookup.Absent
    }

    /** [cipher] opened under [keys] alone, as [contentId]'s manifest. */
    private fun openKeyScopedManifest(
        cipher: ByteArray,
        contentId: String,
        keys: SyncCryptoManager.DerivedKeys,
        ahead: MutableSet<String>,
    ): ManifestLookup? {
        val plain = try {
            cryptoManager.decrypt(cipher, keys.sharedIdentityKey)
        } catch (_: Exception) {
            null
        } ?: return null
        return describing(openAndParse(plain, ahead), contentId)
    }

    /**
     * Segment [index] of the content [segments] describes: its manifest, fetched at the segment's
     * own id and taken only if it agrees with the index. `null` when it is not there, is ahead of
     * this build, or disagrees.
     */
    private suspend fun segmentManifest(
        applier: FileContentManifestApplier,
        segments: FileSegmentIndexPayload,
        index: Int,
    ): FileContentManifestPayload? {
        val lookup = fetchContentManifest(applier, segmentContentId(segments.fileId.get(), index))
        if (lookup is ManifestLookup.Ahead) throw readNeedsUpdate(lookup.services)
        return (lookup as? ManifestLookup.Opened)?.manifest?.let { segments.ifSegment(index, it) }
    }

    /**
     * Content-addressed read path (`file-content-addressing.md` §8.3): fetch
     * the file's manifest from the content plane by its stable [contentId], decrypt +
     * parse it, and reassemble the bytes via the same [FileContentManifestApplier.apply]
     * the legacy mailbox-block path uses. The counterpart to
     * [SyncObserver.emitFileContent]'s content-plane manifest PUT. [entityId]'s hash is
     * the local reverse-index key the applier resolves to this file's on-disk path
     * (seeded by `OnDemandResolutionImpl.resolve`'s `rememberEntity`), exactly as
     * `block.targetEntityIdHash` was for a manifest block. A clean no-op if no applier is
     * wired, the manifest isn't on the relay yet, or keys are missing — the resolve retries.
     */
    suspend fun resolveContentManifest(
        entityId: org.tenshu.core.entity.DataId,
        contentId: String,
        propertyId: String? = null,
    ) {
        val applier = manifestApplier ?: return
        // Before the absent branch: a repair reads local bytes by the row's path.
        if (writeBoundary?.admitsContentTarget(entityId) == false) return
        val lookup = fetchContentManifest(applier, contentId)
        if (lookup is ManifestLookup.Absent) {
            // `drive-upload-stop-and-reclamation.md` §4.18: the manifest is the only thing
            // that names a content's chunks, so its absence is what a **dangling reference** looks
            // like from here — a live row pointing at content the relay no longer holds.
            //
            // ⚠ Absent is not always dangling: an upload still in flight has no manifest yet
            // either. The repair does not try to tell them apart, because it does not need to — it
            // acts only when *this* device holds the plaintext, and a device that never had the
            // file cannot mistake one for the other. See [ContentRepair].
            if (propertyId != null) contentRepair?.repair(entityId, propertyId, contentId)
            return
        }
        if (lookup is ManifestLookup.Ahead) throw readNeedsUpdate(lookup.services)
        if (lookup is ManifestLookup.Segmented) {
            val segments = lookup.index
            if (writeBoundary?.admitsManifest(entityId, segments.propertyId.get()) == false) return
            applier.applyContent(
                sessionContext = sessionContext,
                content = FileContentManifestApplier.ContentToApply(
                    contentId = contentId,
                    propertyId = segments.propertyId.get(),
                    totalSize = segments.totalSize.get(),
                    wholeFileHash = segments.wholeFileHash.get(),
                    partCount = segments.segments.toList().size,
                    manifestOf = { index -> segmentManifest(applier, segments, index) },
                ),
                targetEntityHash = wireIds.of(entityId),
                tombstoneRegistry = tombstoneRegistry,
            )
            return
        }
        // ⚠ After the absent branch, so a manifest naming other content never reaches the repair.
        val manifest = (lookup as? ManifestLookup.Opened)?.manifest ?: return
        if (writeBoundary?.admitsManifest(entityId, manifest.propertyId.get()) == false) return
        applier.apply(
            sessionContext = sessionContext,
            manifest = manifest,
            targetEntityHash = wireIds.of(entityId),
            tombstoneRegistry = tombstoneRegistry,
        )
    }

    /**
     * Streaming counterpart to [resolveContentManifest] (D2b): fetch + decrypt the
     * content-plane manifest by [contentId] and open a lazy [StreamingContentSession]
     * over it instead of reassembling to disk. `null` if the property doesn't match, no
     * applier/keys, or the manifest isn't synced.
     */
    internal suspend fun openContentStreamByContentId(
        contentId: String,
        propertyId: String,
        /** Keep a verified copy here if the stream is read whole (`drive-streaming-preview.md` §3.6). */
        keepAt: VerifiedCopyTarget? = null,
    ): ContentRangeSession? {
        val applier = manifestApplier ?: return null
        val lookup = fetchContentManifest(applier, contentId)
        if (lookup is ManifestLookup.Ahead) throw readNeedsUpdate(lookup.services)
        if (lookup is ManifestLookup.Segmented) {
            val index = lookup.index
            if (index.propertyId.get() != propertyId) return null
            // ⚠ A segment a newer build wrote is a read that fails here, not "needs update": the
            // stream is open by then, and its reads answer with bytes or nothing.
            return applier.openSegmentedSession(
                totalSize = index.totalSize.get(),
                segmentCount = index.segments.toList().size,
                segmentBytes = contentSegmentBytes,
            ) { k ->
                try {
                    segmentManifest(applier, index, k)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
            }
        }
        val manifest = (lookup as? ManifestLookup.Opened)?.manifest ?: return null
        if (manifest.propertyId.get() != propertyId) return null
        return applier.openStreamingSession(manifest, keepAt)
    }

    /**
     * A stream over this device's verified copy of [target], with this processor's realm deciding when it
     * ends; `null` when there is no copy of the content [target] names. See [FileContentManifestApplier.openVerifiedCopy].
     */
    internal fun openVerifiedCopy(target: VerifiedCopyTarget): ContentRangeSession? =
        manifestApplier?.openVerifiedCopy(target)

    /**
     * Synchronous ingest (the eager scheduler drain via
     * [SyncScheduler.pullChanges], and the polymorphic [process]
     * entry). A [org.tenshu.sync.DataBlockPayload] is applied as before.
     * A [FileContentManifestPayload] is **intentionally a no-op here**:
     * applying it means fetching that file's chunk bytes, which on the
     * eager all-blocks drain would re-introduce exactly the
     * "drain every chunk of every file" cost the two-plane split
     * removes (`docs/adr/0017-file-content-two-plane-channel.md` selective-fetch). The
     * manifest itself is small and already rode the ordered drain;
     * the *bytes* are pulled lazily on the OnDemand suspend path
     * ([processSyncBlockAsync]) when the file is actually opened. This
     * also preserves the documented P1→P2 receiver-safety: an
     * unhandled manifest never crashes / misapplies.
     */
    fun processSyncBlock(block: SyncBlock) {
        ingest(block, replayHeld = null)
    }

    /**
     * A ledger block handed back after an update (`core-schema-fence-relaxation.md` §4.4): the same
     * ingest as a pull, judged against [held], the services that stay held behind the blocks the
     * replay has already passed over. Returns what became of it and, when it stays, why.
     */
    internal fun replayHeldBlock(block: SyncBlock, held: Set<String>): Pair<SchemaHold.Replayed, Set<String>> =
        ingest(block, replayHeld = held)

    /**
     * Asked of each block's stamp once a key has opened it and before its payload is parsed:
     * [judge] returns whether to parse. [openedUnderAKey] reports whether any key opened it.
     */
    private class StampCheck(val judge: (BlockPayloadEnvelope.Opened) -> Boolean) {
        var openedUnderAKey = false
    }

    /**
     * A block fetched by id and not served by the pull (`EntitlementRecovery`): applied even
     * while the realm is fenced, which is what lets a fenced device still renew what its pushes
     * need. A block that is itself ahead of this build, or of a held service, is left for the pull.
     */
    internal fun processFetchedBlock(block: SyncBlock) {
        ingest(block, replayHeld = schemaHold?.held(realmId).orEmpty())
    }

    private fun ingest(block: SyncBlock, replayHeld: Set<String>?): Pair<SchemaHold.Replayed, Set<String>> {
        val hold = schemaHold
        var aside: SchemaHold.StampVerdict.SetAside? = null
        val check = hold?.let {
            StampCheck { opened ->
                val verdict = it.judgeStamp(realmId, opened, replaying = replayHeld != null)
                if (verdict is SchemaHold.StampVerdict.SetAside) aside = verdict
                verdict is SchemaHold.StampVerdict.Parse
            }
        }
        val payload = decryptAndParse(block, check)
        aside?.let {
            if (replayHeld == null) hold?.setAside(realmId, block, it.services)
            return SchemaHold.Replayed.STILL_HELD to it.services
        }
        if (payload == null) {
            val opened = check == null || check.openedUnderAKey
            return (if (opened) SchemaHold.Replayed.DONE else SchemaHold.Replayed.NOT_OPENED) to emptySet()
        }
        if (hold != null) {
            // Nothing in the block is ahead, so it parsed. It still waits if it carries rows of a
            // service that is held: those rows must not overtake the blocks already set aside.
            val contained = hold.containedHeld(payload, replayHeld ?: hold.held(realmId))
            if (contained.isNotEmpty()) {
                if (replayHeld == null) hold.setAside(realmId, block, contained)
                return SchemaHold.Replayed.STILL_HELD to contained
            }
        }
        when (payload) {
            is org.tenshu.sync.DataBlockPayload -> applyDataBlockPayload(payload, block)
            is DeltaBatchPayload -> applyDeltaBatch(payload, block)
            is FileContentManifestPayload -> {
                // Eager-drain no-op by design — see KDoc. Selective
                // fetch happens on the OnDemand suspend path.
            }
            else -> Unit
        }
        return SchemaHold.Replayed.DONE to emptySet()
    }

    /**
     * Suspend ingest used by the OnDemand resolve path
     * (`OnDemandResolutionImpl.resolve` ← `Maybe.get()`/`.flow()` on
     * the `File.Relation.Data` OnDemand property). Identical to
     * [processSyncBlock] for [org.tenshu.sync.DataBlockPayload]s, but a
     * [FileContentManifestPayload] is **applied** here: only the
     * actually-opened file's chunks are fetched (the resolver scoped
     * `fetchEntityBlocks` to that one entity), one at a time, decrypted
     * + integrity-gated + reassembled into `FileDatabase`. This is the
     * mirror of the P1 emit and the point at which a synced file
     * becomes readable.
     */
    /**
     * Seed this processor's reverse index ([TombstoneRegistry.rememberDataId]) with
     * [entityId] so a subsequent [FileContentManifestApplier.apply] for it can resolve
     * the local DataId even when the mapping was never written via `onDataSaved` this
     * session — e.g. the entity was hydrated from disk at startup, which doesn't fire the
     * save observer. Called from the OnDemand byte-fetch path, the one place a reader holds
     * the entity's DataId. Routes to the right registry automatically: a shared realm uses
     * its own per-realm processor (and thus its own registry), the personal one otherwise.
     */
    fun rememberEntity(entityId: org.tenshu.core.entity.DataId) =
        tombstoneRegistry.rememberDataId(entityId)

    /**
     * [entityId]'s EI-1 wire id under this processor's realm — the name `fetchEntityBlocks` must ask
     * the relay for (B3 wire spec §11.3), from the same resolver that names this realm's ingest. Null
     * when there is no realm key yet: then nothing can be fetched, and no `DataId` is ever sent instead.
     */
    fun wireIdOf(entityId: org.tenshu.core.entity.DataId): String? = wireIds.ofOrNull(entityId)

    /**
     * D2b streaming (`drive-streaming-preview.md` §3.5): open a [StreamingContentSession] over
     * the file addressed by [propertyId] among [blocks] (the entity's blocks the resolver
     * fetched). The streaming counterpart to [processSyncBlockAsync]'s reassemble branch —
     * it finds this property's [FileContentManifestPayload] and opens a lazy session via the
     * manifest applier instead of fetching + reassembling every chunk to disk. Returns `null`
     * if no applier is wired or no matching manifest is present (entity/bytes unsynced).
     *
     * Decrypts blocks in order until the manifest is found (advancing HLC on those it touches,
     * exactly as ingesting them would); it does **not** apply `DataBlockPayload`s — the streamed
     * file's metadata entity is already local (the user is previewing a listed file), and the
     * session reads chunks by ref straight from the content store, not via the entity.
     *
     * ⚠⚠ Only a block of [entityWireId] counts. The relay chooses what it returns, and another
     * entity's manifest block opens and streams correctly; its envelope binds it to that entity,
     * which is what makes this comparison sound.
     */
    internal fun openContentStream(
        blocks: List<SyncBlock>,
        propertyId: String,
        entityWireId: String,
    ): StreamingContentSession? {
        val applier = manifestApplier ?: return null
        val ahead = HashSet<String>()
        for (block in blocks) {
            if (block.targetEntityIdHash?.get() != entityWireId) continue
            val payload = when (val read = readOnDemand(block)) {
                is OnDemandRead.Ahead -> {
                    ahead += read.services
                    continue
                }
                is OnDemandRead.Parsed -> read.payload
                OnDemandRead.Unreadable -> continue
            }
            if (payload is FileContentManifestPayload && payload.propertyId.get() == propertyId) {
                return applier.openStreamingSession(payload)
            }
        }
        // No manifest this build can read, and a block it cannot: that block may be the manifest.
        if (ahead.isNotEmpty()) throw readNeedsUpdate(ahead)
        return null
    }

    /** What a read made at the user's request found in one block. */
    private sealed interface OnDemandRead {
        class Parsed(val payload: Data) : OnDemandRead

        /** Stamped ahead of this build and not parsed, or it carries rows of a held service. */
        class Ahead(val services: Set<String>) : OnDemandRead

        /** No key opened it, or it is malformed: dropped. */
        data object Unreadable : OnDemandRead
    }

    /**
     * Open [block] for a read made at the user's request (`core-schema-fence-relaxation.md`
     * §4.15). The stamp is read before the payload, as the pull reads it. A parsed payload that
     * carries rows of a service held alone is refused too, so it cannot overtake that service's
     * blocks in the ledger. ⚠ Nothing is set aside here: the pull owns the ledger, and it is
     * served this block in its own order.
     *
     * A manifest is exempt from the held-service rule: the pull never applies one, so there is
     * nothing for it to overtake, and the manifest fetched by content id is judged by its stamp
     * alone. ⚠ A realm fenced as a whole does not stop a readable row here; only a hold does.
     */
    private fun readOnDemand(block: SyncBlock): OnDemandRead {
        val hold = schemaHold
        var ahead: Set<String> = emptySet()
        val check = hold?.let {
            StampCheck { opened ->
                ahead = it.aheadOf(opened)
                ahead.isEmpty()
            }
        }
        val payload = decryptAndParse(block, check)
        if (ahead.isNotEmpty()) return OnDemandRead.Ahead(ahead)
        payload ?: return OnDemandRead.Unreadable
        if (payload is FileContentManifestPayload) return OnDemandRead.Parsed(payload)
        val contained = hold?.containedHeld(payload, hold.held(realmId)).orEmpty()
        return if (contained.isEmpty()) OnDemandRead.Parsed(payload) else OnDemandRead.Ahead(contained)
    }

    private fun readNeedsUpdate(services: Set<String>): TenshuException =
        TenshuException(ReadNeedsUpdateError.create(sessionContext.context, services))

    /** What [processSyncBlockAsync] did with one block. */
    sealed interface OnDemandOutcome {
        /** Content of [propertyIds] was written: a manifest applied, or a property's value. */
        class Content(val propertyIds: Set<String>) : OnDemandOutcome

        /** Applied as a row, dropped, or unreadable. */
        data object Other : OnDemandOutcome

        /** Not applied: ahead of this build, or of a held service. */
        class Ahead(val services: Set<String>) : OnDemandOutcome
    }

    /**
     * Whether [propertyId] of [entityId] may be streamed from this realm. A stream delivers content
     * just as applying a manifest does, so a shared realm holds it to the same rule (T-GR-09). The
     * personal processor has no boundary and admits everything.
     */
    fun admitsContentStream(entityId: org.tenshu.core.entity.DataId, propertyId: String): Boolean =
        writeBoundary?.admitsManifest(entityId, propertyId) != false

    suspend fun processSyncBlockAsync(block: SyncBlock): OnDemandOutcome {
        val payload = when (val read = readOnDemand(block)) {
            is OnDemandRead.Ahead -> return OnDemandOutcome.Ahead(read.services)
            is OnDemandRead.Parsed -> read.payload
            OnDemandRead.Unreadable -> return OnDemandOutcome.Other
        }
        when (payload) {
            is org.tenshu.sync.DataBlockPayload -> {
                applyDataBlockPayload(payload, block)
                val written = payload.propertyId?.get()
                if (!written.isNullOrEmpty()) return OnDemandOutcome.Content(setOf(written))
            }
            is DeltaBatchPayload -> {
                applyDeltaBatch(payload, block)
                val written = payload.deltas.toList().mapNotNullTo(HashSet()) { it.propertyId?.get()?.takeIf(String::isNotEmpty) }
                if (written.isNotEmpty()) return OnDemandOutcome.Content(written)
            }
            is FileContentManifestPayload -> {
                val applier = manifestApplier ?: return OnDemandOutcome.Other
                val targetEntityHash = block.targetEntityIdHash?.get() ?: return OnDemandOutcome.Other
                if (writeBoundary != null) {
                    val target = tombstoneRegistry.resolveDataId(targetEntityHash) ?: return OnDemandOutcome.Other
                    if (!writeBoundary.admitsManifest(target, payload.propertyId.get())) return OnDemandOutcome.Other
                }
                applier.apply(
                    sessionContext = sessionContext,
                    manifest = payload,
                    targetEntityHash = targetEntityHash,
                    tombstoneRegistry = tombstoneRegistry
                )
                return OnDemandOutcome.Content(setOf(payload.propertyId.get()))
            }
            else -> Unit
        }
        return OnDemandOutcome.Other
    }

    private fun applyDataBlockPayload(
        payload: org.tenshu.sync.DataBlockPayload,
        block: SyncBlock
    ) {
        val propertyId = payload.propertyId?.get()
        val data = payload.value

        // Save to local database with conflict resolution.
        if (!propertyId.isNullOrEmpty()) {
            val targetEntityHash = block.targetEntityIdHash?.get() ?: return
            attachPropertyAndSave(data, block.hlc, targetEntityHash, propertyId)
        } else {
            resolveConflictAndSave(data, block.hlc, blockLabel = block.blockId.get())
        }
    }

    /**
     * Task-scoped sync lane ingest (`core-background-processing.md` §10.2,
     * TS-1): apply a checkpoint container by running each delta through the
     * SAME per-entity cycle a standalone block runs — HLC advance,
     * tombstone/epoch/entitlement gates, `SyncMetadata` compare, LWW/Merge —
     * with the delta's OWN inner HLC. Batching, not semantic fusion: a
     * concurrent organic edit to one contained entity resolves exactly as it
     * would against a standalone block. Per-delta transactionality (§10.5
     * D7): a delta that drops affects only itself, identical to N standalone
     * blocks. Property deltas resolve their parent via the in-ciphertext
     * [org.tenshu.sync.SyncDelta.targetEntityIdHash] (the container
     * block's wire hash is null — D2); one arriving without it is dropped
     * with a log, matching the standalone path's missing-hash drop.
     */
    private fun applyDeltaBatch(payload: DeltaBatchPayload, block: SyncBlock) {
        for (delta in payload.deltas.toList()) {
            // Same author as the container block (already observed in `decryptAndParse`), so this
            // is redundant by construction — routed through `observe` anyway so the invariant
            // "every accepted foreign HLC is a sighting" holds at every site rather than by
            // reasoning about call order. The recorder's throttle makes the repeat free.
            observe(delta.hlc)
            val propertyId = delta.propertyId?.get()
            if (!propertyId.isNullOrEmpty()) {
                val targetEntityHash = delta.targetEntityIdHash?.get()
                if (targetEntityHash == null) {
                    println(
                        "WARN SyncProcessor: dropping checkpoint property delta without " +
                            "targetEntityIdHash (blockId=${block.blockId.get()}, propertyId=$propertyId)"
                    )
                    continue
                }
                attachPropertyAndSave(delta.value, delta.hlc, targetEntityHash, propertyId)
            } else {
                resolveConflictAndSave(delta.value, delta.hlc, blockLabel = block.blockId.get())
            }
        }
    }

    private fun attachPropertyAndSave(
        propertyData: Data,
        hlc: HybridLogicalClock,
        targetEntityHash: String,
        propertyId: String
    ) {
        // A shared realm's content arrives only through a manifest ([RealmWriteBoundary]).
        if (writeBoundary != null) {
            println("SyncProcessor: dropping a property block — a shared realm's content arrives through a manifest")
            return
        }
        // Externally-stored property (e.g. file bytes routed through
        // `FileDatabase` rather than `Entity.properties`): dispatch to the
        // registered `ExternalPropertyWriter`. The hash→DataId reverse
        // index is maintained by `TombstoneRegistry.onDataSaved` for every
        // saved entity, so by the time an OnDemand-fetched property block
        // arrives, the parent entity has already been ingested in this
        // same `processSyncBlock` loop and the lookup succeeds.
        val writer = sessionContext.context.externalPropertyWriter()
        if (writer != null && writer.supports(propertyId)) {
            val dataId = tombstoneRegistry.resolveDataId(targetEntityHash) ?: return
            // ⚠ Dropped rather than raised: this runs inside a page, so a throw would stop the cursor
            // and re-pull the same page on every tick. Any other failure still propagates and retries.
            try {
                writer.write(
                    sessionContext = sessionContext,
                    targetEntityId = dataId,
                    propertyId = propertyId,
                    value = propertyData
                )
            } catch (_: RefusedFilePathException) {
                println("SyncProcessor: dropping a property block — the store refused its path")
                return
            }
            // Bump the per-property sync metadata so subsequent fetches
            // can short-circuit on HLC if needed. Keyed by
            // "entityHash/propertyId" — distinct from the entity-level
            // metadata so a property write doesn't shadow an entity update.
            sessionContext.saveData(
                SyncMetadata.create(
                    context = sessionContext.context,
                    hlc = hlc,
                    targetDataIdHash = "$targetEntityHash/$propertyId",
                    isConflicted = false
                ),
                origin = WriteOrigin.SYNC_INGEST
            )
            return
        }

        // No writer registered for this property: this is currently a
        // dead branch in production (the only `Syncable(OnDemand)` property
        // is `File.Relation.Data`, handled by `FileBytesPropertyWriter`).
        // Logged so unexpected property blocks are visible.
        println("SyncProcessor -> Received on-demand property $propertyId for entity hash $targetEntityHash (no writer registered)")
    }

    /**
     * Ingest one entity block: tombstone gate → conflict resolution → save.
     *
     * Runs as ONE transaction because the gate is a check-then-act against state a
     * *concurrent local delete* is changing. Ingest runs on the scheduler's coroutine while
     * the user's delete runs on the request's; evaluating the tombstone unlocked lets this
     * pass the gate (no tombstone yet), the delete then remove the row and stamp it, and
     * this re-save it afterwards — the deleted entity comes back, and the next write at
     * that key fails with `AlreadyExistsError`. `SessionContext.deleteData` holds the same
     * lock across its own fanout, so the two orders that remain are both correct: ingest
     * fully before the delete (its save is removed by it), or fully after (the gate fires).
     */
    private fun resolveConflictAndSave(
        incomingData: Data,
        hlc: HybridLogicalClock,
        blockLabel: String
    ): Unit = sessionContext.database.transaction {
        val dataId = sessionContext.getDataId(incomingData) ?: return@transaction
        if (writeBoundary?.admitsRow(incomingData) == false) {
            println("SyncProcessor: dropping block $blockLabel — its row is outside this shared realm")
            return@transaction
        }
        val dataIdHash = wireIds.of(dataId)

        // Tombstone short-circuit: if the entity is tombstoned at an HLC ≥ this update's HLC,
        // drop the update — the entity is dead at this point in time. A future update with
        // hlc > tombstone.hlc is treated as a recreate and falls through to the normal path.
        val tombstoneHlc = tombstoneRegistry.tombstoneHlcFor(dataIdHash.toString())
        // ⚠ §5b R6b: a device record is never dead — its validity is its signature, not the store's
        // history — so a tombstone recorded at its key cannot keep it out (see [applyVerifiedDeleteBlock]).
        val exemptFromTombstones = dataId.type.get() == org.tenshu.identity.DeviceRecord.ID ||
            dataId.type.get() == org.tenshu.identity.MembershipRecord.ID
        if (!exemptFromTombstones && tombstoneHlc != null && tombstoneHlc.compare(hlc) >= 0) return@transaction
        // ⚠⚠ …and dead when a CONTAINER was deleted at or after this HLC: a folder delete emits one
        // tombstone, for the folder (ADR 0006 #7), so a child's block names no tombstone of its own.
        // Accepting it under a folder re-created at the same path re-listed the old child there
        // (`FolderFilesMembership` lists by path) — incident 2026-11-20.
        if (!exemptFromTombstones && diedWithAContainer(incomingData, hlc)) return@transaction

        // Stale-epoch rejection (T-K-02 in `docs/sync/threat-model.md`): a `Device` entity
        // block whose `admittedAtEpoch` is older than this receiver's `currentRealmEpoch`
        // was issued under an admission record the realm has since rotated past. Drop it.
        // Note: a freshly-recovered receiver has `currentRealmEpoch == 0` until tombstones
        // catch up, so this check is conservative on cold start and only sharpens once
        // tombstones land — see `docs/adr/0007-sync-device-management.md` "Recovery race against
        // revocation" carve-out.
        if (isStaleDeviceBlock(incomingData, blockLabel)) return@transaction
        if (isRemovedDeviceBlock(incomingData, blockLabel)) return@transaction
        // MR-2: a shared realm's membership record — valid, and never over a valid one (LWW off).
        if (incomingData is org.tenshu.identity.MembershipRecord && !membershipRecords.acceptsIncoming(incomingData)) {
            println("SyncProcessor: dropping MembershipRecord block $blockLabel — unverifiable, or a valid record is already stored at its key")
            return@transaction
        }
        // MR-2: a revoked member's `Member` row never comes back (a revocation is permanent, so this is order-safe).
        if (isRefusedMemberRow(incomingData, blockLabel)) return@transaction
        // GR-7: a membership row carrying a key this device already retired never becomes current again.
        if (isRetiredRealmKeyMembership(incomingData, blockLabel)) return@transaction
        // ⚠ Device records belong to the PERSONAL realm only (they verify against its id): a shared realm's
        // processor drops them, so a member cannot plant rows in the relation the personal records live in.
        if (dataId.type.get() == org.tenshu.identity.DeviceRecord.ID && realmKeys != null) {
            println("SyncProcessor: dropping DeviceRecord block $blockLabel — device records never travel in a shared realm")
            return@transaction
        }
        if (dataId.type.get() == org.tenshu.identity.DeviceRecord.ID && !deviceRecords.acceptsIncoming(incomingData)) {
            println("SyncProcessor: dropping DeviceRecord block $blockLabel — unverifiable, or a valid record is already stored at its key")
            return@transaction
        }

        // Publisher-signature check (`entitlement-trust-anchor-distribution.md` D1): an incoming
        // `Entitlement` whose signature doesn't verify is REPORTED, not dropped — see
        // [reportUnverifiedEntitlementBlock] for why retention is the safer behaviour.
        reportUnverifiedEntitlementBlock(incomingData)

        val metadataId = StringDataId.create(
            sessionContext.context,
            SyncMetadata.ID,
            dataIdHash.toString()
        )

        val existingMetadata = sessionContext.database.getData(metadataId) as? SyncMetadata
        val existingData = sessionContext.database.getData(dataId)

        // Apply conflict resolution based on trait
        val underlyingTypeId = if (incomingData is Entity<*>) {
            incomingData.type.get()
        } else {
            incomingData.id
        }
        val trait = sessionContext.traitResolver.getTrait<Syncable>(underlyingTypeId, Syncable.ID)
        val strategy = trait?.conflictStrategy ?: ConflictStrategy.LastWriterWins

        // ⚠⚠ What "newer" is measured against. `SyncMetadata` records only the last INGESTED write, so
        // on its own it cannot see this device's local writes, and the relay echoes a device's own
        // blocks back: the echo of an older own write read as newer and replaced a newer local
        // one (`SyncProcessorOwnEchoTest`; `ContactHandshakeSystemTest`'s `COMPLETED` read back as
        // `REDEEMED`). Every strategy but Merge therefore compares against the later of the last
        // ingest and the last local write — the delete path's rule ([applyVerifiedDeleteBlock]).
        // ⚠ Merge keeps the ingest-only basis: a peer change older than this device's last local
        // write, but newer than the last ingest, must still be merged into the local row (a
        // set-union field would otherwise drop the peer's members), not discarded.
        // ⚠⚠ A block that is not newer than the last INGESTED one is merged only for a merger that
        // declares [SemanticMerger.mergesOlderStates] ([mergeOlderState]); for every other merger it
        // is dropped whole, because that merger reads `incoming` as the newer side.
        val ingestedHlc = existingMetadata?.hlc
        val existingHlc = if (strategy == ConflictStrategy.Merge) {
            ingestedHlc
        } else {
            val localHlc = tombstoneRegistry.localWriteHlc(dataIdHash.toString())
            when {
                ingestedHlc == null -> localHlc
                localHlc == null -> ingestedHlc
                else -> if (localHlc.compare(ingestedHlc) > 0) localHlc else ingestedHlc
            }
        }
        val isNewer = existingHlc == null || hlc.compare(existingHlc) > 0

        if (existingData == null || isNewer) {
            when (strategy) {
                ConflictStrategy.Merge -> {
                    // ⚠ Purge AFTER the merge, never before: the dead member can arrive on
                    // either side. `incoming` carries it when the sender had not yet learned
                    // of the delete; `existing` can still carry it when this device applied
                    // the parent's block before the child's tombstone — which is the normal
                    // order, since a tick applies every block before any tombstone.
                    val resolved =
                        if (existingData != null) mergeData(existingData, incomingData) else incomingData
                    sessionContext.saveData(
                        purgeDeadMembers(resolved),
                        origin = WriteOrigin.SYNC_INGEST,
                    )
                }
                else -> {
                    // LWW or Manual (on newer update, we just overwrite)
                    sessionContext.saveData(incomingData, origin = WriteOrigin.SYNC_INGEST)
                }
            }

            // Update sync metadata
            sessionContext.saveData(
                SyncMetadata.create(
                    context = sessionContext.context,
                    hlc = hlc,
                    targetDataIdHash = dataIdHash,
                    isConflicted = false
                ),
                origin = WriteOrigin.SYNC_INGEST
            )
        } else {
            // Incoming is older or equal
            if (existingHlc != null && hlc.compare(existingHlc) == 0) {
                // The same write seen twice (a page pulled again after a crash, a ledger block
                // replayed): there is nothing to lose to and nothing to merge.
                return@transaction
            }
            if (strategy == ConflictStrategy.Manual) {
                println("SyncProcessor -> MANUAL CONFLICT detected for $dataId")
                sessionContext.saveData(
                    SyncMetadata.create(
                        context = sessionContext.context,
                        hlc = existingHlc!!, // not newer ⇒ there was an HLC to lose to
                        targetDataIdHash = dataIdHash,
                        isConflicted = true
                    ),
                    origin = WriteOrigin.SYNC_INGEST
                )
            } else if (strategy == ConflictStrategy.Merge) {
                // Not newer and a row is stored, so there is a last-ingested mark.
                mergeOlderState(existingData!!, incomingData, hlc, lastIngested = existingHlc!!)
            } else if (isUnseenWriteOfAnotherDevice(hlc, ingestedHlc)) {
                sessionContext.proxy.observerRegistry.onIncomingWriteLost(
                    existingData!!,
                    incomingData,
                    HlcStamp(hlc.physicalTime.get(), hlc.logicalCounter.get(), hlc.deviceId.get()),
                )
            }
        }
    }

    /**
     * Whether a block that lost against the stored row is a write this device had not seen when it made its own: it
     * is another device's, and newer than anything taken in for the row. ⚠ So it lost against a local write, and not
     * against a later one of its own writer's that a bystander took in first. ⚠⚠ This device's own older blocks come
     * back from the relay and lose in the same way.
     */
    private fun isUnseenWriteOfAnotherDevice(hlc: HybridLogicalClock, ingestedHlc: HybridLogicalClock?): Boolean {
        val own = syncManager.currentRealmContext()?.deviceId?.takeIf { it.isNotEmpty() } ?: return false
        if (hlc.deviceId.get() == own) return false
        return ingestedHlc == null || hlc.compare(ingestedHlc) > 0
    }

    /**
     * A `Merge` row's block that is not newer than the last one ingested for it: merged into the
     * stored row when the type's merger declares [SemanticMerger.mergesOlderStates], dropped otherwise.
     *
     * Without this the order blocks reach the relay decides who converges. A device pulls its own
     * pushed block back, which moves its mark, so a device that pushes a later change first never
     * applies a peer's earlier one, and a bystander that pulled the later block first is stranded
     * the same way (`MailMessageMergeSyncSystemTest`).
     *
     *  - **The same HLC as the mark is skipped unread.** An HLC names one block (the comparison
     *    includes the device id), so this is the block the mark came from, served again: the echo
     *    of the exact state already merged. The merger is not called.
     *  - **Saved only if the merge changed the stored row** ([wouldChangeTheStoredRow]), as an
     *    ingest write. An ingest write is never
     *    emitted, so two devices cannot send merged rows at each other; none needs to, because the
     *    relay serves every block to every device and each one reaches the same join by itself.
     *  - ⚠⚠ **[SyncMetadata] is left untouched.** It is the newest HLC ingested for the row. Moving
     *    it back to this block's HLC would let every block between the two read as newer again and
     *    take the newer-side path of a merger, and would un-protect the row against an older
     *    tombstone ([supersedes]). There is nothing to move it forward to.
     *  - Dead members are purged from the result as on the newer path. The tombstone and container
     *    gates have already run: a block at or below its row's deletion point never reaches here.
     */
    private fun mergeOlderState(
        existing: Data,
        incoming: Data,
        hlc: HybridLogicalClock,
        lastIngested: HybridLogicalClock,
    ) {
        if (hlc.compare(lastIngested) == 0) return
        val merger = mergerFor(existing)?.takeIf { it.mergesOlderStates } ?: return
        val resolved = purgeDeadMembers(merger.merge(sessionContext, existing, incoming))
        if (!wouldChangeTheStoredRow(resolved)) return
        sessionContext.saveData(resolved, origin = WriteOrigin.SYNC_INGEST)
    }

    /**
     * Whether saving [merged] would change what is stored, asked of the store itself
     * ([org.tenshu.core.common.proxy.Database.wouldChange]): it compares the entries the save would
     * write with the ones stored. ⚠ Not `equals` and not the wire encoding: the stored row is read
     * as a bare composite and a merger may hand back an `Entity`, which neither sees through, so
     * the same row would always read as changed. ⚠ A comparison that fails reads as "changed": the
     * cost of a wrong `true` is one redundant ingest write, of a wrong `false` a lost merge.
     */
    private fun wouldChangeTheStoredRow(merged: Data): Boolean =
        runCatching { sessionContext.database.wouldChange(merged) }.getOrDefault(true)

    /**
     * §5b R6a: drop an incoming `Device` row for a device the realm's signed records say is **removed**
     * (`DeviceRecords`). Without it, a removed device that pushed a rename before its access was cut
     * would reappear in every peer's device list through last-writer-wins, records or not.
     * ⚠ Only a valid A1 (or self) record removes; a re-admission record lifts it (R6b).
     */
    private fun isRemovedDeviceBlock(incomingData: Data, blockLabel: String): Boolean {
        // ⚠ The personal realm's processor only: its records verify against the personal realm's id.
        // A shared realm's processor (own `realmKeys`) applies its own realm's records (RO-3).
        if (realmKeys != null) return false
        if (incomingData !is Entity<*>) return false
        if (incomingData.type.get() != Device.ID) return false
        val deviceId = runCatching {
            incomingData.getFieldValue<org.tenshu.core.TString>(Device.Fields.DEVICE_ID).get()
        }.getOrNull() ?: return false
        if (!deviceRecords.isRemoved(deviceId)) return false
        println("SyncProcessor: dropping Device block $blockLabel — the realm's signed records say it was removed")
        return true
    }

    private val deviceRecords by lazy { DeviceRecords(sessionContext, syncManager, cryptoManager) }

    private val membershipRecords by lazy { MembershipRecords(sessionContext, cryptoManager) }

    private val membershipVerifier by lazy { org.tenshu.sync.common.Ed25519SignatureVerifier(cryptoManager::verifyEd25519) }

    /**
     * MR-2: drop an incoming `Member` row for a member the realm's signed records revoked. ⚠ Only revocation is
     * enforced here, never "not yet granted": a row can arrive before its capability record (separate blocks),
     * and dropping it then would lose it for good. Never-granted rows are hidden at read time instead
     * (`GetRealmMembers`).
     */
    private fun isRefusedMemberRow(incomingData: Data, blockLabel: String): Boolean {
        val member = incomingData as? org.tenshu.identity.Member ?: return false
        // MR-3: only the owner writes a `Member` row (RO D7) and signs it with the realm master. The signature
        // is self-certifying (its key binds to the realm id), so this is order-safe — and an unsigned or forged
        // row, which any realm-key holder could push, never lands or overwrites a signed one.
        if (!org.tenshu.sync.common.MemberRowAttestation.isValid(member, membershipVerifier)) {
            println("SyncProcessor: dropping Member block $blockLabel — not signed by the realm master")
            return true
        }
        // ⚠⚠ Ordered by the owner's signed `signedAt`, not by this block's HLC: a realm-key holder can re-push an older
        // owner-signed row as a fresh block, and LWW alone would let it undo a later edit (a renamed or re-roled row).
        val stored = sessionContext.getDataId(incomingData)?.let { sessionContext.database.getData(it) } as? org.tenshu.identity.Member
        if (org.tenshu.sync.common.MemberRowAttestation.isOlderThanStored(member, stored, membershipVerifier)) {
            println("SyncProcessor: dropping Member block $blockLabel — older than the owner-signed row stored")
            return true
        }
        if (!membershipRecords.isRevoked(member.realmId.get(), member.memberId.get())) return false
        println("SyncProcessor: dropping Member block $blockLabel — the realm's signed records revoked that member")
        return true
    }

    /**
     * GR-7: refuse a [org.tenshu.identity.SharedRealmMembership] whose wrapped key is one this device has
     * already retired ([org.tenshu.identity.RetainedRealmKey], keyed `realm::sha256(wrapped)`).
     *
     * ⚠⚠ LWW alone does not stop it. `isNewer` compares only against the last *ingested* version, so the
     * relay's echo of this device's own pre-rotation row lands over the rotation's newer local write and
     * reinstates the retired `Kr` as current — and new content would then be encrypted under a key the
     * removed member still holds. A rotation always mints a fresh key, so a retired key is never
     * legitimately current again. It matches bytes, so it covers exactly the rows the rotation retired
     * (with real crypto a re-wrap never matches: `sealToIdentity` uses a fresh ephemeral key each call; the
     * deterministic test stub is the exception).
     *
     * ⚠ It only ever stops a *revert*: with no membership row stored for the realm it lets the row in. A
     * device that ingests the retired-key record before the realm's only surviving membership row (a rotation
     * cut short between its two saves) then holds the retired key, as it would without this guard, rather
     * than losing the realm.
     */
    @OptIn(ExperimentalStdlibApi::class)
    private fun isRetiredRealmKeyMembership(incomingData: Data, blockLabel: String): Boolean {
        val membership = incomingData as? org.tenshu.identity.SharedRealmMembership ?: return false
        val realmId = membership.sharedRealmId.get()
        val storedId = StringDataId.create(sessionContext.context, org.tenshu.identity.SharedRealmMembership.ID, realmId)
        if (sessionContext.database.getData(storedId) == null) return false
        val keyId = sha256(membership.wrappedMasterKey.get()).toHexString()
        val retiredId = StringDataId.create(
            sessionContext.context,
            org.tenshu.identity.RetainedRealmKey.ID,
            org.tenshu.identity.RetainedRealmKey.compositeKey(realmId, keyId),
        )
        if (sessionContext.database.getData(retiredId) == null) return false
        println("SyncProcessor: dropping SharedRealmMembership block $blockLabel — it carries a key this device retired")
        return true
    }

    /**
     * T-K-02 merge-time epoch check. Returns `true` if [incomingData] is a `Device` entity
     * block whose `admittedAtEpoch` is strictly older than the receiver's
     * [SyncManager.currentRealmEpoch] — in which case the caller should drop the block.
     *
     * Only applies to full-entity Device blocks; property-targeted blocks
     * (`DataBlockPayload.propertyId != null`) flow through [attachPropertyAndSave] and never
     * reach this code path. Future-epoch blocks (`admittedAtEpoch > currentRealmEpoch`) are
     * accepted on purpose — they're either legitimate (the sender is ahead on tombstones)
     * or they'll be invalidated later by a stale-epoch check on a downstream merge.
     */
    private fun isStaleDeviceBlock(incomingData: Data, blockLabel: String): Boolean {
        if (incomingData !is Entity<*>) return false
        if (incomingData.type.get() != Device.ID) return false

        val admittedAtEpoch = incomingData
            .getFieldValue<TInteger>(Device.Fields.ADMITTED_AT_EPOCH)
            .get()
        val currentEpoch = syncManager.currentRealmEpoch

        if (admittedAtEpoch >= currentEpoch) return false

        val deviceId = runCatching {
            incomingData.getFieldValue<org.tenshu.core.TString>(Device.Fields.DEVICE_ID).get()
        }.getOrNull()
        println(
            "WARN SyncProcessor: dropping stale Device block " +
                    "(blockId=$blockLabel, deviceId=$deviceId, " +
                    "claimedEpoch=$admittedAtEpoch, currentEpoch=$currentEpoch) — " +
                    "T-K-02 merge-time enforcement"
        )
        return true
    }

    /**
     * Report — but do **not** drop — an incoming `Entitlement` whose `publisherSignature` does not
     * verify against any key this client trusts for its `publisherId`.
     *
     * ⚠⚠ Not dropped, although a forged record must not let a peer mint itself a paid tier:
     * enforcement lives elsewhere (`entitlement-trust-anchor-distribution.md` §2). The **relay**
     * re-verifies every record against its own configured key before honouring it, so a record this
     * client cannot verify buys its holder nothing. Dropping would protect nothing and cost a great
     * deal:
     *
     *  - it is **silent** — a `println` the packaged app discards — and indistinguishable from
     *    "no entitlement yet", so an issuer-key rotation presents as a Services card stuck on
     *    "Setting up your storage";
     *  - it **strands paired devices**: the dropped row is what
     *    `EntitlementRecordCredentialProvider` forwards as `X-Entitlement-Proof`, so a
     *    session-less second device is left write-dead on `402` — the exact failure
     *    [EntitlementRecovery] exists to prevent;
     *  - and it cannot deliver its own invariant anyway, because the local writer stores records
     *    **without** verifying. The two halves disagreeing about the same record makes the
     *    symptom oscillate rather than fail cleanly.
     *
     * So the record is retained and forwarded, and the *reader* declines to derive figures from it
     * (`initEntitlementStorageReader`). The client is cautious about what it **displays**; the
     * relay decides what it **accepts**.
     *
     * ⚠ Verification here is purely diagnostic — it exists to raise
     * [EntitlementUnverifiedError], not to gate anything.
     */
    private fun reportUnverifiedEntitlementBlock(incomingData: Data) {
        val fields = EntitlementSignature.fieldsOf(incomingData) ?: return
        val publicKeys = EntitlementSignature.publicKeysFor(fields.publisherId)
        // ⚠ ANY trusted key for this publisher may have signed it: one issuer legitimately has
        // several (dev seed on a DEV_MODE stack, ops `ISSUER_SEED` in production). Verifying
        // against only the first is what made a real-seed promotion reject every record it minted.
        val valid = publicKeys.isNotEmpty() &&
            publicKeys.any { cryptoManager.verifyEd25519(it, fields.message(), fields.signature) }
        if (valid) return

        val reason = if (publicKeys.isEmpty()) "unknown publisher" else "signature mismatch"
        println(
            "WARN SyncProcessor: retaining UNVERIFIED Entitlement ($reason) " +
                "(ownerId=${fields.ownerId}, publisher=${fields.publisherId}) — " +
                "it will not drive storage figures; the relay re-verifies before honouring it"
        )
        sessionContext.errorEventRecorder?.record(
            error = EntitlementUnverifiedError.create(
                context = sessionContext.context,
                publisherId = fields.publisherId,
            ),
            operationId = ENTITLEMENT_VERIFY_OPERATION_ID,
            callstackDepth = 0,
        )
    }

    /**
     * Strip references to dead entities out of [data] before it is stored — see
     * [SemanticMerger.purgeDeadMembers] for why a union merge cannot do this itself.
     *
     * **Dead** is *tombstoned AND absent from the store*, evaluated here because this is
     * where [tombstoneRegistry] lives. The second half is what keeps a legitimate
     * re-create (a higher-HLC create after a tombstone — Drive's auto-backup re-creating
     * a destination folder a peer deleted) from being purged as though it were the
     * original dead row.
     */
    private fun purgeDeadMembers(data: Data): Data {
        val typeId = if (data is Entity<*>) data.type.get() else data.id
        val merger = mergerRegistry.getMerger(typeId) ?: return data
        return merger.purgeDeadMembers(sessionContext, data) { memberId ->
            tombstoneRegistry.tombstoneHlcFor(wireIds.of(memberId)) != null &&
                sessionContext.database.getData(memberId) == null
        }
    }

    private fun mergeData(existing: Data, incoming: Data): Data =
        mergerFor(existing)?.merge(sessionContext, existing, incoming) ?: incoming

    private fun mergerFor(existing: Data): SemanticMerger? =
        mergerRegistry.getMerger(if (existing is Entity<*>) existing.type.get() else existing.id)
}

/** A bound on [SyncProcessor]'s container walk: deeper than any real tree, and no cycle can spin it. */
private const val MAX_CONTAINER_DEPTH = 256

/**
 * [SyncProcessor]'s backstop on one superseded reap, far past any folder. ⚠ Counted in slices, and a
 * slice that ends on its time limit may have reaped a single member: so the bound must hold even at
 * one unit a slice, or a slow phone reaches the whole-reap fallback, whose one transaction outruns
 * `HOLD_MAX` and fences the store this slicing exists to protect.
 */
private const val MAX_REAP_SLICES = 1_000_000
