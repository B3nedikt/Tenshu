package app.tenshu.control.ui.screens.services

/**
 * [epochMs] as a day in the device's language and zone ("17 January 2027"); [withTime] adds the
 * time of day, for a period that ends within a day.
 */
internal expect fun formatPlanPeriodDate(epochMs: Long, withTime: Boolean): String

/**
 * [micros] millionths of a unit of the ISO 4217 [currency], as the device's language writes an amount ("2,99 €").
 * A code the platform does not know is written out beside the number.
 */
internal expect fun formatPlanPrice(micros: Long, currency: String): String

/** How close the end must be for the row to name the hour too. */
internal const val PLAN_PERIOD_SHOWS_TIME_WITHIN_MS = 24 * 60 * 60 * 1_000L
