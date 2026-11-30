package com.example.iptvbrowser

import android.content.Context

const val DEFAULT_PLAYLIST = "https://iptv-org.github.io/iptv/index.m3u"

/** Third-party per-country XMLTV files (IPTV-EPG.org). {cc} = lower-case country code. */
const val DEFAULT_COUNTRY_GUIDE = "https://iptv-epg.org/files/epg-{cc}.xml"

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("iptv", Context.MODE_PRIVATE)
    private val favs: MutableSet<String> = HashSet(sp.getStringSet("favs", emptySet()) ?: emptySet())

    var playlistUrl: String
        get() = sp.getString("playlist_url", DEFAULT_PLAYLIST) ?: DEFAULT_PLAYLIST
        set(v) { sp.edit().putString("playlist_url", v).apply() }

    /** Optional XMLTV guide URL(s), comma separated. Empty = use the playlist's own url-tvg header. */
    var epgUrl: String
        get() = sp.getString("epg_url", "") ?: ""
        set(v) { sp.edit().putString("epg_url", v).apply() }

    /**
     * URL template for finding a channel's guide automatically from its country, e.g.
     * https://host/epg-{cc}.xml. Empty = automatic lookup off.
     */
    var countryGuideUrl: String
        get() = sp.getString("country_guide", DEFAULT_COUNTRY_GUIDE) ?: DEFAULT_COUNTRY_GUIDE
        set(v) { sp.edit().putString("country_guide", v).apply() }

    /** Largest guide download accepted, in MB. 0 = unlimited. */
    var guideMaxMb: Int
        get() = sp.getInt("guide_max_mb", 400).coerceAtLeast(0)
        set(v) { sp.edit().putInt("guide_max_mb", v.coerceAtLeast(0)).apply() }

    /** Total size the cached guide files may take, in MB. 0 = unlimited. */
    var guideCacheMaxMb: Int
        get() = sp.getInt("guide_cache_max_mb", 500).coerceAtLeast(0)
        set(v) { sp.edit().putInt("guide_cache_max_mb", v.coerceAtLeast(0)).apply() }

    /** How long a downloaded guide file is kept and reused before it is fetched again, in hours (at least 1). */
    var guideCacheHours: Int
        get() = sp.getInt("guide_cache_hours", 12).coerceAtLeast(1)
        set(v) { sp.edit().putInt("guide_cache_hours", v.coerceAtLeast(1)).apply() }

    /** Subtitle choice made in the player: "" = player default, "off", or a language code (e.g. "eng"). */
    var subtitleLang: String
        get() = sp.getString("sub_lang", "") ?: ""
        set(v) { sp.edit().putString("sub_lang", v).apply() }

    /** Preferred audio language chosen in the player; "" = player default. */
    var audioLang: String
        get() = sp.getString("audio_lang", "") ?: ""
        set(v) { sp.edit().putString("audio_lang", v).apply() }

    var useMeta: Boolean
        get() = sp.getBoolean("use_meta", true)
        set(v) { sp.edit().putBoolean("use_meta", v).apply() }

    var hideNsfw: Boolean
        get() = sp.getBoolean("hide_nsfw", true)
        set(v) { sp.edit().putBoolean("hide_nsfw", v).apply() }

    var hideGeo: Boolean
        get() = sp.getBoolean("hide_geo", false)
        set(v) { sp.edit().putBoolean("hide_geo", v).apply() }

    /** Saved country selection: empty = all, "" = unknown country, otherwise country codes. */
    var filterCountries: Set<String>
        get() = readSet("f_countries", "f_country")
        set(v) { writeSet("f_countries", "f_country", v) }

    /** Saved language selection: empty = all, "" = unknown language, otherwise language names. */
    var filterLanguages: Set<String>
        get() = readSet("f_languages", "f_language")
        set(v) { writeSet("f_languages", "f_language", v) }

    /** Saved tag (category) selection: empty = all, "" = untagged. */
    var filterTags: Set<String>
        get() = readSet("f_tags", null)
        set(v) { writeSet("f_tags", null, v) }

    /** Entries to hide (channels matching any of them are filtered out). */
    var hideCountries: Set<String>
        get() = readSet("x_countries", null)
        set(v) { writeSet("x_countries", null, v) }

    var hideLanguages: Set<String>
        get() = readSet("x_languages", null)
        set(v) { writeSet("x_languages", null, v) }

    var hideTags: Set<String>
        get() = readSet("x_tags", null)
        set(v) { writeSet("x_tags", null, v) }

    /** Reads a saved set, falling back to the single value saved by older versions. */
    private fun readSet(key: String, legacy: String?): Set<String> {
        if (sp.contains(key)) return HashSet(sp.getStringSet(key, emptySet()) ?: emptySet())
        if (legacy != null && sp.contains(legacy)) {
            val old = sp.getString(legacy, null)
            if (old != null) return setOf(old)
        }
        return emptySet()
    }

    private fun writeSet(key: String, legacy: String?, v: Set<String>) {
        val e = sp.edit().putStringSet(key, HashSet(v))
        if (legacy != null) e.remove(legacy)
        e.apply()
    }

    /**
     * Guide lookups load only the selected channel's programmes (default). Off = load every channel of
     * the country from its guide file, which is only used for countries with a modest channel count.
     */
    var guideSelectedOnly: Boolean
        get() = sp.getBoolean("guide_selected_only", true)
        set(v) { sp.edit().putBoolean("guide_selected_only", v).apply() }

    /** URL the cached playlist file was downloaded from. */
    var playlistSrc: String
        get() = sp.getString("playlist_src", "") ?: ""
        set(v) { sp.edit().putString("playlist_src", v).apply() }

    /** URLs the guide database was imported from. */
    var epgSrc: String
        get() = sp.getString("epg_src", "") ?: ""
        set(v) { sp.edit().putString("epg_src", v).apply() }

    var epgTime: Long
        get() = sp.getLong("epg_time", 0L)
        set(v) { sp.edit().putLong("epg_time", v).apply() }

    fun epgUrls(): List<String> =
        epgUrl.split(',', '\n', ' ').map { it.trim() }.filter { it.startsWith("http") }

    fun favourites(): Set<String> = HashSet(favs)

    /** Returns true if the channel is a favourite after the toggle. */
    fun toggleFav(url: String): Boolean {
        val now = if (favs.contains(url)) { favs.remove(url); false } else { favs.add(url); true }
        sp.edit().putStringSet("favs", HashSet(favs)).apply()
        return now
    }

    fun isFav(url: String): Boolean = favs.contains(url)

    // ---- blocked channels: hidden from every list. Stored as "url<TAB>name" so the name can be shown later.

    private fun readBlocked(): LinkedHashMap<String, String> {
        val m = LinkedHashMap<String, String>()
        for (e in sp.getStringSet("blocked", emptySet()) ?: emptySet()) {
            val i = e.indexOf('\t')
            if (i > 0) m[e.substring(0, i)] = e.substring(i + 1) else m[e] = e
        }
        return m
    }

    private fun writeBlocked(m: Map<String, String>) {
        sp.edit().putStringSet("blocked", m.map { it.key + "\t" + it.value.replace('\t', ' ') }.toHashSet()).apply()
    }

    /** Blocked channels: stream URL -> channel name. */
    fun blocked(): Map<String, String> = readBlocked()

    fun blockedUrls(): Set<String> = readBlocked().keys

    fun block(url: String, name: String) {
        val m = readBlocked()
        m[url] = name
        writeBlocked(m)
    }

    fun unblock(urls: Collection<String>) {
        val m = readBlocked()
        urls.forEach { m.remove(it) }
        writeBlocked(m)
    }
}
