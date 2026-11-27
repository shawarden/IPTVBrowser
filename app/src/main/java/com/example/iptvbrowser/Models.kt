package com.example.iptvbrowser

/** One playable stream from the playlist, after enrichment with country/language data. */
data class Channel(
    val id: Int,
    val name: String,
    val url: String,
    val tvgId: String,
    val logo: String,
    val category: String,
    /** Upper-case country code (iptv-org style, e.g. "UK", "US"); "" when unknown. */
    val country: String,
    /** Language display names (or raw codes when no name table is available); empty when unknown. */
    val languages: List<String>,
    val referrer: String?,
    val userAgent: String?,
    /** Key used to look up this channel's programmes in the EPG database. */
    val epgKey: String,
    val nsfw: Boolean = false,
    /** The playlist labels this stream as geo-blocked (iptv-org appends "[Geo-blocked]" to the name). */
    val geo: Boolean = false,
)

data class Programme(
    val start: Long,
    val stop: Long,
    val title: String,
    val desc: String,
)
