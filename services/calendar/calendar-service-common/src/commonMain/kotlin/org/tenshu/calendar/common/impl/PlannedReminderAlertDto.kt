package org.tenshu.calendar.common.impl

import org.tenshu.calendar.PlannedReminderAlert
import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto

internal class PlannedReminderAlertDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), PlannedReminderAlert
