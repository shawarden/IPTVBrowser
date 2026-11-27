package com.example.iptvbrowser

import android.util.JsonReader
import android.util.JsonToken
import java.io.File

/**
 * Country / language / adult-flag data from the iptv-org API
 * (channels.json, feeds.json, countries.json, languages.json), keyed by lower-case channel id.
 */
class Metadata(
    val channelCountry: Map<String, String>,
    val channelNsfw: Set<String>,
    /** "channelid" -> union of the languages of all its feeds. */
    val channelLangs: Map<String, List<String>>,
    /** "channelid@feedid" -> languages of that feed. */
    val feedLangs: Map<String, List<String>>,
    /** Upper-case country code -> name. */
    val countryNames: Map<String, String>,
    /** Lower-case language code -> name. */
    val languageNames: Map<String, String>,
)

object MetadataLoader {
    const val BASE = "https://iptv-org.github.io/api/"
    val FILES = listOf("channels.json", "feeds.json", "countries.json", "languages.json")

    private fun JsonReader.forEachInArray(block: () -> Unit) {
        beginArray()
        while (hasNext()) block()
        endArray()
    }

    private fun JsonReader.forEachField(block: (String) -> Unit) {
        beginObject()
        while (hasNext()) block(nextName())
        endObject()
    }

    private fun JsonReader.str(): String? = when (peek()) {
        JsonToken.STRING, JsonToken.NUMBER -> nextString()
        else -> { skipValue(); null }
    }

    private fun JsonReader.bool(): Boolean =
        if (peek() == JsonToken.BOOLEAN) nextBoolean() else { skipValue(); false }

    private fun JsonReader.strList(): List<String> {
        if (peek() != JsonToken.BEGIN_ARRAY) { skipValue(); return emptyList() }
        val l = ArrayList<String>()
        beginArray()
        while (hasNext()) {
            if (peek() == JsonToken.STRING) l.add(nextString()) else skipValue()
        }
        endArray()
        return l
    }

    private inline fun readArray(file: File, block: (JsonReader) -> Unit) {
        if (!file.exists()) return
        file.reader(Charsets.UTF_8).buffered().use { br ->
            JsonReader(br).use { block(it) }
        }
    }

    /** [wanted] = lower-case base channel ids present in the playlist (limits memory use). */
    fun load(dir: File, wanted: Set<String>): Metadata {
        val channelCountry = HashMap<String, String>()
        val nsfw = HashSet<String>()
        val channelLangs = HashMap<String, MutableList<String>>()
        val feedLangs = HashMap<String, List<String>>()
        val countries = HashMap<String, String>()
        val languages = HashMap<String, String>()

        try {
            readArray(File(dir, "channels.json")) { r ->
                r.forEachInArray {
                    var id: String? = null
                    var country: String? = null
                    var adult = false
                    r.forEachField { name ->
                        when (name) {
                            "id" -> id = r.str()
                            "country" -> country = r.str()
                            "is_nsfw" -> adult = r.bool()
                            else -> r.skipValue()
                        }
                    }
                    val key = id?.lowercase()
                    if (key != null && key in wanted) {
                        country?.let { channelCountry[key] = it.uppercase() }
                        if (adult) nsfw.add(key)
                    }
                }
            }
        } catch (_: Exception) { /* partial data is fine */ }

        try {
            readArray(File(dir, "feeds.json")) { r ->
                r.forEachInArray {
                    var channel: String? = null
                    var feed: String? = null
                    var langs: List<String> = emptyList()
                    r.forEachField { name ->
                        when (name) {
                            "channel" -> channel = r.str()
                            "id" -> feed = r.str()
                            "languages" -> langs = r.strList()
                            else -> r.skipValue()
                        }
                    }
                    val ch = channel?.lowercase()
                    if (ch != null && ch in wanted && langs.isNotEmpty()) {
                        val f = feed?.lowercase()
                        if (f != null) feedLangs["$ch@$f"] = langs
                        val union = channelLangs.getOrPut(ch) { ArrayList() }
                        for (l in langs) if (l !in union) union.add(l)
                    }
                }
            }
        } catch (_: Exception) { }

        try {
            readArray(File(dir, "countries.json")) { r ->
                r.forEachInArray {
                    var code: String? = null
                    var name: String? = null
                    r.forEachField { f ->
                        when (f) {
                            "code" -> code = r.str()
                            "name" -> name = r.str()
                            else -> r.skipValue()
                        }
                    }
                    if (code != null && name != null) countries[code!!.uppercase()] = name!!
                }
            }
        } catch (_: Exception) { }

        try {
            readArray(File(dir, "languages.json")) { r ->
                r.forEachInArray {
                    var code: String? = null
                    var name: String? = null
                    r.forEachField { f ->
                        when (f) {
                            "code" -> code = r.str()
                            "name" -> name = r.str()
                            else -> r.skipValue()
                        }
                    }
                    if (code != null && name != null) languages[code!!.lowercase()] = name!!
                }
            }
        } catch (_: Exception) { }

        return Metadata(channelCountry, nsfw, channelLangs, feedLangs, countries, languages)
    }
}
