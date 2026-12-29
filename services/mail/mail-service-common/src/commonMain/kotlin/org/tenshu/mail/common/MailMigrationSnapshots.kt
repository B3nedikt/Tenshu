package org.tenshu.mail.common

import org.tenshu.core.schema.CompositeSchema
import org.tenshu.core.schema.composite
import org.tenshu.core.schema.int
import org.tenshu.core.schema.string
import org.tenshu.mail.MailAccount

/**
 * ⚠⚠ **Frozen** snapshot of `MailAccount` at mail service **v5**: the input shape of the v5 → v6
 * migration step. Never edit it to track `MailAccount`: it must stay exactly what v5 stored and
 * peers wrote, field for field and in order (positional composites). The live shape is
 * `MailAccount.Schema`.
 */
internal val MAIL_ACCOUNT_AT_V5: CompositeSchema = composite(
    id = MailAccount.ID,
    fields = {
        string(MailAccount.Field.ACCOUNT_ID)
        string(MailAccount.Field.ADDRESS)
        string(MailAccount.Field.HOST)
        int(MailAccount.Field.PORT)
        string(MailAccount.Field.SECURITY)
        string(MailAccount.Field.USERNAME)
        string(MailAccount.Field.LOGIN_DEVICE_ID)
        int(MailAccount.Field.CREATED_AT_EPOCH_MS)
    },
)
