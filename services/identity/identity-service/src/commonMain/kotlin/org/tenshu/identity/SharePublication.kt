package org.tenshu.identity

import org.tenshu.core.Composite
import org.tenshu.core.TBoolean
import org.tenshu.core.TString
import org.tenshu.core.core.TContext
import org.tenshu.core.core.create
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.boolean
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.string
import org.tenshu.core.schema.stringDataId
import org.tenshu.core.trait.SyncStrategy
import org.tenshu.core.trait.Syncable

/**
 * The owner's record of what a live shared folder last published for one shared file (`shared-realm-lifecycle.md`
 * §3.3, SL-5): which personal row the realm row `"$realmId::$fileId"` follows, at which personal version, and which
 * write of the realm row that produced.
 *
 * ## ⚠⚠ Why each field exists
 *
 * - [sourcePath] and [sourceVersion]: **absence is not a delete** (§3.3). The reconciler soft-deletes a realm row only
 *   when the personal deletion point of [sourcePath] is newer than [sourceVersion]. A device still catching up holds
 *   no such point, and a path deleted long ago and since re-created holds one older than the re-creation's version,
 *   so neither empties a member's folder. A row with no publication is never deleted.
 * - [rowVersion]: the realm row's version (its block HLC, as `HlcStamp.encode()`) right after the write this
 *   publication describes. A device acts on a row only while the row is no newer than that, so a device that has the
 *   realm row's newer write (another owner device's restore or delete) but not yet its personal cause never undoes
 *   it. ⚠ Merged by the **highest** [rowVersion] ([org.tenshu.sync.proxy.SharePublicationMerger]), so the
 *   publication follows the realm row's own last-writer-wins winner, whatever the two devices' personal clocks say.
 * - [edged]: whether that write carried a content edge (its realm read past `RealmReclaim.OFF`). A row written while
 *   its device still read `OFF` is re-emitted once the realm reclaims, after its content is described (§10.2's SL-4
 *   residual).
 *
 * ⚠ A personal row keyed `"$realmId/$fileId"`: never `::`, which would route it **into** the share. `Syncable`, so
 * every owner device reads the same record. An older device drops this type as unparseable: absent means "no
 * publication", which only ever withholds a delete.
 */
interface SharePublication : Composite {

    override val schema: CompositeSchema get() = Schema

    /** `"$realmId/$fileId"`: the key. */
    val compositeKey: TString get() = getField(Fields.COMPOSITE_KEY)

    val realmId: TString get() = getField(Fields.REALM_ID)

    val fileId: TString get() = getField(Fields.FILE_ID)

    /** The personal path the realm row follows. */
    val sourcePath: TString get() = getField(Fields.SOURCE_PATH)

    /** `HlcStamp.encode()` of the personal row's version that was published, or of the deletion point acted on. */
    val sourceVersion: TString get() = getField(Fields.SOURCE_VERSION)

    /** `HlcStamp.encode()` of the realm row's version right after that write. */
    val rowVersion: TString get() = getField(Fields.ROW_VERSION)

    /** Whether that write pushed a content edge. */
    val edged: TBoolean get() = getField(Fields.EDGED)

    /**
     * The personal source's identity, for the share's root row only (empty otherwise): the shared folder's `CreatedAt`,
     * which a move keeps and a new folder made at the same path does not share. ⚠⚠ A different folder at the shared
     * folder's path pauses the share instead of being published over every member's copy (§3.6).
     */
    val sourceIdentity: TString get() = getField(Fields.SOURCE_IDENTITY)

    companion object {
        const val ID = "tenshu/identity/sharePublication"

        val DataIdProviderSchema: StringDataIdProviderSchema = stringDataId(
            id = "$ID/dataIdProvider",
            fieldRef = Fields.COMPOSITE_KEY,
        )

        val Schema: CompositeSchema = composite(
            id = ID,
            traits = listOf(DataIdProviderSchema, Syncable(SyncStrategy.Eager)),
            fields = {
                string(Fields.COMPOSITE_KEY)
                string(Fields.REALM_ID)
                string(Fields.FILE_ID)
                string(Fields.SOURCE_PATH)
                string(Fields.SOURCE_VERSION)
                string(Fields.ROW_VERSION)
                boolean(Fields.EDGED)
                string(Fields.SOURCE_IDENTITY)
            },
        )

        fun compositeKey(realmId: String, fileId: String): String = "$realmId/$fileId"

        fun create(
            context: TContext,
            realmId: String,
            fileId: String,
            sourcePath: String,
            sourceVersion: String,
            rowVersion: String,
            edged: Boolean,
            sourceIdentity: String = "",
        ): SharePublication = context.create(
            type = ID,
            fields = listOf(
                compositeKey(realmId, fileId), realmId, fileId, sourcePath, sourceVersion, rowVersion, edged, sourceIdentity,
            ),
        )
    }

    object Fields {
        const val COMPOSITE_KEY = "$ID/compositeKey"
        const val REALM_ID = "$ID/realmId"
        const val FILE_ID = "$ID/fileId"
        const val SOURCE_PATH = "$ID/sourcePath"
        const val SOURCE_VERSION = "$ID/sourceVersion"
        const val ROW_VERSION = "$ID/rowVersion"
        const val EDGED = "$ID/edged"
        const val SOURCE_IDENTITY = "$ID/sourceIdentity"
    }
}
