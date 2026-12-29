package org.tenshu.calendar.common.impl

import org.tenshu.calendar.ReminderAlertPlan
import org.tenshu.core.Data
import org.tenshu.core.common.impl.CompositeDto

internal class ReminderAlertPlanDto(
    fieldValues: List<Data?>,
) : CompositeDto(fieldValues), ReminderAlertPlan
