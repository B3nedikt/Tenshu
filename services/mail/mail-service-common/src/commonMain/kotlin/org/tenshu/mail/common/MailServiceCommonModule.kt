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

/**
 * The mail service's shared registrations: the five row types, their key providers, the
 * transient sync result and the service.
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
}
