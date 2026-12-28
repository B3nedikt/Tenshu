package org.tenshu.mail.common

import org.tenshu.core.common.impl.TStringDto
import org.tenshu.core.common.module.composite
import org.tenshu.core.common.module.dynamicProperty
import org.tenshu.core.common.module.fulfilValueRequirement
import org.tenshu.core.common.module.operation
import org.tenshu.core.common.module.valueProperty
import org.tenshu.core.common.module.service
import org.tenshu.core.common.module.tModule
import org.tenshu.core.common.module.trait
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.core.trait.ContentReferencing
import org.tenshu.mail.Bytes
import org.tenshu.mail.ContentRef
import org.tenshu.mail.GetMailAttachmentBytes
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailAttachmentDataIdProvider
import org.tenshu.mail.MailAccount
import org.tenshu.mail.MailAccountChange
import org.tenshu.mail.MailAccountChangeDataIdProvider
import org.tenshu.mail.common.impl.MailAccountChangeDataIdProviderImpl
import org.tenshu.mail.common.impl.MailAccountChangeDto
import org.tenshu.mail.common.impl.MailAccountChangeRo
import org.tenshu.mail.MailAccountDataIdProvider
import org.tenshu.mail.MailInboxKey
import org.tenshu.mail.MailInboxKeyDataIdProvider
import org.tenshu.mail.common.impl.MailAccountDataIdProviderImpl
import org.tenshu.mail.common.impl.MailAccountDto
import org.tenshu.mail.common.impl.MailAccountRo
import org.tenshu.mail.common.impl.MailInboxKeyDataIdProviderImpl
import org.tenshu.mail.common.impl.MailInboxKeyDto
import org.tenshu.mail.common.impl.MailInboxKeyRo
import org.tenshu.mail.MailLabel
import org.tenshu.mail.MailLabelDataIdProvider
import org.tenshu.mail.common.impl.MailLabelDataIdProviderImpl
import org.tenshu.mail.common.impl.MailLabelDto
import org.tenshu.mail.common.impl.MailLabelRo
import org.tenshu.mail.MailLabelEntry
import org.tenshu.mail.MailLabelEntryDataIdProvider
import org.tenshu.mail.common.impl.MailLabelEntryDataIdProviderImpl
import org.tenshu.mail.common.impl.MailLabelEntryDto
import org.tenshu.mail.common.impl.MailLabelEntryRo
import org.tenshu.mail.MailMessage
import org.tenshu.mail.MailMessageDataIdProvider
import org.tenshu.mail.MailOutboxEntry
import org.tenshu.mail.MailOutboxEntryDataIdProvider
import org.tenshu.mail.MailService
import org.tenshu.mail.MailSyncResult
import org.tenshu.mail.common.impl.MailAttachmentDataIdProviderImpl
import org.tenshu.mail.common.impl.MailAttachmentDto
import org.tenshu.mail.common.impl.MailAttachmentRo
import org.tenshu.mail.common.impl.MailMessageDataIdProviderImpl
import org.tenshu.mail.common.impl.MailMessageDto
import org.tenshu.mail.common.impl.MailMessageRo
import org.tenshu.mail.common.impl.MailOutboxEntryDataIdProviderImpl
import org.tenshu.mail.common.impl.MailOutboxEntryDto
import org.tenshu.mail.common.impl.MailOutboxEntryRo
import org.tenshu.mail.common.impl.MailSyncResultDto
import org.tenshu.mail.MailThreadDigest
import org.tenshu.mail.MailThreadDigestDataIdProvider
import org.tenshu.mail.common.impl.MailThreadDigestDataIdProviderImpl
import org.tenshu.mail.common.impl.MailThreadDigestDto
import org.tenshu.mail.MailListing
import org.tenshu.mail.MailListingDataIdProvider
import org.tenshu.mail.common.impl.MailListingDataIdProviderImpl
import org.tenshu.mail.common.impl.MailListingDto
import org.tenshu.mail.MailView
import org.tenshu.mail.MailViewDataIdProvider
import org.tenshu.mail.MailViewTotals
import org.tenshu.mail.MailViewTotalsDataIdProvider
import org.tenshu.mail.common.impl.MailViewDataIdProviderImpl
import org.tenshu.mail.common.impl.MailViewDto
import org.tenshu.mail.common.impl.MailViewRo
import org.tenshu.mail.common.impl.MailViewTotalsDataIdProviderImpl
import org.tenshu.mail.common.impl.MailViewTotalsDto
import org.tenshu.mail.MailThreadIndexState
import org.tenshu.mail.MailThreadIndexStateDataIdProvider
import org.tenshu.mail.common.impl.MailThreadIndexStateDataIdProviderImpl
import org.tenshu.mail.common.impl.MailThreadIndexStateDto
import org.tenshu.mail.common.impl.MailListingRo
import org.tenshu.mail.common.impl.MailThreadDigestRo
import org.tenshu.mail.common.impl.MailViewTotalsRo
import org.tenshu.mail.common.impl.MailThreadIndexStateRo
import org.tenshu.core.common.module.schemaMigration

