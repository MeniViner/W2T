package w2t.local

import java.text.NumberFormat
import java.util.Locale

internal fun ltrValue(value: String) = "\u2066$value\u2069"

private val units = listOf("B", "kB", "MB", "GB", "TB", "PB", "EB")

internal fun archiveSize(bytes: Long, locale: Locale): String {
    var value = bytes.coerceAtLeast(0).toDouble()
    var unit = 0
    while (value >= 999.5 && unit < units.lastIndex) {
        value /= 1000
        unit++
    }
    val number = NumberFormat.getNumberInstance(locale).apply {
        maximumFractionDigits = if (unit > 0 && value < 10) 1 else 0
        isGroupingUsed = false
    }
    return ltrValue("${number.format(value)} ${units[unit]}")
}

internal fun archiveSize(context: android.content.Context, bytes: Long) =
    archiveSize(bytes, context.resources.configuration.locales[0])
