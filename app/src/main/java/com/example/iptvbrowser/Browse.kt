package com.example.iptvbrowser

/**
 * Current browse filters. An empty set means "all". Within one set the choices are OR-ed
 * (Canada + France shows both); the three sets are AND-ed. "" in a set means "unknown".
 */
data class Filter(
    val countries: Set<String> = emptySet(),
    val languages: Set<String> = emptySet(),
    val tags: Set<String> = emptySet(),
    val favOnly: Boolean = false,
    val query: String = "",
    // Hidden entries: a channel that matches any of these is filtered out, whatever else is ticked.
    val notCountries: Set<String> = emptySet(),
    val notLanguages: Set<String> = emptySet(),
    val notTags: Set<String> = emptySet(),
) {
    val hasSelection: Boolean
        get() = countries.isNotEmpty() || languages.isNotEmpty() || tags.isNotEmpty() ||
            notCountries.isNotEmpty() || notLanguages.isNotEmpty() || notTags.isNotEmpty()

    fun clearedSelection() = copy(
        countries = emptySet(), languages = emptySet(), tags = emptySet(),
        notCountries = emptySet(), notLanguages = emptySet(), notTags = emptySet(),
    )
}

data class Facet(val key: String?, val label: String, val count: Int)

class BrowseResult(
    val channels: List<Channel>,
    val countries: List<Facet>,
    val languages: List<Facet>,
    val tags: List<Facet>,
)

/**
 * Holds every channel once (sorted by name) and answers filter queries.
 * Facet counts for each list ignore that list's own filter but respect the other two, so picking a
 * country still shows which tags and languages exist inside it.
 */
class ChannelIndex(all: List<Channel>, private val countryName: (String) -> String) {
    private val sorted: List<Channel> =
        all.sortedWith(compareBy<Channel>({ TextUtil.fold(it.name) }, { it.id }))
    private val search: Array<String> = Array(sorted.size) { TextUtil.fold(sorted[it].name) }
    private val tagKeys: Array<List<String>> = Array(sorted.size) { tagsOf(sorted[it].category) }

    val size: Int get() = sorted.size

    private fun langKeys(c: Channel): List<String> = if (c.languages.isEmpty()) UNKNOWN_LIST else c.languages

    fun browse(f: Filter, favs: Set<String>, blocked: Set<String> = emptySet()): BrowseResult {
        val tokens = TextUtil.fold(f.query).split(' ', '\t').filter { it.isNotEmpty() }
        val rows = ArrayList<Channel>()
        val countryCounts = HashMap<String, Int>()
        val langCounts = HashMap<String, Int>()
        val tagCounts = HashMap<String, Int>()
        var passCountryFacet = 0
        var passLangFacet = 0
        var passTagFacet = 0

        for (i in sorted.indices) {
            val c = sorted[i]
            if (c.url in blocked) continue // blocked channels never appear, nor count in the facets
            if (f.favOnly && c.url !in favs) continue
            if (tokens.isNotEmpty()) {
                val s = search[i]
                var ok = true
                for (t in tokens) if (!s.contains(t)) { ok = false; break }
                if (!ok) continue
            }
            val langs = langKeys(c)
            val tags = tagKeys[i]
            val okCountry = (f.countries.isEmpty() || c.country in f.countries) && c.country !in f.notCountries
            val okLang = (f.languages.isEmpty() || langs.any { it in f.languages }) && langs.none { it in f.notLanguages }
            val okTag = (f.tags.isEmpty() || tags.any { it in f.tags }) && tags.none { it in f.notTags }

            if (okLang && okTag) {
                passCountryFacet++
                countryCounts.merge(c.country, 1, Int::plus)
            }
            if (okCountry && okTag) {
                passLangFacet++
                for (k in langs) langCounts.merge(k, 1, Int::plus)
            }
            if (okCountry && okLang) {
                passTagFacet++
                for (k in tags) tagCounts.merge(k, 1, Int::plus)
            }
            if (okCountry && okLang && okTag) rows.add(c)
        }

        // Keep every active selection visible even if it currently matches nothing.
        (f.countries + f.notCountries).forEach { countryCounts.putIfAbsent(it, 0) }
        (f.languages + f.notLanguages).forEach { langCounts.putIfAbsent(it, 0) }
        (f.tags + f.notTags).forEach { tagCounts.putIfAbsent(it, 0) }

        return BrowseResult(
            rows,
            facets("All countries", passCountryFacet, countryCounts) { countryLabel(it) },
            facets("All languages", passLangFacet, langCounts) { if (it.isEmpty()) "Unknown" else it },
            facets("All tags", passTagFacet, tagCounts) { if (it.isEmpty()) "Untagged" else it },
        )
    }

    private fun facets(allLabel: String, allCount: Int, counts: Map<String, Int>, label: (String) -> String): List<Facet> {
        val out = ArrayList<Facet>(counts.size + 1)
        out.add(Facet(null, allLabel, allCount))
        counts.entries
            .map { (k, n) -> Facet(k, label(k), n) }
            .sortedWith(compareBy<Facet>({ it.key == "" }, { TextUtil.fold(it.label) }))
            .forEach { out.add(it) }
        return out
    }

    private fun countryLabel(code: String): String {
        if (code.isEmpty()) return "Unknown"
        val flag = TextUtil.flag(code)
        val name = countryName(code)
        return if (flag.isEmpty()) name else "$flag  $name"
    }

    companion object {
        private val UNKNOWN_LIST = listOf("")

        /** Tags of a channel: its playlist category split on ';' (iptv-org) or ','; [""] when none. */
        fun tagsOf(category: String): List<String> {
            val t = category.split(';', ',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            return if (t.isEmpty()) UNKNOWN_LIST else t
        }
    }
}
