package com.example.iptvbrowser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.StringReader

class CoreTest {

    private val sample = """
        #EXTM3U url-tvg="https://example.com/a.xml.gz,https://example.com/b.xml"
        #EXTINF:-1 tvg-id="BBCOne.uk@SD" tvg-logo="https://x/bbc.png" group-title="General;News",BBC One (1080p) [Not 24/7]
        #EXTVLCOPT:http-referrer=https://ref.example/
        #EXTVLCOPT:http-user-agent=Mozilla/5.0
        https://s1.example/bbc.m3u8
        #EXTINF:-1 tvg-id="TF1.fr" group-title="General",TF1, le "premier"
        https://s2.example/tf1.m3u8
        #EXTINF:-1 tvg-country="Canada" tvg-language="French;English" group-title="XXX",Late Night
        http://s3.example/late
        #EXTINF:-1,No Id Channel
        http://s4.example/x.ts
        #EXTINF:-1 tvg-id="News12Bronx.us@SD" group-title="News",News12 Bronx [Geo-blocked]
        https://s5.example/n12.m3u8
        #EXTINF:-1 tvg-id="AWEEncore.us@SD",AWE Encore (720p) [Not 24/7]
        https://s6.example/awe.m3u8
    """.trimIndent()

    private fun parse() = M3uParser.parse(BufferedReader(StringReader(sample)))

    @Test fun detectsGeoBlockedLabels() {
        val p = parse()
        assertEquals("News12 Bronx [Geo-blocked]", p.channels[4].name)
        assertTrue(p.channels[4].geo)
        assertTrue(!p.channels[5].geo)          // "[Not 24/7]" is not geo-blocking
        assertTrue(!p.channels[0].geo)
        assertTrue(M3uParser.isGeoBlocked("Foo (Geo-locked)"))
        assertTrue(M3uParser.isGeoBlocked("Foo [geo restricted]"))
        assertTrue(M3uParser.isGeoBlocked("Foo [GEO_BLOCKED]"))
        assertTrue(!M3uParser.isGeoBlocked("Geography Channel"))
    }

    @Test fun parsesChannelsAndHeader() {
        val p = parse()
        assertEquals(6, p.channels.size)
        assertEquals(listOf("https://example.com/a.xml.gz", "https://example.com/b.xml"), p.epgUrls)
        val bbc = p.channels[0]
        assertEquals("BBC One (1080p) [Not 24/7]", bbc.name)
        assertEquals("UK", bbc.country)
        assertEquals("bbcone.uk", bbc.epgKey)
        assertEquals("https://ref.example/", bbc.referrer)
        assertEquals("Mozilla/5.0", bbc.userAgent)
        assertEquals("General;News", bbc.category)
        // options must not leak into the next channel
        assertEquals(null, p.channels[1].referrer)
        assertEquals("TF1, le \"premier\"", p.channels[1].name)
        assertEquals("FR", p.channels[1].country)
    }

    @Test fun fallbackCountryLanguageAndKeys() {
        val c = parse().channels[2]
        assertEquals("CA", c.country)
        assertEquals(listOf("French", "English"), c.languages)
        assertTrue(c.nsfw)
        val n = parse().channels[3]
        assertEquals("n:noidchannel", n.epgKey)
        assertEquals("", n.country)
    }

    @Test fun xmltvTimes() {
        assertEquals(0L, TextUtil.parseXmltvTime("19700101000000 +0000"))
        // 2026-11-26 06:30 NZDT (+13) == 2026-11-25 17:30 UTC
        assertEquals(
            TextUtil.parseXmltvTime("20261125173000 +0000"),
            TextUtil.parseXmltvTime("20261126063000 +1300")
        )
        assertEquals(1_000_000_000L * 1000, TextUtil.parseXmltvTime("20010909014640 +0000"))
        assertEquals(
            TextUtil.parseXmltvTime("20261126000000 +0000") + 5 * 3600_000L,
            TextUtil.parseXmltvTime("20261126000000 -0500")
        )
        assertEquals(TextUtil.parseXmltvTime("20260101120000"), TextUtil.parseXmltvTime("202601011200"))
        assertEquals(-1L, TextUtil.parseXmltvTime("garbage"))
        assertEquals(-1L, TextUtil.parseXmltvTime(""))
    }

