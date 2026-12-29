package org.tenshu.inference.client

import org.tenshu.core.common.impl.CompositeRo
import org.tenshu.core.common.module.operation
import org.tenshu.core.common.module.service
import org.tenshu.core.common.module.tModule
import org.tenshu.core.common.module.type
import org.tenshu.core.schema.CompositeSchema
import org.tenshu.inference.AvailableModels
import org.tenshu.inference.CancelModelDownload
import org.tenshu.inference.DeleteModel
import org.tenshu.inference.DownloadModel
import org.tenshu.inference.ModelDownloads
import org.tenshu.inference.DownloadProgress
import org.tenshu.inference.FaceGroups
import org.tenshu.inference.FaceSuggestionRejections
import org.tenshu.inference.FilesContaining
import org.tenshu.inference.IndexProgress
import org.tenshu.inference.InferenceService
import org.tenshu.inference.InstalledModel
import org.tenshu.inference.InstalledModels
import org.tenshu.inference.AmountMention
import org.tenshu.inference.DocumentFacts
import org.tenshu.inference.ExtractedTextMark
import org.tenshu.inference.MediaLabel
import org.tenshu.inference.NameFaceGroup
import org.tenshu.inference.PhotosLike
import org.tenshu.inference.RejectFaceSuggestion
import org.tenshu.inference.StartMediaIndexPass
import org.tenshu.inference.client.impl.AvailableModelsRo
import org.tenshu.inference.client.impl.CancelModelDownloadRo
import org.tenshu.inference.client.impl.DeleteModelRo
import org.tenshu.inference.client.impl.DownloadModelRo
import org.tenshu.inference.client.impl.ModelDownloadsRo
import org.tenshu.inference.client.impl.SetUpFeaturesRo
import org.tenshu.inference.client.impl.FeatureSetupsRo
import org.tenshu.inference.client.impl.DownloadProgressRo
import org.tenshu.inference.client.impl.FaceGroupsRo
import org.tenshu.inference.client.impl.FaceSuggestionRejectionsRo
import org.tenshu.inference.client.impl.FilesContainingRo
import org.tenshu.inference.client.impl.IndexProgressRo
import org.tenshu.inference.client.impl.InferenceServiceRo
import org.tenshu.inference.client.impl.InstalledModelsRo
import org.tenshu.inference.client.impl.NameFaceGroupRo
import org.tenshu.inference.client.impl.RenamePersonRo
import org.tenshu.inference.client.impl.NamePetGroupRo
import org.tenshu.inference.client.impl.PeopleIndexChangesRo
import org.tenshu.inference.client.impl.PetGroupsRo
import org.tenshu.inference.client.impl.PetGroupingCandidatesRo
import org.tenshu.inference.client.impl.RejectPetGroupingRo
import org.tenshu.inference.client.impl.PetSuggestionRejectionsRo
import org.tenshu.inference.client.impl.PhotosLikeRo
import org.tenshu.inference.client.impl.RejectFaceSuggestionRo
import org.tenshu.inference.client.impl.RejectPetSuggestionRo
import org.tenshu.inference.client.impl.StartDocumentIndexPassRo
import org.tenshu.inference.client.impl.StartMediaIndexPassRo

