package pl.albion.marketscanner.util

import java.text.NumberFormat
import java.util.Locale

/** Formats monetary values for display. Keep raw numeric values unchanged for calculations/API. */
object SilverFormat {
    fun format(value: Long): String {
        val number = NumberFormat.getIntegerInstance(Locale("pl", "PL")).format(value)
        return "$number s"
    }

    fun formatSigned(value: Long): String {
        val sign = if (value >= 0) "+" else "−"
        return sign + format(kotlin.math.abs(value))
    }
}
