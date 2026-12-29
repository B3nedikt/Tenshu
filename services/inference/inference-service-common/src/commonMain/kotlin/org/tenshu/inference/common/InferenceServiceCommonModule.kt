package org.tenshu.inference.common

import org.tenshu.core.common.module.composite
import org.tenshu.core.common.module.operation
import org.tenshu.core.common.module.service
import org.tenshu.core.common.module.schemaMigration
import org.tenshu.core.common.module.tModule
import org.tenshu.core.common.module.trait
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.inference.InferenceService
import org.tenshu.inference.AmountMention
import org.tenshu.inference.DocumentFacts
import org.tenshu.inference.DocumentFactsDataIdProvider
import org.tenshu.inference.ExtractedTextMark
import org.tenshu.inference.ExtractedTextMarkDataIdProvider
import org.tenshu.inference.common.impl.ExtractedTextMarkDataIdProviderImpl
import org.tenshu.inference.common.impl.ExtractedTextMarkDto
import org.tenshu.inference.common.impl.DocumentFactsDataIdProviderImpl
import org.tenshu.inference.common.impl.DocumentFactsDto
import org.tenshu.inference.AmountMentionDataIdProvider
import org.tenshu.inference.MediaLabel
import org.tenshu.inference.common.impl.AmountMentionDataIdProviderImpl
import org.tenshu.inference.common.impl.AmountMentionDto
import org.tenshu.inference.MediaLabelDataIdProvider
import org.tenshu.inference.common.impl.MediaLabelDataIdProviderImpl
import org.tenshu.inference.AvailableModel
import org.tenshu.inference.AvailableModels
import org.tenshu.inference.ClassifyIntent
import org.tenshu.inference.CancelModelDownload
import org.tenshu.inference.DeleteModel
import org.tenshu.inference.DownloadModel
import org.tenshu.inference.ModelDownloads
import org.tenshu.inference.DownloadProgress
import org.tenshu.inference.IndexProgress
import org.tenshu.inference.MediaIndexProgress
import org.tenshu.inference.ModelDownloadProgress
import org.tenshu.inference.ModelDownloadUnderWay
import org.tenshu.inference.InstalledModel
import org.tenshu.inference.InstalledModels
import org.tenshu.inference.IndexPassRefused
import org.tenshu.inference.MediaIndexPass
import org.tenshu.inference.StartMediaIndexPass
import org.tenshu.inference.ModelUnavailable
import org.tenshu.inference.IntentCandidate
import org.tenshu.inference.IntentChoice
import org.tenshu.inference.FaceGroups
import org.tenshu.inference.FaceGroupsUnavailable
import org.tenshu.inference.GroupedFace
import org.tenshu.inference.NameFaceGroup
import org.tenshu.inference.FaceSuggestionRejections
import org.tenshu.inference.RejectFaceSuggestion
import org.tenshu.inference.RejectedFace
import org.tenshu.inference.PhotosLike
import org.tenshu.inference.SemanticSearchUnavailable
import org.tenshu.inference.SimilarPhoto
import org.tenshu.inference.common.impl.AvailableModelDto
import org.tenshu.inference.common.impl.ContentSearchUnavailableDto
import org.tenshu.inference.common.impl.FileTextMatchDto
import org.tenshu.inference.common.impl.InstalledModelDto
import org.tenshu.inference.common.impl.IndexPassRefusedDto
import org.tenshu.inference.common.impl.MediaIndexProgressDto
import org.tenshu.inference.common.impl.MediaLabelDto
import org.tenshu.inference.common.impl.ModelDownloadProgressDto
import org.tenshu.inference.common.impl.ModelDownloadUnderWayDto
import org.tenshu.inference.common.impl.FeatureSetupStateDto
import org.tenshu.inference.common.impl.ModelUnavailableDto
import org.tenshu.inference.common.impl.SemanticSearchUnavailableDto
import org.tenshu.inference.common.impl.IntentCandidateDto
import org.tenshu.inference.common.impl.IntentChoiceDto
import org.tenshu.inference.common.impl.FaceGroupsUnavailableDto
import org.tenshu.inference.common.impl.GroupedFaceDto
import org.tenshu.inference.common.impl.RejectedFaceDto
import org.tenshu.inference.common.impl.SimilarPhotoDto

