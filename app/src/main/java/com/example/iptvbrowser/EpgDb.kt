package com.example.iptvbrowser

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Small SQLite store for programme guide data, keyed by [Channel.epgKey]. */
class EpgDb(ctx: Context) : SQLiteOpenHelper(ctx, "epg.db", null, 2) {

    init {
        // WAL lets the UI read while an import is writing.
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE prog(ch TEXT NOT NULL, start INTEGER NOT NULL, stop INTEGER NOT NULL, " +
                "title TEXT NOT NULL, descr TEXT NOT NULL)"
        )
        db.execSQL("CREATE INDEX prog_ch ON prog(ch, start)")
        createSrc(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createSrc(db)
    }

    /** Records which per-country guide URLs were fetched, and when (n = programmes kept, -1 = failed). */
    private fun createSrc(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS guide_src(url TEXT PRIMARY KEY, fetched INTEGER NOT NULL, n INTEGER NOT NULL)")
    }

    fun count(): Int = try {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM prog", null).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        }
    } catch (_: Exception) { 0 }

    /** True if there is a current or future programme for this channel. */
    fun hasData(key: String, now: Long): Boolean = try {
        readableDatabase.rawQuery(
            "SELECT 1 FROM prog WHERE ch = ? AND stop > ? LIMIT 1", arrayOf(key, now.toString())
        ).use { it.moveToFirst() }
    } catch (_: Exception) { false }

    /** (fetch time, programme count or -1 if it failed) for a per-country guide URL; null if never tried. */
    fun srcInfo(url: String): Pair<Long, Int>? = try {
        readableDatabase.rawQuery("SELECT fetched, n FROM guide_src WHERE url = ?", arrayOf(url)).use {
            if (it.moveToFirst()) Pair(it.getLong(0), it.getInt(1)) else null
        }
    } catch (_: Exception) { null }

    fun markSrc(url: String, fetched: Long, n: Int) {
        try {
            writableDatabase.execSQL(
                "INSERT OR REPLACE INTO guide_src(url, fetched, n) VALUES (?,?,?)",
                arrayOf<Any>(url, fetched, n)
            )
        } catch (_: Exception) { }
    }

    /** Forgets failed lookups (n < 0) so they are retried straight away, e.g. after a limit was raised. */
    fun clearFailedSrc() {
        try { writableDatabase.execSQL("DELETE FROM guide_src WHERE n < 0") } catch (_: Exception) { }
    }

    fun clearSrc() {
        try { writableDatabase.execSQL("DELETE FROM guide_src") } catch (_: Exception) { }
    }

    /** epgKey -> title of the programme airing at [now]. */
    fun nowMap(now: Long): HashMap<String, String> {
        val m = HashMap<String, String>()
        try {
            val t = now.toString()
            readableDatabase.rawQuery("SELECT ch, title FROM prog WHERE start <= ? AND stop > ?", arrayOf(t, t))
                .use { c ->
                    while (c.moveToNext()) m[c.getString(0)] = c.getString(1)
                }
        } catch (_: Exception) { }
        return m
    }

    /** Programmes that end after [from] and start before [to], in time order. */
    fun forChannel(key: String, from: Long, to: Long): List<Programme> {
        val out = ArrayList<Programme>()
        try {
            readableDatabase.rawQuery(
                "SELECT start, stop, title, descr FROM prog WHERE ch = ? AND stop > ? AND start < ? ORDER BY start",
                arrayOf(key, from.toString(), to.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(Programme(c.getLong(0), c.getLong(1), c.getString(2), c.getString(3)))
                }
            }
        } catch (_: Exception) { }
        return TextUtil.dedupeProgrammes(out)
    }
}