/**
 * The mail service's shared registrations: the six row types, the thread index's four local
 * ones, their key providers, the transient sync result and the service.
 *
 * ⚠ The operations are registered by the **client** module (their `roFactory`) and implemented by
 * the proxy factory; `MailOperationCoverageTest` checks the two agree.
 */
val mailServiceCommonModule = tModule {

    composite(
        interfaceClass = MailMessage::class,
        dataSchema = MailMessage.Schema,
        dtoFactory = ::MailMessageDto,
        roFactory = { chain, ctx ->
            MailMessageRo(
                requestChain = chain,
                context = ctx,
                schema = MailMessage.Schema,
            )
        }
    )

    composite(
        interfaceClass = MailOutboxEntry::class,
        dataSchema = MailOutboxEntry.Schema,
        dtoFactory = ::MailOutboxEntryDto,
        roFactory = { chain, ctx ->
            MailOutboxEntryRo(
                requestChain = chain,
                context = ctx,
                schema = MailOutboxEntry.Schema,
            )
        }
    )

    composite(
        interfaceClass = MailAttachment::class,
        dataSchema = MailAttachment.Schema,
        dtoFactory = ::MailAttachmentDto,
        roFactory = { chain, ctx ->
            MailAttachmentRo(
                requestChain = chain,
                context = ctx,
                schema = MailAttachment.Schema,
            )
        }
    )

    composite(
        interfaceClass = MailLabel::class,
        dataSchema = MailLabel.Schema,
        dtoFactory = ::MailLabelDto,
        roFactory = { chain, ctx ->
            MailLabelRo(
                requestChain = chain,
                context = ctx,
                schema = MailLabel.Schema,
            )
        }
    )

    composite(
        interfaceClass = MailLabelEntry::class,
        dataSchema = MailLabelEntry.Schema,
        dtoFactory = ::MailLabelEntryDto,
        roFactory = { chain, ctx ->
            MailLabelEntryRo(
                requestChain = chain,
                context = ctx,
                schema = MailLabelEntry.Schema,
            )
        }
    )

    composite(
        interfaceClass = MailAccount::class,
        dataSchema = MailAccount.Schema,
        dtoFactory = ::MailAccountDto,
        roFactory = { chain, ctx ->
            MailAccountRo(
                requestChain = chain,
                context = ctx,
                schema = MailAccount.Schema,
            )
        }
    )

    composite(
        interfaceClass = MailInboxKey::class,
        dataSchema = MailInboxKey.Schema,
        dtoFactory = ::MailInboxKeyDto,
        roFactory = { chain, ctx ->
            MailInboxKeyRo(
                requestChain = chain,
                context = ctx,
                schema = MailInboxKey.Schema,
            )
        }
    )

    // A content piece's bytes on the content plane, resolved on demand by GetMailAttachmentBytes
    // from the file store; never stored on the row.
    dynamicProperty(fromId = MailAttachment.ID, property = MailAttachment.Bytes)
    // The content identity `MailAttachment.Bytes` is addressed by: a named slot, set on every save.
    valueProperty(fromId = MailAttachment.ID, property = MailAttachment.ContentRef) { TStringDto(it as String) }
    fulfilValueRequirement(
        fromId = MailAttachment.ID,
        requirementId = ContentReferencing.CONTENT_ID,
        property = MailAttachment.ContentRef,
    )
    operation(GetMailAttachmentBytes.Schema)

    // A transient operation result: wire-parseable, never persisted.
    composite(
        interfaceClass = MailSyncResult::class,
        dataSchema = MailSyncResult.Schema,
        dtoFactory = ::MailSyncResultDto
    )

    service(MailService.Schema)
    // HR #9: v2 (`mail-mailbox-thread-index.md` §5.5): the thread index's types and relations only.
    // Empty because no stored row moved: a v1 store reads as it was, and the index is derived on
    // the next proxy start. The registration is what keeps a v1 store migrating instead of wiping
    // (`ServiceMigrationChainsReachTheirVersionTest`). ⚠ Never delete it.
    schemaMigration(org.tenshu.core.common.schema.migration.schemaMigration(MailService.ID, fromVersion = 1) {})
    // HR #9: v3 (`mail-private-email-service.md` §3.11 *Accounts and the one-way mirror*): the
    // `MailAccount` type and its relation only. Empty because no stored row moved; it keeps a v2
    // store migrating instead of wiping. ⚠ Never delete it.
    schemaMigration(org.tenshu.core.common.schema.migration.schemaMigration(MailService.ID, fromVersion = 2) {})
    // HR #9: v4 (`mail-mailbox-thread-index.md` §10.3): the `threadIndexState` relation only. Empty:
    // the state row's shape did not move, and the maintainer lists it in the relation on its next
    // start. ⚠ Never delete it.
    schemaMigration(org.tenshu.core.common.schema.migration.schemaMigration(MailService.ID, fromVersion = 3) {})
    // HR #9: v5 (`mail-private-email-service.md` §3.11 *Mail's changes on the server*): the
    // `MailAccountChange` type and its relation only. Empty because no stored row moved; it keeps a
    // v4 store migrating instead of wiping. ⚠ Never delete it.
    schemaMigration(org.tenshu.core.common.schema.migration.schemaMigration(MailService.ID, fromVersion = 4) {})
    // HR #9: v6 (§3.11 *Sending from an account*): `MailAccount` gains three optional fields, its
    // SMTP server. The step maps the frozen v5 shape onto the live one; a v5 row arrives with them
    // absent, an account that cannot send until `SetMailAccountSending`. ⚠ Never delete it.
    schemaMigration(
        org.tenshu.core.common.schema.migration.schemaMigration(MailService.ID, fromVersion = 5) {
            migration(typeId = MailAccount.ID, from = MAIL_ACCOUNT_AT_V5, to = MailAccount.Schema) {}
        },
    )
    composite(
        interfaceClass = MailAccountChange::class,
        dataSchema = MailAccountChange.Schema,
        dtoFactory = ::MailAccountChangeDto,
        roFactory = { chain, ctx -> MailAccountChangeRo(requestChain = chain, context = ctx, schema = MailAccountChange.Schema) },
    )
    trait(
        dataSchema = MailAccountChange.Schema,
        traitSchema = MailAccountChangeDataIdProvider.Schema,
        traitFactory = { context, schema ->
            MailAccountChangeDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
        }
    )
    // HR #9: v7 (`mail-mailbox-thread-index.md` §11): the `MailView` type, the `views` relation,
    // and the flat `listings` relation gone. Empty: every row involved is derived, and the index's
    // generation moved with it, so the maintainer clears the old flat listings and rebuilds into
    // per-view arrays on its next start. ⚠ Never delete it.
    schemaMigration(org.tenshu.core.common.schema.migration.schemaMigration(MailService.ID, fromVersion = 6) {})

    // The thread index (`mail-mailbox-thread-index.md` §5.1): local rows, never synced, written by
    // `MailThreadIndexMaintainer` alone. Every relation's element gets a typed RO, so a chain read
    // of it can be built (`ElementRequestObjectRegistrationTest`), the state's included (§10.3).
    composite(
        interfaceClass = MailThreadDigest::class,
        dataSchema = MailThreadDigest.Schema,
        dtoFactory = ::MailThreadDigestDto,
        roFactory = { chain, ctx -> MailThreadDigestRo(requestChain = chain, context = ctx, schema = MailThreadDigest.Schema) },
    )
    composite(
        interfaceClass = MailListing::class,
        dataSchema = MailListing.Schema,
        dtoFactory = ::MailListingDto,
        roFactory = { chain, ctx -> MailListingRo(requestChain = chain, context = ctx, schema = MailListing.Schema) },
    )
    composite(
        interfaceClass = MailView::class,
        dataSchema = MailView.Schema,
        dtoFactory = ::MailViewDto,
        roFactory = { chain, ctx -> MailViewRo(requestChain = chain, context = ctx, schema = MailView.Schema) },
    )
    composite(
        interfaceClass = MailViewTotals::class,
        dataSchema = MailViewTotals.Schema,
        dtoFactory = ::MailViewTotalsDto,
        roFactory = { chain, ctx -> MailViewTotalsRo(requestChain = chain, context = ctx, schema = MailViewTotals.Schema) },
    )
    composite(
        interfaceClass = MailThreadIndexState::class,
        dataSchema = MailThreadIndexState.Schema,
        dtoFactory = ::MailThreadIndexStateDto,
        roFactory = { chain, ctx -> MailThreadIndexStateRo(requestChain = chain, context = ctx, schema = MailThreadIndexState.Schema) },
    )
    trait(
        dataSchema = MailThreadDigest.Schema,
        traitSchema = MailThreadDigestDataIdProvider.Schema,
        traitFactory = { context, schema -> MailThreadDigestDataIdProviderImpl(context, schema as StringDataIdProviderSchema) }
    )
    trait(
        dataSchema = MailListing.Schema,
        traitSchema = MailListingDataIdProvider.Schema,
        traitFactory = { context, schema -> MailListingDataIdProviderImpl(context, schema as StringDataIdProviderSchema) }
    )
    trait(
        dataSchema = MailView.Schema,
        traitSchema = MailViewDataIdProvider.Schema,
        traitFactory = { context, schema -> MailViewDataIdProviderImpl(context, schema as StringDataIdProviderSchema) }
    )
    trait(
        dataSchema = MailViewTotals.Schema,
        traitSchema = MailViewTotalsDataIdProvider.Schema,
        traitFactory = { context, schema -> MailViewTotalsDataIdProviderImpl(context, schema as StringDataIdProviderSchema) }
    )
    trait(
        dataSchema = MailThreadIndexState.Schema,
        traitSchema = MailThreadIndexStateDataIdProvider.Schema,
        traitFactory = { context, schema -> MailThreadIndexStateDataIdProviderImpl(context, schema as StringDataIdProviderSchema) }
    )

    trait(
        dataSchema = MailMessage.Schema,
        traitSchema = MailMessageDataIdProvider.Schema,
        traitFactory = { context, schema ->
            MailMessageDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
        }
    )

    trait(
        dataSchema = MailOutboxEntry.Schema,
        traitSchema = MailOutboxEntryDataIdProvider.Schema,
        traitFactory = { context, schema ->
            MailOutboxEntryDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
        }
    )

    trait(
        dataSchema = MailAttachment.Schema,
        traitSchema = MailAttachmentDataIdProvider.Schema,
        traitFactory = { context, schema ->
            MailAttachmentDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
        }
    )

    trait(
        dataSchema = MailLabel.Schema,
        traitSchema = MailLabelDataIdProvider.Schema,
        traitFactory = { context, schema ->
            MailLabelDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
        }
    )

    trait(
        dataSchema = MailLabelEntry.Schema,
        traitSchema = MailLabelEntryDataIdProvider.Schema,
        traitFactory = { context, schema ->
            MailLabelEntryDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
        }
    )

    trait(
        dataSchema = MailAccount.Schema,
        traitSchema = MailAccountDataIdProvider.Schema,
        traitFactory = { context, schema ->
            MailAccountDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
        }
    )

    trait(
        dataSchema = MailInboxKey.Schema,
        traitSchema = MailInboxKeyDataIdProvider.Schema,
        traitFactory = { context, schema ->
            MailInboxKeyDataIdProviderImpl(context, schema as StringDataIdProviderSchema)
        }
    )
}
