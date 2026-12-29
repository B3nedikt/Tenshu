package app.tenshu.control.ui.screens.services

import java.math.BigDecimal
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Currency
import java.util.Date

// `java.text`, not `java.time`: the same code runs on Android back to API 24 without desugaring.
internal actual fun formatPlanPeriodDate(epochMs: Long, withTime: Boolean): String {
    val format = if (withTime) DateFormat.getDateTimeInstance(DateFormat.LONG, DateFormat.SHORT)
    else DateFormat.getDateInstance(DateFormat.LONG)
    return format.format(Date(epochMs))
}

internal actual fun formatPlanPrice(micros: Long, currency: String): String {
    val amount = BigDecimal.valueOf(micros, 6)
    val known = runCatching { Currency.getInstance(currency) }.getOrNull()
        ?: return "${amount.stripTrailingZeros().toPlainString()} $currency"
    return NumberFormat.getCurrencyInstance().apply { this.currency = known }.format(amount)
}