    @Test fun guideTemplateExpansion() {
        val t = "https://iptv-epg.org/files/epg-{cc}.xml"
        assertEquals("https://iptv-epg.org/files/epg-gb.xml", TextUtil.expandGuideTemplate(t, "UK"))
        assertEquals("https://iptv-epg.org/files/epg-us.xml", TextUtil.expandGuideTemplate(t, "US"))
        assertEquals("https://h/EPG-NZ.xml", TextUtil.expandGuideTemplate("https://h/EPG-{CC}.xml", "nz"))
        assertEquals(null, TextUtil.expandGuideTemplate(t, ""))
        assertEquals(null, TextUtil.expandGuideTemplate("", "US"))
        assertEquals(null, TextUtil.expandGuideTemplate("ftp://x/{cc}", "US"))
    }

    @Test fun normalisationAndFlags() {
        assertEquals("bbcone", TextUtil.normName("BBC One (1080p) [Not 24/7]"))
        assertEquals("cafe", TextUtil.normName("Café"))
        assertEquals("🇬🇧", TextUtil.flag("UK"))
        assertEquals("🇺🇸", TextUtil.flag("us"))
        assertEquals("", TextUtil.flag("XYZ"))
        assertEquals("CA", TextUtil.countryFromText("Canada"))
        assertEquals("UK", TextUtil.countryFromText("United Kingdom"))
        assertEquals("NZ", TextUtil.countryFromText("nz"))
    }

    private fun ch(id: Int, name: String, country: String, vararg langs: String, cat: String = "") = Channel(
        id = id, name = name, url = "http://x/$id", tvgId = "", logo = "", category = cat,
        country = country, languages = langs.toList(), referrer = null, userAgent = null,
        epgKey = "k$id",
    )

    @Test fun browseFiltersAndFacets() {
        val idx = ChannelIndex(
            listOf(
                ch(1, "Zeta News", "US", "English", cat = "News"),
                ch(2, "Alpha TV", "CA", "English", "French", cat = "Kids;Family"),
                ch(3, "Beta Canal", "CA", "French", cat = "News"),
                ch(4, "Gamma", "", ),
            )
        ) { it }

        val all = idx.browse(Filter(), emptySet())
        assertEquals(listOf("Alpha TV", "Beta Canal", "Gamma", "Zeta News"), all.channels.map { it.name })
        assertEquals(4, all.countries.first().count)
        assertEquals("Unknown", all.countries.last().label)      // unknown sorts last
        assertEquals("Unknown", all.languages.last().label)
        assertEquals("Untagged", all.tags.last().label)
        assertEquals(listOf("All tags", "Family", "Kids", "News", "Untagged"), all.tags.map { it.label })

        val ca = idx.browse(Filter(countries = setOf("CA")), emptySet())
        assertEquals(listOf("Alpha TV", "Beta Canal"), ca.channels.map { it.name })
        assertEquals(2, ca.languages.first { it.key == "French" }.count)
        assertEquals(1, ca.languages.first { it.key == "English" }.count)
        assertTrue(ca.countries.any { it.key == "US" })            // ignores its own filter
        assertEquals(1, ca.tags.first { it.key == "News" }.count)  // tag facet respects the country

        // multi-select: Canada + US
        val two = idx.browse(Filter(countries = setOf("CA", "US")), emptySet())
        assertEquals(3, two.channels.size)

        val caFr = idx.browse(Filter(countries = setOf("CA"), languages = setOf("French")), emptySet())
        assertEquals(2, caFr.channels.size)
        val frUs = idx.browse(Filter(countries = setOf("US"), languages = setOf("French")), emptySet())
        assertEquals(0, frUs.channels.size)
        assertNotNull(frUs.countries.firstOrNull { it.key == "US" }) // selection stays visible

        // tags: multi-select OR within, AND with the other panels
        assertEquals(listOf("Alpha TV"), idx.browse(Filter(tags = setOf("Kids")), emptySet()).channels.map { it.name })
        assertEquals(
            listOf("Alpha TV", "Beta Canal", "Zeta News"),
            idx.browse(Filter(tags = setOf("Kids", "News")), emptySet()).channels.map { it.name }
        )
        assertEquals(
            listOf("Beta Canal"),
            idx.browse(Filter(countries = setOf("CA"), tags = setOf("News")), emptySet()).channels.map { it.name }
        )
        assertEquals(listOf("Gamma"), idx.browse(Filter(tags = setOf("")), emptySet()).channels.map { it.name })
        assertEquals(listOf("Family", "Kids"), ChannelIndex.tagsOf("Kids; Family").sorted())

        assertEquals(listOf("Alpha TV"), idx.browse(Filter(query = "alp"), emptySet()).channels.map { it.name })
        assertEquals(listOf("Beta Canal"), idx.browse(Filter(query = "beta can"), emptySet()).channels.map { it.name })
        assertEquals(listOf("Gamma"), idx.browse(Filter(languages = setOf("")), emptySet()).channels.map { it.name })
        assertEquals(
            listOf("Zeta News"),
            idx.browse(Filter(favOnly = true), setOf("http://x/1")).channels.map { it.name }
        )
    }

