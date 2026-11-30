package com.example.iptvbrowser

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale

/** Process-wide state: settings, the loaded channel index, the guide database, the play queue. */
object Repo {
    private const val DAY = 24L * 3600_000L
    private const val EPG_MAX_AGE = 6L * 3600_000L
    private const val RETRY_AFTER = 5L * 60_000L

    /** Serialises guide database writes (global import and per-country lookups). */
    private val guideMutex = Mutex()

    lateinit var app: Context
        private set
    lateinit var prefs: Prefs
        private set
    lateinit var epg: EpgDb
        private set

    @Volatile var index: ChannelIndex? = null
        private set
    @Volatile private var channels: List<Channel> = emptyList()
    @Volatile private var epgUrlsFromPlaylist: List<String> = emptyList()
    @Volatile private var countryNames: Map<String, String> = emptyMap()

    /** Channels the player zaps through (set by the browser when a channel is opened). */
    @Volatile var queue: List<Channel> = emptyList()
    @Volatile var queueIndex: Int = 0

    fun init(ctx: Context) {
        app = ctx.applicationContext
        prefs = Prefs(app)
        epg = EpgDb(app)
    }

    fun hasGuideSource(): Boolean = prefs.epgUrls().isNotEmpty() || epgUrlsFromPlaylist.isNotEmpty()

    fun countryName(code: String): String {
        if (code.isEmpty()) return "Unknown"
        countryNames[code]?.let { return it }
        val n = Locale("", if (code == "UK") "GB" else code).getDisplayCountry(Locale.getDefault())
        return if (n.isBlank() || n.equals(code, ignoreCase = true)) code else n
    }

    private fun langName(code: String, names: Map<String, String>): String {
        names[code.lowercase()]?.let { return it }
        return if (code.length <= 3 && code.all { it.isLetter() }) code.uppercase() else code
    }

    private fun stale(f: File, maxAge: Long) = !f.exists() || System.currentTimeMillis() - f.lastModified() > maxAge

    /** Returns null on success, or an error message. Downloads/refreshes the playlist and metadata. */
    suspend fun loadChannels(force: Boolean, status: (String) -> Unit): String? = withContext(Dispatchers.IO) {
        val url = prefs.playlistUrl
        val plFile = File(app.filesDir, "playlist.m3u")
        val needDownload = force || prefs.playlistSrc != url || stale(plFile, DAY)
        if (needDownload) {
            try {
                status("Downloading playlist…")
                Net.download(url, plFile) { status("Downloading playlist… ${it / 1024} KB") }
                prefs.playlistSrc = url
            } catch (e: IOException) {
                if (!plFile.exists() || prefs.playlistSrc != url) {
                    return@withContext "Could not download the playlist:\n$url\n\n${e.message}"
                }
            }
        }
        ensureActive()

        status("Reading playlist…")
        val parsed = try {
            plFile.bufferedReader(Charsets.UTF_8).use { M3uParser.parse(it) }
        } catch (e: IOException) {
            return@withContext "Could not read the playlist: ${e.message}"
        }
        if (parsed.channels.isEmpty()) return@withContext "The playlist contains no channels."
        ensureActive()

        var meta: Metadata? = null
        if (prefs.useMeta) {
            val dir = File(app.filesDir, "api").apply { mkdirs() }
            for (name in MetadataLoader.FILES) {
                val f = File(dir, name)
                if (force || stale(f, 7 * DAY)) {
                    try {
                        status("Downloading $name…")
                        Net.download(MetadataLoader.BASE + name, f) { status("Downloading $name… ${it / 1024} KB") }
                    } catch (_: IOException) { /* use cached copy if there is one */ }
                    ensureActive()
                }
            }
            status("Reading country and language data…")
            val wanted = HashSet<String>()
            for (c in parsed.channels) {
                val b = c.tvgId.substringBefore('@').lowercase()
                if (b.isNotEmpty()) wanted.add(b)
            }
            meta = MetadataLoader.load(dir, wanted)
        }
        ensureActive()

        status("Building channel index…")
        val hide = prefs.hideNsfw
        val hideGeo = prefs.hideGeo
        val langNames = meta?.languageNames ?: emptyMap()
        val list = ArrayList<Channel>(parsed.channels.size)
        for (c in parsed.channels) {
            var country = c.country
            var langs = c.languages
            var adult = c.nsfw
            if (meta != null && c.tvgId.isNotEmpty()) {
                val base = c.tvgId.substringBefore('@').lowercase()
                val feed = c.tvgId.substringAfter('@', "").lowercase()
                meta.channelCountry[base]?.let { country = it }
                val l = (if (feed.isNotEmpty()) meta.feedLangs["$base@$feed"] else null) ?: meta.channelLangs[base]
                if (l != null) langs = l
                if (base in meta.channelNsfw) adult = true
            }
            if (hide && adult) continue
            if (hideGeo && c.geo) continue
            val resolved = langs.map { langName(it, langNames) }.distinct()
            list.add(c.copy(country = country, languages = resolved, nsfw = adult))
        }
        if (list.isEmpty()) return@withContext "All channels in this playlist were filtered out."

        countryNames = meta?.countryNames ?: emptyMap()
        channels = list
        epgUrlsFromPlaylist = parsed.epgUrls
        index = ChannelIndex(list) { countryName(it) }
        null
    }

