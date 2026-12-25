package com.f0x1d.logfox.feature.datetime.impl

import android.content.Context
import android.icu.text.SimpleDateFormat
import android.icu.util.GregorianCalendar
import android.icu.util.TimeZone
import com.f0x1d.logfox.core.preferences.api.PreferenceStateFlow
import com.f0x1d.logfox.feature.datetime.api.DateTimeFormatter
import com.f0x1d.logfox.feature.preferences.api.data.DateTimeSettingsRepository
import com.f0x1d.logfox.feature.strings.Strings
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
internal class DateTimeFormatterImpl
@Inject
constructor(
    @ApplicationContext private val context: Context,
    private val dateTimeSettingsRepository: DateTimeSettingsRepository,
) : DateTimeFormatter {

    // Create each PreferenceStateFlow once: repository.dateFormat() allocates a new Preference
    // and a new PreferenceStateFlowImpl wrapper on every invocation.
    private val dateFormatFlow: PreferenceStateFlow<String> by lazy {
        dateTimeSettingsRepository.dateFormat()
    }

    private val timeFormatFlow: PreferenceStateFlow<String> by lazy {
        dateTimeSettingsRepository.timeFormat()
    }

    // One cached formatter for date and one for time (capacity unchanged). The cache entry
    // stores normalized pattern + timeZoneId + locale fields directly, so a hit compares
    // fields without building "pattern|zone|locale" strings and without reading
    // SystemClock.elapsedRealtime() - and a zone/locale switch invalidates immediately.
    private data class CachedFormatter(
        val pattern: String,
        val timeZoneId: String,
        val locale: Locale,
        val formatter: SimpleDateFormat,
    )

    @Volatile
    private var cachedDate: CachedFormatter? = null

    @Volatile
    private var cachedTime: CachedFormatter? = null

    override fun formatDate(time: Long): String = tryFormatBy(
        dateFormatterFor(dateFormatFlow.value),
        time,
    )

    override fun formatTime(time: Long): String = tryFormatBy(
        timeFormatterFor(timeFormatFlow.value),
        time,
    )

    override fun formatForExport(time: Long) = formatDate(time)
        .withReplacedBadSymbolsForFileName + "-" +
        formatTime(time)
            .withReplacedBadSymbolsForFileName

    override val formatKey: String
        get() {
            val datePattern = dateFormatFlow.value.takeIf { it.isNotBlank() }
                ?: DateTimeSettingsRepository.DATE_FORMAT_DEFAULT
            val timePattern = timeFormatFlow.value.takeIf { it.isNotBlank() }
                ?: DateTimeSettingsRepository.TIME_FORMAT_DEFAULT

            return "$datePattern|$timePattern|${environmentKey()}"
        }

    private fun environmentKey(): String =
        TimeZone.getDefault().id + "|" + Locale.getDefault().toLanguageTag()

    private fun dateFormatterFor(pattern: String?): SimpleDateFormat {
        val normalizedPattern = pattern?.takeIf { it.isNotBlank() }
            ?: DateTimeSettingsRepository.DATE_FORMAT_DEFAULT
        val timeZoneId = TimeZone.getDefault().id
        val locale = Locale.getDefault()

        cachedDate?.let { cached ->
            if (cached.pattern == normalizedPattern &&
                cached.timeZoneId == timeZoneId &&
                cached.locale == locale
            ) {
                return cached.formatter
            }
        }

        return CachedFormatter(
            pattern = normalizedPattern,
            timeZoneId = timeZoneId,
            locale = locale,
            formatter = createFormatter(normalizedPattern, DateTimeSettingsRepository.DATE_FORMAT_DEFAULT),
        ).also { cachedDate = it }.formatter
    }

    private fun timeFormatterFor(pattern: String?): SimpleDateFormat {
        val normalizedPattern = pattern?.takeIf { it.isNotBlank() }
            ?: DateTimeSettingsRepository.TIME_FORMAT_DEFAULT
        val timeZoneId = TimeZone.getDefault().id
        val locale = Locale.getDefault()

        cachedTime?.let { cached ->
            if (cached.pattern == normalizedPattern &&
                cached.timeZoneId == timeZoneId &&
                cached.locale == locale
            ) {
                return cached.formatter
            }
        }

        return CachedFormatter(
            pattern = normalizedPattern,
            timeZoneId = timeZoneId,
            locale = locale,
            formatter = createFormatter(normalizedPattern, DateTimeSettingsRepository.TIME_FORMAT_DEFAULT),
        ).also { cachedTime = it }.formatter
    }

    private fun tryFormatBy(formatter: SimpleDateFormat, time: Long) = try {
        // android.icu.text.SimpleDateFormat is not thread safe
        synchronized(formatter) { formatter.format(time) }
    } catch (e: IllegalArgumentException) {
        context.getString(Strings.error, e.localizedMessage)
    }

    private fun createFormatter(format: String, fallback: String): SimpleDateFormat {
        // SimpleDateFormat("") does not throw - it formats every timestamp to "".
        val pattern = format.takeIf { it.isNotBlank() } ?: fallback

        return runCatching { SimpleDateFormat(pattern, Locale.getDefault()) }
            .recoverCatching { SimpleDateFormat(fallback, Locale.getDefault()) }
            .getOrElse { SimpleDateFormat(fallback, Locale.getDefault()) }
            // Without this a device whose default calendar is not Gregorian (Thai Buddhist,
            // Japanese imperial, Persian) rendered log timestamps in that calendar's year
            .apply { setCalendar(GregorianCalendar(TimeZone.getDefault())) }
    }

    private val String.withReplacedBadSymbolsForFileName get() =
        replace(":", "-")
            .replace(BAD_FILE_NAME_CHARS, "_")

    private companion object {
        /** Compiled once: an inline `toRegex()` compiled the pattern on every export name. */
        val BAD_FILE_NAME_CHARS = Regex("[^a-zA-Z0-9\\-]")
    }
}