/**
 * The inference service's registration (IN-3).
 *
 * ⚠ The `SchemaMigration` chain starts at v1, the release baseline: every bump from here owes a step,
 * even an empty one, or the bump wipes every store (HR #9).
 */
val inferenceServiceCommonModule = tModule {

    service(InferenceService.Schema)
    // v1 → v2 (Pets PT-3b, `photos-pets.md` §3): four new operations (`petGroups`, `namePetGroup`,
    // `rejectPetSuggestion`, `petSuggestionRejections`) — nothing stored reshaped (a pet name is a
    // `MediaLabel` with a new capability string, `InferenceCapability` is a plain enum), so the step is
    // empty. It is registered because the chain is what the readable floor is derived from (HR #9).
    schemaMigration(
        org.tenshu.core.common.schema.migration.schemaMigration(InferenceService.ID, fromVersion = 1) {},
    )
    // v2 → v3 (`photos-pets.md` §10.19): one new stream operation, `peopleIndexChanges`, whose element
    // is a bare integer. Nothing stored reshaped, so the step is empty (HR #9).
    schemaMigration(
        org.tenshu.core.common.schema.migration.schemaMigration(InferenceService.ID, fromVersion = 2) {},
    )
    // v3 → v4 (IN-6 F6c-1, `photos-people-and-pets.md` §6a F6c.4): one new operation, `renamePerson`,
    // over the existing `MediaLabel`. Nothing stored reshaped, so the step is empty (HR #9).
    schemaMigration(
        org.tenshu.core.common.schema.migration.schemaMigration(InferenceService.ID, fromVersion = 3) {},
    )
    // v4 → v5 (`drive-content-search.md` §14): `filesContaining` gets its first caller-facing
    // schedule, and the headless `documentIndexPass` joins it. CS-1's additions (`filesContaining`,
    // `FileTextMatch`, `ContentSearchUnavailable`) were deliberately left at v4 until something
    // would call them (§10.6); this is that bump. Nothing stored reshaped, so the step is empty (HR #9).
    schemaMigration(
        org.tenshu.core.common.schema.migration.schemaMigration(InferenceService.ID, fromVersion = 4) {},
    )
    // v5 → v6 (`drive-content-search.md` §17): one new operation, `startDocumentIndexPass` — *Index
    // now* for documents — refusing with the existing `IndexPassRefused`. Nothing stored reshaped,
    // so the step is empty (HR #9).
    schemaMigration(
        org.tenshu.core.common.schema.migration.schemaMigration(InferenceService.ID, fromVersion = 5) {},
    )
    // v6 → v7 (`core-chain-aggregates.md` A2): a new row type, `AmountMention`, with its relation, and
    // `FileTextMatch.contentId` on a return shape. No stored row reshaped, so the step is empty (HR #9).
    schemaMigration(
        org.tenshu.core.common.schema.migration.schemaMigration(InferenceService.ID, fromVersion = 6) {},
    )

    // v7 → v8 (`core-chain-aggregates.md` §4.6): a new row type, `DocumentFacts`, with its relation.
    // No stored row reshaped, so the step is empty (HR #9).
    schemaMigration(
        org.tenshu.core.common.schema.migration.schemaMigration(InferenceService.ID, fromVersion = 7) {},
    )

    // v8 → v9 (`drive-content-search.md` §24): a new row type, `ExtractedTextMark`, with its relation.
    // No stored row reshaped, so the step is empty (HR #9). ⚠ Never delete it.
    schemaMigration(
        org.tenshu.core.common.schema.migration.schemaMigration(InferenceService.ID, fromVersion = 8) {},
    )

    // v9 → v10 (Pets PT-5a, `photos-pets.md` §11.5): two new operations, `petGroupingCandidates` (over
    // `GroupedFace`) and `rejectPetGrouping` (a device-local cannot-link in the pet store's rejections).
    // Nothing stored in the realm reshaped, so the step is empty (HR #9). ⚠ Never delete it.
    schemaMigration(
        org.tenshu.core.common.schema.migration.schemaMigration(InferenceService.ID, fromVersion = 9) {},
    )

    // v10 → v11 (`photos-feature-onboarding.md` OB-1): `downloadModel` gains its mobile-data choice,
    // two new operations, `cancelModelDownload` and `modelDownloads`, and the latter's row,
    // `ModelDownloadUnderWay`. Nothing stored in the realm
    // reshaped, so the step is empty (HR #9). ⚠ Never delete it.
    schemaMigration(
        org.tenshu.core.common.schema.migration.schemaMigration(InferenceService.ID, fromVersion = 10) {},
    )

    // v11 → v12 (`photos-feature-onboarding.md` OB-2): `setUpFeatures`, `featureSetups` and their row,
    // `FeatureSetupState`. Nothing stored in the realm reshaped, so the step is empty (HR #9).
    // ⚠ Never delete it.
    schemaMigration(
        org.tenshu.core.common.schema.migration.schemaMigration(InferenceService.ID, fromVersion = 11) {},
    )

    composite(
        interfaceClass = ExtractedTextMark::class,
        dataSchema = ExtractedTextMark.Schema,
        dtoFactory = ::ExtractedTextMarkDto,
    )

    composite(
        interfaceClass = DocumentFacts::class,
        dataSchema = DocumentFacts.Schema,
        dtoFactory = ::DocumentFactsDto,
    )

    composite(
        interfaceClass = AmountMention::class,
        dataSchema = AmountMention.Schema,
        dtoFactory = ::AmountMentionDto,
    )

    composite(
        interfaceClass = MediaLabel::class,
        dataSchema = MediaLabel.Schema,
        dtoFactory = ::MediaLabelDto,
    )

    // IN-4b. ⚠ `SimilarPhoto` is a RETURN shape, never a stored row — no DataId provider, no
    // `Syncable`, and nothing writes one. It needs registering all the same: an op's return type
    // that no module knows how to build comes back as an unreadable blob on the client.
    composite(
        interfaceClass = SimilarPhoto::class,
        dataSchema = SimilarPhoto.Schema,
        dtoFactory = ::SimilarPhotoDto,
    )

    // ⚠⚠ A typed error is an ordinary composite on the wire. Registering the OP but not its error
    // makes the failure path the one thing that cannot cross IPC — and it only shows up when
    // something actually fails, which is the worst moment to discover it.
    composite(
        interfaceClass = SemanticSearchUnavailable::class,
        dataSchema = SemanticSearchUnavailable.Schema,
        dtoFactory = ::SemanticSearchUnavailableDto,
    )

    // Content search (`drive-content-search.md` CS-1). ⚠ A RETURN shape like `SimilarPhoto` — no
    // DataId provider, no `Syncable`, nothing writes one — and it must stay that way: it carries a
    // piece of a document's text, and a stored or synced copy of it is exactly what CS-1 does not add.
    composite(
        interfaceClass = org.tenshu.inference.FileTextMatch::class,
        dataSchema = org.tenshu.inference.FileTextMatch.Schema,
        dtoFactory = ::FileTextMatchDto,
    )

    // ⚠⚠ Its typed error, for the reason two blocks up — and on iOS the failure path is the ONLY
    // path: with no index there `filesContaining` answers `NO_INDEX` on every call.
    composite(
        interfaceClass = org.tenshu.inference.ContentSearchUnavailable::class,
        dataSchema = org.tenshu.inference.ContentSearchUnavailable.Schema,
        dtoFactory = ::ContentSearchUnavailableDto,
    )

    // IN-6 F3. ⚠ A RETURN shape like `SimilarPhoto`, and for a sharper reason: a face GROUP is
    // rebuilt per call from device-local templates and is never stored, because storing cluster
    // identity is what would force templates onto the wire (IN-D5).
    composite(
        interfaceClass = GroupedFace::class,
        dataSchema = GroupedFace.Schema,
        dtoFactory = ::GroupedFaceDto,
    )

    // IN-6 F6c name suggestions — a device-local "this face is not X", returned to the app on this
    // device only. ⚠ A return shape like `GroupedFace`, never a stored row.
    composite(
        interfaceClass = RejectedFace::class,
        dataSchema = RejectedFace.Schema,
        dtoFactory = ::RejectedFaceDto,
    )

    // ⚠⚠ Its typed error, for the reason two blocks up — and here the failure path is the ONLY
    // path until F2 records a calibration: `faceGroups` throws `UNCALIBRATED` on every call in a
    // build without one, so an unregistered error would make the single reachable outcome the one
    // that cannot cross IPC.
    composite(
        interfaceClass = FaceGroupsUnavailable::class,
        dataSchema = FaceGroupsUnavailable.Schema,
        dtoFactory = ::FaceGroupsUnavailableDto,
    )

    // MQ-5. ⚠⚠ BOTH halves, and the param one is the easy miss: `IntentCandidate` only ever
    // travels *into* the op, so a module that registers just the return type compiles, passes a
    // proxy-side unit test, and fails at the call with "Schema not found" — which is how this was
    // found. An op's params are wire shapes exactly like its result.
    composite(
        interfaceClass = IntentCandidate::class,
        dataSchema = IntentCandidate.Schema,
        dtoFactory = ::IntentCandidateDto,
    )

    composite(
        interfaceClass = IntentChoice::class,
        dataSchema = IntentChoice.Schema,
        dtoFactory = ::IntentChoiceDto,
    )

    // IN-2c. ⚠ Both are RETURN shapes — nothing stores one and nothing filters on one — but they
    // still need registering, or an op's result comes back to the client as an unreadable blob.
    composite(
        interfaceClass = AvailableModel::class,
        dataSchema = AvailableModel.Schema,
        dtoFactory = ::AvailableModelDto,
    )

    composite(
        interfaceClass = InstalledModel::class,
        dataSchema = InstalledModel.Schema,
        dtoFactory = ::InstalledModelDto,
    )

    // ⚠⚠ The typed error, and it matters more here than anywhere else on this service: with no
    // release key every one of these four ops fails, so the error path is the ONLY path a device
    // exercises today. An unregistered error would make the single reachable outcome the one that
    // cannot cross IPC.
    composite(
        interfaceClass = ModelUnavailable::class,
        dataSchema = ModelUnavailable.Schema,
        dtoFactory = ::ModelUnavailableDto,
    )

    operation(PhotosLike.Schema)
    // CS-1 (`drive-content-search.md` §10), and its scheduled pass (§14): v5.
    operation(org.tenshu.inference.FilesContaining.Schema)
    operation(org.tenshu.inference.DocumentIndexPass.Schema)
    operation(FaceGroups.Schema)
    // IN-6 F3b. ⚠⚠ The op that makes a person's name realm data; its typed error is
    // `FaceGroupsUnavailable`, already registered above, because a refused NAME and a refused
    // READ are the same fact about the same switch.
    operation(NameFaceGroup.Schema)
    // IN-6 F6c name suggestions: the device-local "No" and its read. Neither writes realm data.
    operation(RejectFaceSuggestion.Schema)
    operation(FaceSuggestionRejections.Schema)
    // IN-6 F6c-1: person-wide rename; a merge is a rename onto a name that exists. Writes and DELETES
    // `MediaLabel` rows (A40 *Label edits*). Arrived with the v3 → v4 bump above.
    operation(org.tenshu.inference.RenamePerson.Schema)
    // Pets PT-3b (`photos-pets.md` §3): the face ops' four contracts over `pets.log` and
    // `PET_RECOGNITION`, reusing their return shapes and their typed error. ⚠ New ops are a reshape of
    // the service's wire surface: they arrived with the v1 → v2 bump below.
    operation(org.tenshu.inference.PetGroups.Schema)
    operation(org.tenshu.inference.NamePetGroup.Schema)
    operation(org.tenshu.inference.RejectPetSuggestion.Schema)
    operation(org.tenshu.inference.PetSuggestionRejections.Schema)
    // Pets PT-5a (`photos-pets.md` §11.5): *"Are these the same pet?"* — the read-only candidates and the
    // device-local "Not the same". Arrived with the v9 → v10 bump above.
    operation(org.tenshu.inference.PetGroupingCandidates.Schema)
    operation(org.tenshu.inference.RejectPetGrouping.Schema)
    operation(ClassifyIntent.Schema)
    // 1c-3. ⚠ The tick's payload — an unregistered stream element crosses as an unreadable blob,
    // and a progress bar that never moves is indistinguishable from a stalled download.
    composite(
        interfaceClass = ModelDownloadProgress::class,
        dataSchema = ModelDownloadProgress.Schema,
        dtoFactory = ::ModelDownloadProgressDto,
    )

    composite(
        interfaceClass = ModelDownloadUnderWay::class,
        dataSchema = ModelDownloadUnderWay.Schema,
        dtoFactory = ::ModelDownloadUnderWayDto,
    )

    composite(
        interfaceClass = org.tenshu.inference.FeatureSetupState::class,
        dataSchema = org.tenshu.inference.FeatureSetupState.Schema,
        dtoFactory = ::FeatureSetupStateDto,
    )

    // IN-D6 (1e-3). ⚠ The index pass's tick — same reasoning as the download tick above: an
    // unregistered stream element crosses as an unreadable blob, and a progress bar that never
    // moves is indistinguishable from a pass that is stuck.
    composite(
        interfaceClass = MediaIndexProgress::class,
        dataSchema = MediaIndexProgress.Schema,
        dtoFactory = ::MediaIndexProgressDto,
    )

    operation(AvailableModels.Schema)
    operation(InstalledModels.Schema)
    operation(DownloadModel.Schema)
    operation(DeleteModel.Schema)
    operation(CancelModelDownload.Schema)
    operation(ModelDownloads.Schema)
    operation(org.tenshu.inference.SetUpFeatures.Schema)
    operation(org.tenshu.inference.FeatureSetups.Schema)
    operation(DownloadProgress.Schema)
    operation(IndexProgress.Schema)
    // v3: People & pets' revision stream (`photos-pets.md` §10.19).
    operation(org.tenshu.inference.PeopleIndexChanges.Schema)
    // IN-D6 (1e). ⚠⚠ Registered here like any other op: `ScheduleService` refuses to schedule an
    // id it cannot resolve, so an unregistered pass would fail at REGISTRATION — loudly, at proxy
    // init — rather than silently never running. ⚠ No client RO: `HeadlessSafe` means only the
    // scheduler dispatches it.
    operation(MediaIndexPass.Schema)
    // §34. ⚠ The manual twin of the pass above, and NOT `HeadlessSafe`: it has a receiver and a
    // client RO because a person presses it, where the scheduled one is dispatched by id alone.
    operation(StartMediaIndexPass.Schema)
    // v6 (`drive-content-search.md` §17): the document pass's manual twin, as the line above is the
    // image pass's. ⚠ Not `HeadlessSafe`: a person presses it.
    operation(org.tenshu.inference.StartDocumentIndexPass.Schema)

    // ⚠⚠ Its typed refusal. An op registered without its error makes the failure path the one thing
    // that cannot cross IPC — and a refusal is the likely outcome on a device with no model.
    composite(
        interfaceClass = IndexPassRefused::class,
        dataSchema = IndexPassRefused.Schema,
        dtoFactory = ::IndexPassRefusedDto,
    )

    trait(
        dataSchema = ExtractedTextMark.Schema,
        traitSchema = ExtractedTextMarkDataIdProvider.Schema,
        traitFactory = { context, schema ->
            ExtractedTextMarkDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
        },
    )

    trait(
        dataSchema = DocumentFacts.Schema,
        traitSchema = DocumentFactsDataIdProvider.Schema,
        traitFactory = { context, schema ->
            DocumentFactsDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
        },
    )

    trait(
        dataSchema = AmountMention.Schema,
        traitSchema = AmountMentionDataIdProvider.Schema,
        traitFactory = { context, schema ->
            AmountMentionDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
        },
    )

    trait(
        dataSchema = MediaLabel.Schema,
        traitSchema = MediaLabelDataIdProvider.Schema,
        traitFactory = { context, schema ->
            MediaLabelDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
        },
    )
}