    /** Downloads and imports the programme guide if needed. Returns a short status line. */
    suspend fun updateEpg(force: Boolean, status: (String) -> Unit): String = withContext(Dispatchers.IO) {
        val urls = prefs.epgUrls().ifEmpty { epgUrlsFromPlaylist }
        if (urls.isEmpty()) {
            return@withContext if (autoGuideEnabled()) "Guide: found per channel on demand"
            else "No guide: set an XMLTV URL in Settings"
        }

        val src = urls.joinToString(" ")
        val before = epg.count()
        val fresh = !force && prefs.epgSrc == src && before > 0 &&
            System.currentTimeMillis() - prefs.epgTime < EPG_MAX_AGE
        if (fresh) return@withContext guideText(before)

        val files = ArrayList<File>()
        var firstError: String? = null
        try {
            urls.forEachIndexed { i, u ->
                val f = File(app.cacheDir, "epg$i.xml")
                try {
                    status("Downloading guide ${i + 1}/${urls.size}…")
                    Net.download(u, f, guideLimit()) { status("Downloading guide… ${it / 1_048_576} MB") }
                    files.add(f)
                } catch (e: IOException) {
                    if (firstError == null) firstError = e.message
                }
                ensureActive()
            }
            if (files.isEmpty()) {
                return@withContext "Guide download failed: $firstError" +
                    if (before > 0) " (showing older data)" else ""
            }

            val idIndex = HashMap<String, String>()
            val nameIndex = HashMap<String, String>()
            for (c in channels) {
                if (!c.epgKey.startsWith("n:")) idIndex[c.epgKey] = c.epgKey
                val n = TextUtil.normName(c.name)
                if (n.isNotEmpty()) nameIndex.putIfAbsent(n, c.epgKey)
            }
            status("Importing guide…")
            val n = guideMutex.withLock {
                val imported = EpgImporter.import(
                    epg, files, idIndex, nameIndex, System.currentTimeMillis(),
                    check = { ensureActive() },
                    progress = { status("Importing guide… ${String.format(Locale.getDefault(), "%,d", it)} programmes") },
                )
                // A full import replaces everything, including any per-country guides fetched earlier.
                epg.clearSrc()
                imported
            }
            prefs.epgSrc = src
            prefs.epgTime = System.currentTimeMillis()
            guideText(n)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(TAG, "guide import failed", e)
            "Guide import failed: ${e.javaClass.simpleName}: ${e.message}"
        } finally {
            files.forEach { it.delete() }
        }
    }

    // ------------------------------------------------------------------ per-country guide lookup

    /** [detail] holds the technical error output (exception chain, URL) shown in the guide panel. */
    class GuideResult(val ok: Boolean, val message: String, val detail: String = "")

    private const val TAG = "IptvBrowser"

    /** "SocketTimeoutException: timeout" plus any causes and the URL that was being fetched. */
    private fun describe(e: Throwable, url: String): String {
        val sb = StringBuilder()
        sb.append(e.javaClass.simpleName).append(": ").append(e.message ?: "(no message)")
        var cause = e.cause
        var depth = 0
        while (cause != null && depth < 3) {
            sb.append("\ncaused by ").append(cause.javaClass.simpleName).append(": ").append(cause.message ?: "")
            cause = cause.cause
            depth++
        }
        sb.append("\nURL: ").append(url)
        return sb.toString()
    }

    fun autoGuideEnabled(): Boolean = prefs.countryGuideUrl.trim().startsWith("http")

    /** The guide URL for this channel's country, or null if automatic lookup is off / country unknown. */
    fun guideUrlFor(c: Channel): String? = TextUtil.expandGuideTemplate(prefs.countryGuideUrl, c.country)

    fun canFindGuide(c: Channel): Boolean = guideUrlFor(c) != null

