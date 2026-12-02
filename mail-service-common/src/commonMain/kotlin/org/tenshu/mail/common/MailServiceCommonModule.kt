package org.tenshu.mail.common

import org.tenshu.core.common.module.composite
import org.tenshu.core.common.module.service
import org.tenshu.core.common.module.tModule
import org.tenshu.core.common.module.trait
import org.tenshu.core.entity.StringDataIdProviderSchema
import org.tenshu.mail.MailAttachment
import org.tenshu.mail.MailAttachmentDataIdProvider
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
 * The mail service's shared registrations: the three row types, their key providers, the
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
}
