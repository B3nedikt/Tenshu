package org.tenshu.mail.client

import org.tenshu.core.common.TenshuClient
import org.tenshu.mail.MailService

val TenshuClient.mailService: MailService
    get() = getService(MailService.ID)
