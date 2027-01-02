package com.f0x1d.logfox.feature.datetime.impl

import android.content.Context
import android.icu.text.SimpleDateFormat
import android.icu.util.GregorianCalendar
import android.icu.util.TimeZone
import android.os.SystemClock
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

    /**
     * Last formatted timestamp per kind: crash/stack bursts log dozens of lines within the same
     * millisecond, and every one paid an ICU `SimpleDateFormat.format` call (the most expensive
     * part of a full mapping pass). A one-entry memo keyed by the millisecond and the sampled
     * environment answers the duplicates without any formatting work.
     */
    private class TimeMemo(val millis: Long, val environment: Environment?, val text: String)

    @Volatile
    private var lastDateMemo: TimeMemo? = null

    @Volatile
    private var lastTimeMemo: TimeMemo? = null

    @Volatile
    private var cachedTime: CachedFormatter? = null

    // The format strings are read through [environment] (one SharedPreferences read per
    // pattern per second instead of one per formatted row): `formatDate`/`formatTime` used to
    // call `dateFormatFlow.value` / `timeFormatFlow.value` for every row, so a full 10 000-line
    // pass did 20 000 synchronous preference reads.
    override fun formatDate(time: Long): String {
        val environment = environment()
        val memo = lastDateMemo

        if (memo != null && memo.millis == time && memo.environment === environment) return memo.text

        val text = tryFormatBy(dateFormatterFor(environment.datePattern, environment), time)

        lastDateMemo = TimeMemo(time, environment, text)

        return text
    }

    override fun formatTime(time: Long): String {
        val environment = environment()
        val memo = lastTimeMemo

        if (memo != null && memo.millis == time && memo.environment === environment) return memo.text

        val text = tryFormatBy(timeFormatterFor(environment.timePattern, environment), time)

        lastTimeMemo = TimeMemo(time, environment, text)

        return text
    }

    override fun formatForExport(time: Long) = formatDate(time)
        .withReplacedBadSymbolsForFileName + "-" +
        formatTime(time)
            .withReplacedBadSymbolsForFileName

    override val formatKey: String
        get() {
            val environment = environment()

            return environment.datePattern + "|" + environment.timePattern + "|" +
                environment.timeZoneId + "|" + environment.locale.toLanguageTag()
        }

    /**
     * Everything the formatters depend on: default zone, locale and the two format patterns.
     * Sampled together once per [ENVIRONMENT_TTL_MS], so the hot path reads no preference.
     */
    private class Environment(
        val timeZoneId: String,
        val locale: Locale,
        val datePattern: String,
        val timePattern: String,
        val fetchedAt: Long,
    )

    @Volatile
    private var cachedEnvironment: Environment? = null

    /**
     * Amortises the clock read behind [environment]: the TTL check used to call
     * `SystemClock.elapsedRealtime()` (one JNI round trip) for both the date and the time of
     * every formatted row - 2N calls on a full pass. Re-checking every 32nd format keeps the
     * TTL accurate to a few milliseconds of work while removing ~97% of those calls.
     */
    private val environmentChecks = java.util.concurrent.atomic.AtomicInteger()

    /**
     * Default zone id and locale, re-read at most once per [ENVIRONMENT_TTL_MS].
     *
     * `android.icu.util.TimeZone.getDefault()` returns a clone of the default zone on every call
     * (it copies the whole transition table), and the formatter getters ran it - plus
     * `Locale.getDefault()` - for every formatted row, twice (date and time), even when the
     * formatter cache hit. A short TTL keeps a zone/locale switch effective within a second
     * while the hot path allocates nothing.
     */
    private fun environment(): Environment {
        val current = cachedEnvironment

        if (current != null && (environmentChecks.incrementAndGet() and 31) != 0) return current

        val now = SystemClock.elapsedRealtime()

        if (current != null && now - current.fetchedAt < ENVIRONMENT_TTL_MS) return current

        val fresh = Environment(
            timeZoneId = TimeZone.getDefault().id,
            locale = Locale.getDefault(),
            datePattern = dateFormatFlow.value.takeIf { it.isNotBlank() }
                ?: DateTimeSettingsRepository.DATE_FORMAT_DEFAULT,
            timePattern = timeFormatFlow.value.takeIf { it.isNotBlank() }
                ?: DateTimeSettingsRepository.TIME_FORMAT_DEFAULT,
            fetchedAt = now,
        )

        cachedEnvironment = fresh

        return fresh
    }

    private fun dateFormatterFor(
        pattern: String?,
        environment: Environment = environment(),
    ): SimpleDateFormat {
        val normalizedPattern = pattern?.takeIf { it.isNotBlank() }
            ?: DateTimeSettingsRepository.DATE_FORMAT_DEFAULT
        val timeZoneId = environment.timeZoneId
        val locale = environment.locale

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

    private fun timeFormatterFor(
        pattern: String?,
        environment: Environment = environment(),
    ): SimpleDateFormat {
        val normalizedPattern = pattern?.takeIf { it.isNotBlank() }
            ?: DateTimeSettingsRepository.TIME_FORMAT_DEFAULT
        val timeZoneId = environment.timeZoneId
        val locale = environment.locale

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

        /** Zone/locale re-check interval of [environment]; one second is invisible to a user. */
        const val ENVIRONMENT_TTL_MS = 1_000L
    }
}