    @Test fun dedupesRepeatedProgrammes() {
        val a = Programme(1000, 2000, "News", "")
        val aDup = Programme(1000, 2000, "News", "")
        val aLonger = Programme(1000, 2000, "  NEWS ", "With a description")
        val b = Programme(2000, 3000, "News", "")      // same title, different time: a real repeat, kept
        val c = Programme(1000, 2500, "Other", "")     // same start, different title: kept
        val out = TextUtil.dedupeProgrammes(listOf(a, aDup, c, aLonger, b))
        assertEquals(3, out.size)
        assertEquals(listOf("With a description", "", ""), out.map { it.desc })
        assertEquals(listOf(1000L, 1000L, 2000L), out.map { it.start })
        assertEquals(emptyList<Programme>(), TextUtil.dedupeProgrammes(emptyList()))
    }

    @Test fun hiddenEntriesFilterChannelsOut() {
        val idx = ChannelIndex(
            listOf(
                ch(1, "One", "US", "English", cat = "News"),
                ch(2, "Two", "CA", "English", "French", cat = "Kids;Adult"),
                ch(3, "Three", "CA", "French", cat = "News"),
                ch(4, "Four", "FR", "French", cat = "Adult"),
            )
        ) { it }
        // hiding a tag removes channels that carry it, including ones that also have other tags
        val noAdult = idx.browse(Filter(notTags = setOf("Adult")), emptySet())
        assertEquals(listOf("One", "Three"), noAdult.channels.map { it.name })
        // the hidden entry stays listed (greyed by the UI) and its own count ignores its own filter
        assertEquals(2, noAdult.tags.first { it.key == "Adult" }.count)
        // hiding a language hides multi-language channels too
        val noFrench = idx.browse(Filter(notLanguages = setOf("French")), emptySet())
        assertEquals(listOf("One"), noFrench.channels.map { it.name })
        // hidden beats ticked
        val both = idx.browse(Filter(tags = setOf("News", "Adult"), notTags = setOf("Adult")), emptySet())
        assertEquals(listOf("One", "Three"), both.channels.map { it.name })
        // other panels' counts respect a hidden entry
        val ca = idx.browse(Filter(notTags = setOf("Adult")), emptySet())
        assertEquals(1, ca.countries.first { it.key == "CA" }.count)
        // hidden countries, and a hidden entry with no matches stays visible
        assertEquals(
            listOf("One", "Three"),
            idx.browse(Filter(notCountries = setOf("FR")), emptySet()).channels.map { it.name }.filter { it != "Two" }
        )
        assertTrue(idx.browse(Filter(notTags = setOf("Gone")), emptySet()).tags.any { it.key == "Gone" })
        assertTrue(Filter(notTags = setOf("x")).hasSelection)
        assertEquals(false, Filter(notTags = setOf("x")).clearedSelection().hasSelection)
    }

    @Test fun blockedChannelsAreHiddenEverywhere() {
        val idx = ChannelIndex(
            listOf(
                ch(1, "One", "US", "English", cat = "News"),
                ch(2, "Two", "US", "English", cat = "Kids"),
                ch(3, "Three", "CA", "French", cat = "News"),
            )
        ) { it }
        val r = idx.browse(Filter(), emptySet(), setOf("http://x/2"))
        assertEquals(listOf("One", "Three"), r.channels.map { it.name })
        assertEquals(1, r.countries.first { it.key == "US" }.count)       // facet counts skip blocked channels
        assertTrue(r.tags.none { it.key == "Kids" })                      // a tag only blocked channels had vanishes
        assertEquals(3, idx.browse(Filter(), emptySet()).channels.size)   // nothing blocked by default
    }
}
