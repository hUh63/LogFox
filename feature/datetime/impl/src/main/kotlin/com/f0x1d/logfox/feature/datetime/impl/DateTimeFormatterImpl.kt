package com.f0x1d.logfox.feature.datetime.impl

import android.content.Context
import android.icu.text.SimpleDateFormat
import android.icu.util.GregorianCalendar
import android.icu.util.TimeZone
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

    // Formatters are cached against the pattern they were built for, so changing the
    // date/time format in settings takes effect immediately instead of after a process
    // restart. An invalid user-supplied pattern falls back to the default pattern instead
    // of throwing from a lazy initializer (which used to crash the whole screen).
    // Pattern and formatter are kept in one immutable holder, written with a single volatile
    // write: as two separate fields a reader could see the new pattern with the old formatter
    // and render part of a screen (or an export) with the previous format
    private data class CachedFormatter(val key: String, val formatter: SimpleDateFormat)

    @Volatile
    private var cachedDate: CachedFormatter? = null

    @Volatile
    private var cachedTime: CachedFormatter? = null

    override fun formatDate(time: Long): String = tryFormatBy(
        dateFormatterFor(dateTimeSettingsRepository.dateFormat().value),
        time,
    )

    override fun formatTime(time: Long): String = tryFormatBy(
        timeFormatterFor(dateTimeSettingsRepository.timeFormat().value),
        time,
    )

    override fun formatForExport(time: Long) = formatDate(time)
        .withReplacedBadSymbolsForFileName + "-" +
        formatTime(time)
            .withReplacedBadSymbolsForFileName

    override val formatKey: String
        get() = dateTimeSettingsRepository.dateFormat().value.orEmpty() + "|" +
            dateTimeSettingsRepository.timeFormat().value.orEmpty() + "|" + environmentKey()

    // A SimpleDateFormat snapshots the default time zone and locale when the Calendar is built.
    // The cache key used to be the pattern alone, so a time zone or locale change while the app
    // was running kept rendering every timestamp with the old offset for the rest of the process.
    @Volatile
    private var envKeyCached: String? = null

    @Volatile
    private var envKeyAt = 0L

    // Called once per formatted date and time (twice per log line when mapping a list).
    // The default TimeZone/Locale are cheap to read but the string building was not, so cache
    // the key briefly; a real time zone/locale change is picked up within a second.
    private fun environmentKey(): String {
        val now = android.os.SystemClock.elapsedRealtime()
        envKeyCached?.let { cached -> if (now - envKeyAt < ENV_KEY_TTL_MS) return cached }
        return (TimeZone.getDefault().id + "|" + Locale.getDefault().toLanguageTag()).also {
            envKeyCached = it
            envKeyAt = now
        }
    }

    private fun dateFormatterFor(pattern: String?): SimpleDateFormat {
        val key = pattern.orEmpty() + "|" + environmentKey()

        cachedDate?.let { if (it.key == key) return it.formatter }

        return CachedFormatter(
            key,
            createFormatter(pattern.orEmpty(), DateTimeSettingsRepository.DATE_FORMAT_DEFAULT),
        ).also { cachedDate = it }.formatter
    }

    private fun timeFormatterFor(pattern: String?): SimpleDateFormat {
        val key = pattern.orEmpty() + "|" + environmentKey()

        cachedTime?.let { if (it.key == key) return it.formatter }

        return CachedFormatter(
            key,
            createFormatter(pattern.orEmpty(), DateTimeSettingsRepository.TIME_FORMAT_DEFAULT),
        ).also { cachedTime = it }.formatter
    }

    private fun tryFormatBy(formatter: SimpleDateFormat, time: Long) = try {
        // android.icu.text.SimpleDateFormat is not thread safe
        synchronized(formatter) { formatter.format(time) }
    } catch (e: IllegalArgumentException) {
        context.getString(Strings.error, e.localizedMessage)
    }

    private fun createFormatter(format: String, fallback: String): SimpleDateFormat =
        runCatching { SimpleDateFormat(format, Locale.getDefault()) }
            .recoverCatching { SimpleDateFormat(fallback, Locale.getDefault()) }
            .getOrElse { SimpleDateFormat(fallback, Locale.getDefault()) }
            // Without this a device whose default calendar is not Gregorian (Thai Buddhist,
            // Japanese imperial, Persian) rendered log timestamps in that calendar's year
            .apply { setCalendar(GregorianCalendar(TimeZone.getDefault())) }

    private val String.withReplacedBadSymbolsForFileName get() =
        replace(":", "-")
            .replace(BAD_FILE_NAME_CHARS, "_")

    private companion object {
        const val ENV_KEY_TTL_MS = 1_000L
        /** Compiled once: an inline `toRegex()` compiled the pattern on every export name. */
        val BAD_FILE_NAME_CHARS = Regex("[^a-zA-Z0-9\\-]")
    }
}
