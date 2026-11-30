package com.example.iptvbrowser

import java.text.Normalizer
import java.util.Locale
import kotlin.math.max

/** Pure helpers (no Android dependencies, so they can be unit-tested on the JVM). */
object TextUtil {
    private val diacritics = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val brackets = Regex("\\([^)]*\\)|\\[[^\\]]*\\]")

    /** Lower-case and strip accents. */
    fun fold(s: String): String =
        diacritics.replace(Normalizer.normalize(s, Normalizer.Form.NFD), "").lowercase(Locale.ROOT)

    /** Name reduced to letters/digits, ignoring "(1080p)" / "[Not 24/7]" style suffixes. */
    fun normName(s: String): String {
        val t = brackets.replace(fold(s), "")
        val sb = StringBuilder(t.length)
        for (ch in t) if (ch.isLetterOrDigit()) sb.append(ch)
        return sb.toString()
    }

    /** Flag emoji for a country code ("UK" is treated as "GB"); "" if not a 2-letter code. */
    fun flag(code: String): String {
        var c = code.uppercase(Locale.ROOT)
        if (c == "UK") c = "GB"
        if (c.length != 2 || !c.all { it in 'A'..'Z' }) return ""
        val a = 0x1F1E6 + (c[0] - 'A')
        val b = 0x1F1E6 + (c[1] - 'A')
        return String(Character.toChars(a)) + String(Character.toChars(b))
    }

    private val countryByName: Map<String, String> by lazy {
        val m = HashMap<String, String>()
        for (code in Locale.getISOCountries()) {
            m[fold(Locale("", code).getDisplayCountry(Locale.ENGLISH))] = code
        }
        m["united kingdom"] = "UK"
        m["uk"] = "UK"
        m["usa"] = "US"
        m["united states of america"] = "US"
        m
    }

    /** Accepts "US", "us", "United States"; returns upper-case code or "". */
    fun countryFromText(raw: String?): String {
        val first = raw?.split(';', ',', '|')?.firstOrNull()?.trim().orEmpty()
        if (first.isEmpty()) return ""
        if (first.length == 2 && first.all { it.isLetter() }) return first.uppercase(Locale.ROOT)
        return countryByName[fold(first)] ?: ""
    }

    /** iptv-org style ids look like "BBCOne.uk" or "BBCOne.uk@SD". */
    fun countryFromId(tvgId: String): String {
        val base = tvgId.substringBefore('@')
        val dot = base.lastIndexOf('.')
        if (dot < 0) return ""
        val suffix = base.substring(dot + 1)
        return if (suffix.length == 2 && suffix.all { it in 'a'..'z' || it in 'A'..'Z' }) {
            suffix.uppercase(Locale.ROOT)
        } else ""
    }

    /**
     * Expands "{cc}" / "{CC}" in a per-country guide URL template with the channel's country code
     * (iptv-org's "UK" becomes "gb"). Returns null if there is no usable template or country.
     */
    fun expandGuideTemplate(template: String, country: String): String? {
        val t = template.trim()
        if (!t.startsWith("http") || country.isBlank()) return null
        val cc = (if (country.trim().equals("UK", ignoreCase = true)) "GB" else country.trim())
        return t.replace("{cc}", cc.lowercase(Locale.ROOT)).replace("{CC}", cc.uppercase(Locale.ROOT))
    }

    /** Days since 1970-01-01 for a proleptic Gregorian date (Howard Hinnant's algorithm). */
    fun daysFromCivil(y0: Int, m: Int, d: Int): Long {
        val y = if (m <= 2) y0 - 1 else y0
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val doy = (153 * (m + (if (m > 2) -3 else 9)) + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era.toLong() * 146097L + doe - 719468L
    }

    /**
     * Parses an XMLTV timestamp such as "20261126063000 +1300", "202611260630" or
     * "20261126063000 -0500" into epoch milliseconds. Returns -1 when it can't be parsed.
     * A missing zone is treated as UTC.
     */
    fun parseXmltvTime(raw: String): Long {
        val s = raw.trim()
        var i = 0

        fun num(n: Int): Int {
            var v = 0
            for (k in 0 until n) {
                val ch = s.getOrNull(i + k) ?: return -1
                if (ch !in '0'..'9') return -1
                v = v * 10 + (ch - '0')
            }
            i += n
            return v
        }

        fun digitAhead() = i < s.length && s[i] in '0'..'9'

        val y = num(4)
        val mo = num(2)
        val d = num(2)
        if (y < 0 || mo !in 1..12 || d !in 1..31) return -1
        var h = 0
        var mi = 0
        var se = 0
        if (digitAhead()) {
            h = num(2)
            if (h < 0) return -1
            if (digitAhead()) {
                mi = num(2)
                if (mi < 0) return -1
                if (digitAhead()) {
                    se = num(2)
                    if (se < 0) return -1
                }
            }
        }
        while (i < s.length && s[i] == ' ') i++
        var offMin = 0
        if (i < s.length && (s[i] == '+' || s[i] == '-')) {
            val sign = if (s[i] == '-') -1 else 1
            i++
            val oh = num(2)
            if (oh < 0) return -1
            if (i < s.length && s[i] == ':') i++
            val om = if (i < s.length) num(2) else 0
            offMin = sign * (oh * 60 + max(om, 0))
        }
        val days = daysFromCivil(y, mo, d)
        return (((days * 24L + h) * 60L + mi - offMin) * 60L + se) * 1000L
    }

    /**
     * Drops repeated programmes. XMLTV files often list the same showing more than once (the same channel
     * under several ids, or merged feeds). Two entries count as the same showing when they start at the
     * same moment with the same title, even if they aren't next to each other in the list. The copy
     * with the longer description is kept; order is preserved.
     */
    fun dedupeProgrammes(list: List<Programme>): List<Programme> {
        val seen = HashMap<String, Int>() // start|title -> index in out
        val out = ArrayList<Programme>(list.size)
        for (p in list) {
            val k = p.start.toString() + "|" + fold(p.title).trim()
            val at = seen[k]
            if (at == null) {
                seen[k] = out.size
                out.add(p)
            } else if (p.desc.length > out[at].desc.length) {
                out[at] = p
            }
        }
        return out
    }
}