    /**
     * True if this channel's country guide was fetched before but has aged out, so selecting the
     * channel should refresh it. Reads the database: call off the main thread.
     */
    fun guideStale(c: Channel): Boolean {
        val url = guideUrlFor(c) ?: return false
        val info = epg.srcInfo(guideMarker(c, url)) ?: return false
        return System.currentTimeMillis() - info.first > (if (info.second < 0) RETRY_AFTER else lifetimeMs())
    }

    /** Largest country guide loaded in whole-country mode; bigger countries always go channel by channel. */
    private const val COUNTRY_SCOPE_MAX = 3000
    /** Guide download limit from Settings in bytes; 0 (or empty) there means unlimited. */
    private fun guideLimit(): Long = prefs.guideMaxMb.let { if (it <= 0) Long.MAX_VALUE else it * 1024L * 1024L }

    private fun dirSize(f: File?): Long {
        if (f == null || !f.exists()) return 0
        if (f.isFile) return f.length()
        var t = 0L
        f.listFiles()?.forEach { t += dirSize(it) }
        return t
    }

    private fun fmtBytes(b: Long): String = when {
        b >= 1L shl 30 -> String.format(Locale.getDefault(), "%.1f GB", b / 1073741824.0)
        b >= 1L shl 20 -> String.format(Locale.getDefault(), "%.0f MB", b / 1048576.0)
        else -> String.format(Locale.getDefault(), "%.0f KB", b / 1024.0)
    }

    /** Free storage and what this app is using, for the Settings dialog. Walks files: call off the main thread. */
    fun storageInfo(): String = try {
        val free = app.filesDir.usableSpace
        val cache = dirSize(app.cacheDir)
        val db = app.getDatabasePath("epg.db").parentFile
            ?.listFiles { f -> f.name.startsWith("epg.db") }?.sumOf { it.length() } ?: 0L
        val total = dirSize(File(app.applicationInfo.dataDir))
        "Free storage: ${fmtBytes(free)}\n" +
            "This app is using ${fmtBytes(total)} (guide database ${fmtBytes(db)}, cached downloads ${fmtBytes(cache)})"
    } catch (e: Exception) {
        "Storage information isn't available"
    }

    /** How long a downloaded guide file (and a lookup made from it) is good for. */
    private fun lifetimeMs(): Long = prefs.guideCacheHours.coerceAtLeast(1) * 3_600_000L

    private fun cacheCapBytes(): Long = prefs.guideCacheMaxMb.let { if (it <= 0) Long.MAX_VALUE else it * 1024L * 1024L }

    private fun guideFiles(): List<File> =
        app.cacheDir.listFiles { f -> f.isFile && f.name.startsWith("guide_") && !f.name.endsWith(".part") }?.toList().orEmpty()

