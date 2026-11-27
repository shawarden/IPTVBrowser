package com.example.iptvbrowser

import java.io.BufferedReader

class ParsedPlaylist(
    val channels: List<Channel>,
    /** Guide URLs announced in the #EXTM3U header (url-tvg / x-tvg-url). */
    val epgUrls: List<String>,
)

/** Streaming M3U/M3U8 playlist parser. Pure Kotlin, no Android dependencies. */
object M3uParser {
    private val attrRe = Regex("""([A-Za-z0-9_.:-]+)="([^"]*)"""")

    private fun attrs(s: String): Map<String, String> {
        val m = HashMap<String, String>()
        for (r in attrRe.findAll(s)) m[r.groupValues[1].lowercase()] = r.groupValues[2]
        return m
    }

    /** Splits `#EXTINF:-1 a="b",Name` at the first comma that is outside quotes. */
    private fun splitExtinf(line: String): Pair<String, String> {
        var inQuotes = false
        for (i in line.indices) {
            val ch = line[i]
            if (ch == '"') inQuotes = !inQuotes
            else if (ch == ',' && !inQuotes) return line.substring(0, i) to line.substring(i + 1).trim()
        }
        return line to ""
    }

    private val geoRe = Regex("geo[\\s_-]?(blocked|locked|restricted)", RegexOption.IGNORE_CASE)

    /** True for names labelled like "Channel [Geo-blocked]" / "(Geo-locked)". */
    fun isGeoBlocked(name: String): Boolean = geoRe.containsMatchIn(name)

    fun epgKeyFor(tvgId: String, name: String): String {
        val base = tvgId.substringBefore('@').trim().lowercase()
        return if (base.isNotEmpty()) base else "n:" + TextUtil.normName(name)
    }

    fun parse(reader: BufferedReader): ParsedPlaylist {
        val out = ArrayList<Channel>(8192)
        var epgUrls: List<String> = emptyList()

        var pending: Map<String, String>? = null
        var pendingName = ""
        var referrer: String? = null
        var userAgent: String? = null
        var group: String? = null
        var nextId = 0
        var first = true

        while (true) {
            var raw = reader.readLine() ?: break
            if (first) {
                raw = raw.removePrefix("﻿")
                first = false
            }
            val line = raw.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXTM3U") -> {
                    val a = attrs(line)
                    val u = a["url-tvg"] ?: a["x-tvg-url"] ?: a["tvg-url"]
                    if (!u.isNullOrBlank()) {
                        epgUrls = u.split(',', ' ').map { it.trim() }.filter { it.startsWith("http") }
                    }
                }
                line.startsWith("#EXTINF") -> {
                    val (head, name) = splitExtinf(line)
                    pending = attrs(head)
                    pendingName = name
                }
                line.startsWith("#EXTVLCOPT:") -> {
                    val kv = line.substring("#EXTVLCOPT:".length)
                    val key = kv.substringBefore('=').trim().lowercase()
                    val value = kv.substringAfter('=', "").trim()
                    when (key) {
                        "http-referrer", "http-referer" -> referrer = value.ifEmpty { null }
                        "http-user-agent" -> userAgent = value.ifEmpty { null }
                    }
                }
                line.startsWith("#EXTGRP:") -> group = line.substring("#EXTGRP:".length).trim()
                line.startsWith("#") -> Unit
                else -> {
                    val a = pending ?: emptyMap()
                    val tvgId = a["tvg-id"].orEmpty().trim()
                    var name = pendingName.ifBlank { a["tvg-name"].orEmpty() }.trim()
                    if (name.isEmpty()) name = line.substringAfterLast('/').substringBefore('?').ifEmpty { line }
                    val category = (a["group-title"] ?: group).orEmpty().trim()
                    val country = TextUtil.countryFromId(tvgId)
                        .ifEmpty { TextUtil.countryFromText(a["tvg-country"]) }
                    val langs = a["tvg-language"].orEmpty()
                        .split(';', ',').map { it.trim() }.filter { it.isNotEmpty() }
                    out.add(
                        Channel(
                            id = nextId++,
                            name = name,
                            url = line,
                            tvgId = tvgId,
                            logo = a["tvg-logo"].orEmpty().trim(),
                            category = category,
                            country = country,
                            languages = langs,
                            referrer = referrer,
                            userAgent = userAgent,
                            epgKey = epgKeyFor(tvgId, name),
                            nsfw = category.contains("xxx", ignoreCase = true),
                            geo = isGeoBlocked(name),
                        )
                    )
                    pending = null
                    pendingName = ""
                    referrer = null
                    userAgent = null
                    group = null
                }
            }
        }
        return ParsedPlaylist(out, epgUrls)
    }
}
