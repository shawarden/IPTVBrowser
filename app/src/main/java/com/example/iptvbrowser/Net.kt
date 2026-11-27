package com.example.iptvbrowser

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

object Net {
    const val UA = "IPTVBrowser/1.0 (Android TV)"

    /** Downloads [url] to [dest] (via a .part file), following redirects across http/https. */
    @Throws(IOException::class)
    fun download(url: String, dest: File, maxBytes: Long = Long.MAX_VALUE, onProgress: ((Long) -> Unit)? = null) {
        var current = url
        var conn: HttpURLConnection? = null
        try {
            for (hop in 0..8) {
                val c = URL(current).openConnection() as HttpURLConnection
                c.connectTimeout = 15_000
                c.readTimeout = 30_000
                c.instanceFollowRedirects = false
                c.setRequestProperty("User-Agent", UA)
                val code = c.responseCode
                if (code in 300..399) {
                    val loc = c.getHeaderField("Location")
                    c.disconnect()
                    if (loc == null) throw IOException("Redirect without Location")
                    current = URL(URL(current), loc).toString()
                    continue
                }
                if (code != 200) {
                    // Keep the server's own explanation: status text and a short plain-text body snippet.
                    val reason = c.responseMessage.orEmpty()
                    val body = try {
                        c.errorStream?.bufferedReader()?.use { it.readText() }
                            ?.replace(Regex("<[^>]*>"), " ")?.replace(Regex("\\s+"), " ")?.trim()?.take(160)
                    } catch (_: Exception) { null }
                    c.disconnect()
                    throw IOException(
                        "HTTP $code $reason".trim() + (if (!body.isNullOrBlank()) " - $body" else "") + " ($current)"
                    )
                }
                conn = c
                break
            }
            val c = conn ?: throw IOException("Too many redirects")
            // Refuse early, from the announced size, rather than after filling the disk.
            val announced = c.contentLengthLong
            if (announced > 0) {
                if (announced > maxBytes) {
                    throw IOException(
                        "File is ${announced / 1_048_576} MB, over the ${maxBytes / 1_048_576} MB download limit ($current)"
                    )
                }
                val free = dest.absoluteFile.parentFile?.usableSpace ?: Long.MAX_VALUE
                if (announced > free - 16L * 1024 * 1024) {
                    throw IOException(
                        "Not enough free storage: the file is ${announced / 1_048_576} MB, " +
                            "${free / 1_048_576} MB free ($current)"
                    )
                }
            }
            val tmp = File(dest.path + ".part")
            var total = 0L
            var nextReport = 256L * 1024
            c.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        total += n
                        if (total > maxBytes) {
                            throw IOException("File passed the ${maxBytes / 1_048_576} MB download limit, giving up ($current)")
                        }
                        if (total >= nextReport) {
                            onProgress?.invoke(total)
                            nextReport = total + 256L * 1024
                        }
                    }
                }
            }
            if (!tmp.renameTo(dest)) {
                dest.delete()
                if (!tmp.renameTo(dest)) throw IOException("Cannot save ${dest.name}")
            }
        } finally {
            conn?.disconnect()
        }
    }

    /** Opens a file, transparently un-gzipping it if it starts with the gzip magic bytes. */
    fun openMaybeGzip(f: File): InputStream {
        val b = BufferedInputStream(FileInputStream(f), 64 * 1024)
        b.mark(2)
        val b0 = b.read()
        val b1 = b.read()
        b.reset()
        return if (b0 == 0x1f && b1 == 0x8b) GZIPInputStream(b, 64 * 1024) else b
    }
}
