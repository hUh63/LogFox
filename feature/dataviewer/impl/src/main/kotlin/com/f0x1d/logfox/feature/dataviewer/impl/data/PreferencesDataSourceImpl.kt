package com.f0x1d.logfox.feature.dataviewer.impl.data

import android.content.Context
import android.util.Xml
import com.f0x1d.logfox.core.di.IODispatcher
import com.f0x1d.logfox.feature.dataviewer.api.model.PreferenceEntry
import com.f0x1d.logfox.feature.dataviewer.api.model.SharedPreferencesFile
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FileNotFoundException
import javax.inject.Inject

internal class PreferencesDataSourceImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    @IODispatcher private val ioDispatcher: CoroutineDispatcher,
) : PreferencesDataSource {

    private companion object {
        const val SHARED_PREFERENCES_DIRECTORY = "shared_prefs"

        const val XML_EXTENSION = ".xml"

        const val MAP_TAG = "map"

        const val SET_TAG = "set"

        const val NULL_TAG = "null"

        const val NULL_VALUE = "NULL"

        const val NAME_ATTRIBUTE = "name"
    }

    /**
     * The directory of our own package is listed directly: `getSharedPreferences()` only knows
     * about the files that were already opened by this process, and an unused file has to show
     * up as well.
     */
    override fun localSharedPreferences(): List<SharedPreferencesFile> {
        val directory = File(context.applicationInfo.dataDir, SHARED_PREFERENCES_DIRECTORY)
        val files = runCatching { directory.listFiles() }.getOrNull() ?: return emptyList()

        return files
            .filter { file -> file.isFile && file.name.endsWith(XML_EXTENSION) }
            .map { file ->
                SharedPreferencesFile(
                    name = file.name.removeSuffix(XML_EXTENSION),
                    path = file.absolutePath,
                    sizeBytes = file.length(),
                )
            }
            .sortedBy(SharedPreferencesFile::name)
    }

    override suspend fun entries(preferencesPath: String): List<PreferenceEntry> = withContext(ioDispatcher) {
        val file = File(preferencesPath)
        if (!file.exists()) throw FileNotFoundException("file not found: $preferencesPath")

        val parser = Xml.newPullParser()

        file.inputStream().use { input ->
            parser.setInput(input, null)

            parse(parser)
        }
    }

    private fun parse(parser: XmlPullParser): List<PreferenceEntry> {
        val entries = mutableListOf<PreferenceEntry>()

        var event = parser.eventType

        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                val tag = parser.name

                if (tag != MAP_TAG) {
                    val key = parser.getAttributeValue(null, NAME_ATTRIBUTE) ?: ""

                    val value = when (tag) {
                        NULL_TAG -> NULL_VALUE

                        SET_TAG -> readSet(parser)

                        else -> parser.nextText()
                    }

                    entries.add(PreferenceEntry(key = key, value = value, type = tag))
                }
            }

            event = parser.next()
        }

        return entries
    }

    /** `<set>` holds one `<string>` child per element, they are joined into a readable list. */
    private fun readSet(parser: XmlPullParser): String {
        val values = mutableListOf<String>()

        var event = parser.next()

        while (!(event == XmlPullParser.END_TAG && parser.name == SET_TAG)) {
            if (event == XmlPullParser.END_DOCUMENT) break

            if (event == XmlPullParser.START_TAG) {
                values.add(parser.nextText())
            }

            event = parser.next()
        }

        return values.joinToString(separator = ", ", prefix = "[", postfix = "]")
    }
}
