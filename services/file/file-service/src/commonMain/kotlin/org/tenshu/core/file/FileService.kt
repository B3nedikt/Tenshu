package org.tenshu.core.file

import org.tenshu.core.Service
import org.tenshu.core.collection.list.TList
import org.tenshu.core.file.placement.Placement
import org.tenshu.core.file.share.Share
import org.tenshu.core.file.system.FileSystem
import org.tenshu.core.schema.ServiceSchema
import org.tenshu.core.schema.service
import org.tenshu.core.schema.serviceDataRelation
import org.tenshu.core.schema.serviceRelation
import org.tenshu.core.schema.typeOf

interface FileService : Service {

    override val schema: ServiceSchema
        get() = Schema

    val defaultFileSystem: FileSystem

    /**
     * The realm-wide, append-only [FileModification] log
     * (file-service-history.md §3.1). A flat collection of every recorded change
     * across all files, populated by the emit hooks + the generic relation
     * maintainer. Filter it per file with
     * `modificationsForFile(path)`; sort/project at the call site.
     */
    val modifications: TList<FileModification>

    /**
     * The realm-wide list of Mode-A [Share] links the user has minted
     * (`docs/file-sharing.md` — *My shares*). `Share` is
     * `Syncable(Eager)`, so every realm device sees the same list; a `revoked`
     * row stays in the collection so the UI can render its history (or be
     * filtered out for the active-shares list). Populated by `ShareLink` + the
     * generic relation maintainer.
     */
    val shares: TList<Share>

    companion object {
        const val ID = "tenshu/file/service"

        val Schema: ServiceSchema = service(
            id = ID,
            // v1 is the release baseline (`core-schema-evolution.md` Appendix A).
            // v2: `File.TextLayer` + `GetStoredText` (`drive-content-search.md` §24.3). No stored row
            // changes; the bump fences a peer that would leave the text edge naming an overwritten
            // file's old content.
            // v3: `SharedFile.Size` + `SharedFile.ModifiedAt`, named slots on a shared realm's rows
            // (`drive-shared-placements.md` §4.3, PL1b). No stored position moved; the bump fences a peer whose full
            // read of a row carrying a slot it does not know fails in `DbEntryMapper`'s property arm.
            // v4: `File.TextOcr` (`drive-content-search.md` §24.10), for v2's reason.
            // v5: `SharedFile.Thumbnails`, a named slot listing the thumbnail classes placed in the realm, plus
            // `ReadSharedThumbnail` (`drive-shared-placements.md` §11, PL1c). Fenced for the same reason as v3.
            // v6: the four replace ops (`ReplaceFile`, `ReplaceSourceFile` and their background twins) take
            // an optional `sourceModifiedAt`. An op's parameters are a positional composite, so even an optional
            // one is a reshape; nothing stored moved (`drive-folder-upload.md` §9.5).
            // v7: `SyncPolicy` descends from `PreferenceValue.ConstantRoot` and `PathSyncOverrideSet` carries
            // `PreferenceValue`, which is how the preference slot admits them. A constant's parent is part of
            // its pinned shape; no stored or sent byte moved (`core-schema-fence-relaxation.md` §3.9).
            version = 7,
            // API 8: the four background upload ops (`uploadFiles/bg`, `replaceFile/bg`,
            // `sourceFileUpload/bg`, `sourceFileReplace/bg`) are gone
            // (`file-remove-bg-upload-variants.md` R3). Nothing stored or synced moved, so the data
            // version stays. ⚠ An op removed is a floor: an app built before folder upload and backup
            // moved to the plain ops would call one this Control no longer has.
            apiVersion = 8,
            apiFloor = 8,
            relations = listOf(
                serviceRelation(
                    id = Relations.DEFAULT_FILE_SYSTEM,
                ),
                // Realm-wide append-only modification log
                // (docs/proposals/file-service-history.md §3.1, §5.1). Mirrors
                // NotificationService.Relations.NOTIFICATIONS: a top-level
                // collection of independently-keyed entities populated by the
                // emit hooks + the generic relation maintainer; read through
                // `fileService.modifications`.
                serviceDataRelation(
                    id = Relations.MODIFICATIONS,
                    type = TList.typeOf(FileModification.Schema),
                    maintained = true,
                ),
                // Realm-wide *My shares* collection
                // (docs/file-sharing.md). Same shape as
                // MODIFICATIONS — top-level realm-scoped TList derived locally
                // (the wire never carries the membership; `Share` is
                // `Syncable(Eager)` so the entity itself syncs and each device
                // re-derives the list).
                serviceDataRelation(
                    id = Relations.SHARES,
                    type = TList.typeOf(Share.Schema),
                    maintained = true,
                ),
                // The member's flat collection of mounted shared realms. Read
                // through the dedicated `listPlacements` op, never the chain —
                // `chainReadable = false` says so, and is what lets the write
                // side be declared here at all.
                serviceDataRelation(
                    id = Relations.PLACEMENTS,
                    type = TList.typeOf(Placement.Schema),
                    maintained = true,
                    chainReadable = false,
                )
            )
        )
    }

    object Relations {
        const val DEFAULT_FILE_SYSTEM = "tenshu/file/service/defaultFileSystem"
        const val MODIFICATIONS = "$ID/modifications"
        const val SHARES = "$ID/shares"

        /**
         * The member's flat collection of `Placement` connectors — every shared
         * realm they have mounted into their personal FS (`drive-shared-realm-file-model.md`
         * §6). The array key behind the `listPlacements` op; derived on
         * every (local or sync-arriving) `Placement` save by the generic relation
         * maintainer, exactly as `SHARES`/`MODIFICATIONS` are. No chain
         * accessor — the dedicated op is the read surface (same rationale as
         * `listSharedFolder`), which the schema above says with
         * `chainReadable = false`.
         */
        const val PLACEMENTS = "$ID/placements"
    }
}