val inferenceServiceClientModule = tModule {

    type(
        interfaceClass = MediaLabel::class,
        dataSchema = MediaLabel.Schema,
        // ⚠⚠ A TYPED request object, not a bare `CompositeRo`. `dtoFactory` builds the row when it
        // is READ; this builds the RECEIVER a chain-DSL predicate lambda runs against, so
        // registering only the former leaves the type readable and **unfilterable** —
        // `filter<MediaLabel> { … }` dies casting `CompositeRo`, a long way from the registration
        // that caused it. MQ-2 lost a day to exactly this on three types at once.
        roFactory = { chain, ctx ->
            object : CompositeRo(chain, ctx, MediaLabel.Schema), MediaLabel {
                override val schema: CompositeSchema get() = MediaLabel.Schema
            }
        },
    )

    // §4.6: typed for the same reason — `filter<DocumentFacts> { … }` runs on it.
    type(
        interfaceClass = DocumentFacts::class,
        dataSchema = DocumentFacts.Schema,
        roFactory = { chain, ctx ->
            object : CompositeRo(chain, ctx, DocumentFacts.Schema), DocumentFacts {
                override val schema: CompositeSchema get() = DocumentFacts.Schema
            }
        },
    )

    // `drive-content-search.md` §24 (CS3-D3): a chain-readable relation, so a chain over it can build its rows.
    type(
        interfaceClass = ExtractedTextMark::class,
        dataSchema = ExtractedTextMark.Schema,
        roFactory = { chain, ctx ->
            object : CompositeRo(chain, ctx, ExtractedTextMark.Schema), ExtractedTextMark {
                override val schema: CompositeSchema get() = ExtractedTextMark.Schema
            }
        },
    )

    // A2: typed for the same reason as `MediaLabel` above — `filter<AmountMention> { … }` runs on it.
    type(
        interfaceClass = AmountMention::class,
        dataSchema = AmountMention.Schema,
        roFactory = { chain, ctx ->
            object : CompositeRo(chain, ctx, AmountMention.Schema), AmountMention {
                override val schema: CompositeSchema get() = AmountMention.Schema
            }
        },
    )

    // IN-4b. ⚠ The RO is the CLIENT half of the op: it turns a call into a params map on the
    // chain. Registering the operation schema in `-common` alone leaves `photosLike` resolvable
    // and uncallable.
    operation(
        interfaceClass = PhotosLike::class,
        protocolSchema = PhotosLike.Schema,
        roFactory = ::PhotosLikeRo,
    )

    // Content search (`drive-content-search.md` CS-1) — the client half, for the reason above.
    // ⚠ `FileTextMatch` needs no `roFactory`: it is only ever reached inside the op's `TList`.
    operation(
        interfaceClass = FilesContaining::class,
        protocolSchema = FilesContaining.Schema,
        roFactory = ::FilesContainingRo,
    )

    // IN-6 F3. ⚠⚠ The same two-sided registration, and the miss costs a whole afternoon: with only
    // the `-common` half, `faceGroups` resolves, compiles, and throws "Operation not found" at the
    // call — which reads like a wiring bug in the proxy rather than a missing RO.
    operation(
        interfaceClass = FaceGroups::class,
        protocolSchema = FaceGroups.Schema,
        roFactory = ::FaceGroupsRo,
    )

    operation(
        interfaceClass = NameFaceGroup::class,
        protocolSchema = NameFaceGroup.Schema,
        roFactory = ::NameFaceGroupRo,
    )

    // IN-6 F6c-1: person-wide rename (merge = rename onto an existing name).
    operation(
        interfaceClass = org.tenshu.inference.RenamePerson::class,
        protocolSchema = org.tenshu.inference.RenamePerson.Schema,
        roFactory = ::RenamePersonRo,
    )

    // IN-6 F6c name suggestions — both halves registered, for the reason above.
    operation(
        interfaceClass = RejectFaceSuggestion::class,
        protocolSchema = RejectFaceSuggestion.Schema,
        roFactory = ::RejectFaceSuggestionRo,
    )

    operation(
        interfaceClass = FaceSuggestionRejections::class,
        protocolSchema = FaceSuggestionRejections.Schema,
        roFactory = ::FaceSuggestionRejectionsRo,
    )

    // Pets PT-3b — both halves registered, for the reason above (`photos-pets.md` §3).
    operation(
        interfaceClass = org.tenshu.inference.PetGroups::class,
        protocolSchema = org.tenshu.inference.PetGroups.Schema,
        roFactory = ::PetGroupsRo,
    )
    operation(
        interfaceClass = org.tenshu.inference.NamePetGroup::class,
        protocolSchema = org.tenshu.inference.NamePetGroup.Schema,
        roFactory = ::NamePetGroupRo,
    )
    operation(
        interfaceClass = org.tenshu.inference.RejectPetSuggestion::class,
        protocolSchema = org.tenshu.inference.RejectPetSuggestion.Schema,
        roFactory = ::RejectPetSuggestionRo,
    )
    operation(
        interfaceClass = org.tenshu.inference.PetSuggestionRejections::class,
        protocolSchema = org.tenshu.inference.PetSuggestionRejections.Schema,
        roFactory = ::PetSuggestionRejectionsRo,
    )
    // Pets PT-5a (`photos-pets.md` §11.5).
    operation(
        interfaceClass = org.tenshu.inference.PetGroupingCandidates::class,
        protocolSchema = org.tenshu.inference.PetGroupingCandidates.Schema,
        roFactory = ::PetGroupingCandidatesRo,
    )
    operation(
        interfaceClass = org.tenshu.inference.RejectPetGrouping::class,
        protocolSchema = org.tenshu.inference.RejectPetGrouping.Schema,
        roFactory = ::RejectPetGroupingRo,
    )

    // ⚠ `SimilarPhoto` needs no `roFactory`, unlike `MediaLabel` above: it is only ever READ back
    // out of an op result, never used as the receiver of a chain-DSL predicate lambda. The
    // `dtoFactory` in `-common` is the whole registration.

    // IN-2c. ⚠⚠ `InstalledModel` needs a TYPED request object because `downloadModel` returns ONE
    // of them rather than a list: the chain has to build a request object *of that type*, and
    // without this the call dies with `No request object factory registered for type` — at the call
    // site, a long way from the registration that caused it.
    //
    // ⚠ `AvailableModel` needs none, and the difference is exactly this: it is only ever reached
    // inside a `TList` result, where the list's own factory builds the members. `SimilarPhoto` is
    // the same case. **"Is it returned bare, or inside a list?"** is the question that decides,
    // not "is it a return type".
    type(
        interfaceClass = InstalledModel::class,
        dataSchema = InstalledModel.Schema,
        roFactory = { chain, ctx ->
            object : CompositeRo(chain, ctx, InstalledModel.Schema), InstalledModel {
                override val schema: CompositeSchema get() = InstalledModel.Schema
            }
        },
    )

    // IN-2c — the four Control reads through.
    operation(
        interfaceClass = AvailableModels::class,
        protocolSchema = AvailableModels.Schema,
        roFactory = ::AvailableModelsRo,
    )

    operation(
        interfaceClass = InstalledModels::class,
        protocolSchema = InstalledModels.Schema,
        roFactory = ::InstalledModelsRo,
    )

    operation(
        interfaceClass = DownloadModel::class,
        protocolSchema = DownloadModel.Schema,
        roFactory = ::DownloadModelRo,
    )

    operation(
        interfaceClass = DeleteModel::class,
        protocolSchema = DeleteModel.Schema,
        roFactory = ::DeleteModelRo,
    )

    operation(
        interfaceClass = CancelModelDownload::class,
        protocolSchema = CancelModelDownload.Schema,
        roFactory = ::CancelModelDownloadRo,
    )

    operation(
        interfaceClass = ModelDownloads::class,
        protocolSchema = ModelDownloads.Schema,
        roFactory = ::ModelDownloadsRo,
    )

    operation(
        interfaceClass = org.tenshu.inference.SetUpFeatures::class,
        protocolSchema = org.tenshu.inference.SetUpFeatures.Schema,
        roFactory = ::SetUpFeaturesRo,
    )

    operation(
        interfaceClass = org.tenshu.inference.FeatureSetups::class,
        protocolSchema = org.tenshu.inference.FeatureSetups.Schema,
        roFactory = ::FeatureSetupsRo,
    )

    // §34. ⚠ The scheduled `MediaIndexPass` has no RO and must not gain one — it is `HeadlessSafe`,
    // dispatched by id. This is its manual twin, which a person presses.
    operation(
        interfaceClass = StartMediaIndexPass::class,
        protocolSchema = StartMediaIndexPass.Schema,
        roFactory = ::StartMediaIndexPassRo,
    )
    // `drive-content-search.md` §17 — the document pass's manual twin. ⚠ The scheduled
    // `documentIndexPass` has no RO, for `MediaIndexPass`'s reason.
    operation(
        interfaceClass = org.tenshu.inference.StartDocumentIndexPass::class,
        protocolSchema = org.tenshu.inference.StartDocumentIndexPass.Schema,
        roFactory = ::StartDocumentIndexPassRo,
    )

    // 1c-3 — the stream op. ⚠ `ModelDownloadProgress` needs no `roFactory`: it is only ever read
    // out of a pushed stream element, never used as a chain-DSL receiver, and never returned bare.
    operation(
        interfaceClass = DownloadProgress::class,
        protocolSchema = DownloadProgress.Schema,
        roFactory = ::DownloadProgressRo,
    )

    // 1e-3 — the index pass's stream op. ⚠ `MediaIndexProgress` needs no `roFactory` for the same
    // reason `ModelDownloadProgress` does not: it is only ever read out of a pushed stream element,
    // never used as a chain-DSL receiver, and never returned bare.
    operation(
        interfaceClass = IndexProgress::class,
        protocolSchema = IndexProgress.Schema,
        roFactory = ::IndexProgressRo,
    )

    // v3 — People & pets' revision stream (`photos-pets.md` §10.19). Its element is a bare integer.
    operation(
        interfaceClass = org.tenshu.inference.PeopleIndexChanges::class,
        protocolSchema = org.tenshu.inference.PeopleIndexChanges.Schema,
        roFactory = ::PeopleIndexChangesRo,
    )

    service(
        interfaceClass = InferenceService::class,
        serviceSchema = InferenceService.Schema,
        roFactory = ::InferenceServiceRo,
    )
}
