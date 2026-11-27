package com.example.iptvbrowser

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.File

/**
 * Streams one or more XMLTV files (plain or gzipped) into [EpgDb], keeping only programmes for
 * channels that are in the playlist and that fall inside a rolling time window.
 */
object EpgImporter {
    private const val HOUR = 3_600_000L
    private const val PAST_WINDOW = 3 * HOUR
    private const val FUTURE_WINDOW = 72 * HOUR

    /**
     * @param idIndex lower-case XMLTV channel id -> epgKey
     * @param nameIndex normalised channel name -> epgKey (fallback when ids don't match)
     * @param replaceKeys null = replace the whole database; otherwise only these channels' programmes
     * @param check called regularly; throw from it to abort (the transaction is rolled back)
     * @return number of programmes stored
     */
    fun import(
        db: EpgDb,
        files: List<File>,
        idIndex: Map<String, String>,
        nameIndex: Map<String, String>,
        now: Long,
        check: () -> Unit,
        progress: (Int) -> Unit,
        replaceKeys: Set<String>? = null,
    ): Int {
        val sql = db.writableDatabase
        var total = 0
        sql.beginTransaction()
        try {
            if (replaceKeys == null) {
                sql.execSQL("DELETE FROM prog")
            } else {
                // Merge mode: only replace the programmes of the channels this guide is for.
                val del = sql.compileStatement("DELETE FROM prog WHERE ch = ?")
                for (k in replaceKeys) {
                    del.clearBindings()
                    del.bindString(1, k)
                    del.execute()
                }
            }
            val ins = sql.compileStatement("INSERT INTO prog(ch, start, stop, title, descr) VALUES (?,?,?,?,?)")
            for (f in files) {
                Net.openMaybeGzip(f).use { stream ->
                    val p = Xml.newPullParser()
                    p.setInput(stream, null)
                    val xmlToKey = HashMap<String, String>()
                    var seen = 0
                    var ev = p.eventType
                    while (ev != XmlPullParser.END_DOCUMENT) {
                        if (ev == XmlPullParser.START_TAG) {
                            when (p.name) {
                                "channel" -> readChannel(p, idIndex, nameIndex, xmlToKey)
                                "programme" -> {
                                    if (++seen % 1000 == 0) check()
                                    if (readProgramme(p, ins, idIndex, xmlToKey, now)) {
                                        total++
                                        if (total % 5000 == 0) progress(total)
                                    }
                                }
                            }
                        }
                        ev = p.next()
                    }
                }
            }
            sql.setTransactionSuccessful()
        } finally {
            sql.endTransaction()
        }
        return total
    }

    private fun readChannel(
        p: XmlPullParser,
        idIndex: Map<String, String>,
        nameIndex: Map<String, String>,
        xmlToKey: HashMap<String, String>,
    ) {
        val id = p.getAttributeValue(null, "id")?.trim()?.lowercase().orEmpty()
        val names = ArrayList<String>()
        var depth = 1
        while (depth > 0) {
            when (p.next()) {
                XmlPullParser.START_TAG -> {
                    if (p.name == "display-name") names.add(p.nextText()) else depth++
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> return
                else -> {}
            }
        }
        if (id.isEmpty()) return
        var key: String? = idIndex[id] ?: idIndex[id.substringBefore('@')]
        if (key == null) {
            for (n in names) {
                val k = nameIndex[TextUtil.normName(n)]
                if (k != null) { key = k; break }
            }
        }
        if (key != null) xmlToKey[id] = key
    }

    private fun skipElement(p: XmlPullParser) {
        var depth = 1
        while (depth > 0) {
            when (p.next()) {
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> return
                else -> {}
            }
        }
    }

    /** Consumes the whole <programme> element. Returns true if a row was inserted. */
    private fun readProgramme(
        p: XmlPullParser,
        ins: android.database.sqlite.SQLiteStatement,
        idIndex: Map<String, String>,
        xmlToKey: Map<String, String>,
        now: Long,
    ): Boolean {
        val chId = p.getAttributeValue(null, "channel")?.trim()?.lowercase().orEmpty()
        val start = TextUtil.parseXmltvTime(p.getAttributeValue(null, "start").orEmpty())
        var stop = TextUtil.parseXmltvTime(p.getAttributeValue(null, "stop").orEmpty())
        if (stop <= 0 && start > 0) stop = start + 30 * 60_000L
        val key = xmlToKey[chId] ?: idIndex[chId] ?: idIndex[chId.substringBefore('@')]
        val keep = key != null && start > 0 && stop > start &&
            stop > now - PAST_WINDOW && start < now + FUTURE_WINDOW
        if (!keep) {
            skipElement(p)
            return false
        }
        var title: String? = null
        var desc: String? = null
        var depth = 1
        while (depth > 0) {
            when (p.next()) {
                XmlPullParser.START_TAG -> {
                    when (p.name) {
                        "title" -> { val t = p.nextText(); if (title == null) title = t }
                        "desc" -> { val t = p.nextText(); if (desc == null) desc = t }
                        else -> depth++
                    }
                }
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> depth = 0
                else -> {}
            }
        }
        ins.clearBindings()
        ins.bindString(1, key!!)
        ins.bindLong(2, start)
        ins.bindLong(3, stop)
        ins.bindString(4, title?.trim().orEmpty().ifEmpty { "(no title)" })
        ins.bindString(5, desc?.trim().orEmpty().take(800))
        ins.executeInsert()
        return true
    }
}
