package io.gitshard.gitshard.ui.components

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object DateFormatters {

    private class Cache(
        val locale: Locale,
        val shortDate: DateTimeFormatter,
        val dateTime: DateTimeFormatter,
    )

    @Volatile
    private var cache: Cache? = null

    fun formatShortDate(epochMillis: Long): String {
        if (epochMillis <= 0L) return ""
        return currentCache().shortDate
            .format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()))
    }

    fun formatDateTime(epochMillis: Long): String {
        if (epochMillis <= 0L) return ""
        return currentCache().dateTime
            .format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()))
    }

    fun formatDateTimeSeconds(epochSeconds: Long): String =
        if (epochSeconds <= 0L) "" else formatDateTime(epochSeconds * 1_000L)

    private fun currentCache(): Cache {
        val locale = Locale.getDefault()
        val existing = cache
        if (existing != null && existing.locale == locale) return existing
        return Cache(
            locale = locale,
            shortDate = DateTimeFormatter.ofPattern("d MMM", locale),
            dateTime = DateTimeFormatter.ofPattern("d MMM, HH:mm", locale),
        ).also { cache = it }
    }
}
