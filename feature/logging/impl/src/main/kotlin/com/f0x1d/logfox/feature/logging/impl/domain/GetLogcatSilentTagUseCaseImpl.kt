package com.f0x1d.logfox.feature.logging.impl.domain

import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.logging.api.domain.GetLogcatSilentTagUseCase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.Locale
import javax.inject.Inject

internal class GetLogcatSilentTagUseCaseImpl @Inject constructor(
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : GetLogcatSilentTagUseCase {

    private companion object {
        val KEYS = listOf("persist.log.tag", "log.tag")

        // S = silent (nothing at all), W = warnings only (no debug/info/verbose)
        val SILENT_VALUES = setOf("S", "W")
    }

    // Runs a process in the fallback path, so it must never run on the main thread: this
    // used to fork `getprop` and block readText() on Main every time the log screen opened
    override suspend fun invoke(): String? = withContext(ioDispatcher) {
        for (key in KEYS) {
            val value = systemProperty(key)?.trim()?.uppercase(Locale.ROOT) ?: continue

            if (value in SILENT_VALUES) return@withContext "$key=$value"
        }

        null
    }

    // Resolved once: this runs when the logs screen opens, and every call used to repeat
    // Class.forName + getMethod (and the getprop fallback forked a process per call)
    private val systemPropertiesGet by lazy {
        runCatching {
            val clazz = Class.forName("android.os.SystemProperties")

            clazz.getMethod("get", String::class.java)
        }.getOrNull()
    }

    /** "" = absent. Property values do not change for the life of the process. */
    private val propertyCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun systemProperty(key: String): String? {
        propertyCache[key]?.let { cached -> return cached.takeIf { it.isNotEmpty() } }

        val value = systemPropertiesGet?.let { get ->
            runCatching { get.invoke(null, key) as? String }.getOrNull()
        }?.takeIf { it.isNotBlank() } ?: propertyWithGetprop(key)

        propertyCache[key] = value.orEmpty()

        return value
    }

    private fun propertyWithGetprop(key: String): String? =
        runCatching {
            val process = Runtime.getRuntime().exec(arrayOf("getprop", key))

            try {
                // getprop does not write to stderr, but the pipe was left open and the
                // child never destroyed: two descriptors leaked per call
                runCatching { process.errorStream.close() }

                process.inputStream.bufferedReader().use { it.readText() }.trim()
            } finally {
                runCatching { process.destroy() }
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
}