    /**
     * Keeps the guide-file cache within its settings: files older than the lifetime go first, then the
     * oldest remaining files until the total fits the size limit. [keep] (the file in use) is spared
     * unless it alone is over the limit.
     */
    private fun pruneGuideCache(keep: File?, now: Long) {
        val life = lifetimeMs()
        guideFiles().forEach { if (it != keep && now - it.lastModified() > life) it.delete() }
        val cap = cacheCapBytes()
        if (cap == Long.MAX_VALUE) return
        val files = guideFiles().sortedBy { it.lastModified() } // oldest first
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= cap) break
            if (f == keep) continue
            total -= f.length()
            f.delete()
        }
        if (keep != null && keep.isFile && keep.length() > cap) keep.delete() // too big to keep on its own
    }

    /** Deletes every cached guide file (Settings). */
    fun clearGuideCache() {
        guideFiles().forEach { it.delete() }
    }

    private fun ago(ms: Long): String {
        val m = ms / 60_000
        return if (m < 60) "${m.coerceAtLeast(0)} min" else "${m / 60} h ${m % 60} min"
    }

    /** True if lookups import every channel of the country at once (setting off and a modest-sized country). */
    private fun wholeCountry(c: Channel): Boolean =
        !prefs.guideSelectedOnly && channels.count { it.country == c.country } <= COUNTRY_SCOPE_MAX

    /** Key under which the database records that this lookup was done, and when. */
    private fun guideMarker(c: Channel, url: String): String =
        if (wholeCountry(c)) url else "$url#${c.epgKey}"

    /**
     * Finds the guide for [c] from its country's guide file and (re)imports it if it is missing or
     * stale. The file is streamed. By default only this channel's programmes are kept, so even a
     * country with tens of thousands of channels stays small; with "selected channel only" off, every
     * playlist channel of a modestly-sized country is kept, so one download covers them all.
     * The downloaded file is cached for a few hours so moving between channels doesn't re-download it.
     */
    suspend fun findGuide(c: Channel, force: Boolean = false, status: (String) -> Unit): GuideResult = withContext(Dispatchers.IO) {
        val url = guideUrlFor(c) ?: return@withContext GuideResult(false, "No guide source for this channel")
        val country = countryName(c.country)
        val whole = wholeCountry(c)
        val marker = if (whole) url else "$url#${c.epgKey}"
        guideMutex.withLock {
            val now = System.currentTimeMillis()
            val info = epg.srcInfo(marker)
            val fresh = !force && info != null && now - info.first <= (if (info.second < 0) RETRY_AFTER else lifetimeMs())
            if (fresh) {
                return@withLock when {
                    epg.hasData(c.epgKey, now) -> GuideResult(true, "")
                    info!!.second < 0 -> GuideResult(false, "Couldn't fetch the $country guide just now; it will retry shortly")
                    else -> notInGuide(c, country)
                }
            }

            val file = File(app.cacheDir, "guide_" + (url.hashCode().toLong() and 0xffffffffL) + ".xml")
            try {
                // A saved file is reused until it passes its lifetime (Settings). A retry (OK) re-reads it rather than
                // downloading again; a file that fails to parse is deleted, so the next try fetches a fresh one.
                if (file.isFile && now - file.lastModified() > lifetimeMs()) file.delete()
                pruneGuideCache(file, now)
                if (file.isFile && file.length() > 0) {
                    status("Reading the saved $country guide (downloaded ${ago(now - file.lastModified())} ago)…")
                } else {
                    status("Downloading the $country guide…")
                    try {
                        Net.download(url, file, guideLimit()) { status("Downloading the $country guide… ${it / 1_048_576} MB") }
                    } catch (e: IOException) {
                        file.delete()
                        File(file.path + ".part").delete()
                        Log.w(TAG, "guide download failed: $url", e)
                        epg.markSrc(marker, System.currentTimeMillis(), -1)
                        return@withLock GuideResult(false, "Couldn't download the $country guide.", describe(e, url))
                    }
                }
                ensureActive()

                status("Importing the $country guide…")
                val idIndex = HashMap<String, String>()
                val nameIndex = HashMap<String, String>()
                val keys = HashSet<String>()
                if (whole) {
                    for (ch in channels) {
                        if (ch.country != c.country) continue
                        keys.add(ch.epgKey)
                        if (!ch.epgKey.startsWith("n:")) idIndex[ch.epgKey] = ch.epgKey
                        val n = TextUtil.normName(ch.name)
                        if (n.isNotEmpty()) nameIndex.putIfAbsent(n, ch.epgKey)
                    }
                } else {
                    // Selected channel only: tiny lookup tables however big the country is.
                    keys.add(c.epgKey)
                    if (!c.epgKey.startsWith("n:")) idIndex[c.epgKey] = c.epgKey
                    val n = TextUtil.normName(c.name)
                    if (n.isNotEmpty()) nameIndex[n] = c.epgKey
                }
                val n = EpgImporter.import(
                    epg, listOf(file), idIndex, nameIndex, now,
                    check = { ensureActive() },
                    progress = { status("Importing the $country guide… ${String.format(Locale.getDefault(), "%,d", it)} programmes") },
                    replaceKeys = keys,
                )
                epg.markSrc(marker, System.currentTimeMillis(), n)
                when {
                    epg.hasData(c.epgKey, now) -> GuideResult(true, "")
                    else -> notInGuide(c, country)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) { // includes OutOfMemoryError: report it in the panel instead of crashing
                Log.w(TAG, "guide import failed: $url", e)
                epg.markSrc(marker, System.currentTimeMillis(), -1)
                file.delete()
                GuideResult(false, "Couldn't read the $country guide.", describe(e, url))
            } finally {
                pruneGuideCache(file, System.currentTimeMillis())
                File(file.path + ".part").delete()
            }
        }
    }

    private fun notInGuide(c: Channel, country: String) = GuideResult(
        false,
        "This channel isn't in the $country guide.\nLooked for: id \"${c.epgKey.removePrefix("n:")}\" and name \"${c.name}\"."
    )

    private fun guideText(n: Int): String =
        if (n == 0) "Guide has no data for these channels (check the EPG URL)"
        else "Guide: ${String.format(Locale.getDefault(), "%,d", n)} programmes"
}
