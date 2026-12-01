/*
 * Omnia additions (shared by the phone and TV apps; tools/android-shared-sync.mjs in the Omnia repo copies it).
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See the licence file at the root of this repository.
 */
package com.omniastream.reader

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Fetches a book from the member's own server into the app's private cache (D-071). Books come only from that server:
 * the address is the server the app is signed in to, and the item id must be a plain id, so nothing can point the
 * reader at another host or another path. Only the book being read is kept; opening another one removes it.
 */
class BookFiles(private val cacheRoot: File) {
    private val dir get() = File(cacheRoot, "omnia-books")

    /** The cached copy, if this book was fetched before and is complete. */
    fun cached(itemId: String, format: BookFormat): File? =
        file(itemId, format).takeIf { it.isFile && it.length() > 0 }

    /**
     * Downloads `/Items/{id}/Download` with the app's sign-in token (sent as a header, never in the address, so it stays
     * out of server logs). [onProgress] gets bytes so far and the total (or -1 when the server doesn't say).
     */
    @Throws(IOException::class)
    fun fetch(serverUrl: String, token: String, itemId: String, format: BookFormat, onProgress: (Long, Long) -> Unit = { _, _ -> }): File {
        require(isPlainId(itemId)) { "not an item id" }
        val base = serverUrl.trimEnd('/')
        require(base.startsWith("https://") || base.startsWith("http://")) { "not a server address" }
        cached(itemId, format)?.let { return it }
        dir.mkdirs()
        // Keep only this book.
        dir.listFiles()?.forEach { if (it.name != file(itemId, format).name) it.delete() }
        val target = file(itemId, format)
        val partial = File(dir, target.name + ".part")
        val connection = URL("$base/Items/$itemId/Download").openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("Authorization", "MediaBrowser Token=\"$token\"")
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("server answered $code")
            val total = connection.contentLengthLong
            if (total > MAX_BYTES) throw IOException("too large")
            var done = 0L
            connection.inputStream.use { input ->
                partial.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        done += n
                        if (done > MAX_BYTES) throw IOException("too large")
                        out.write(buf, 0, n)
                        onProgress(done, total)
                    }
                }
            }
            if (done == 0L || (total >= 0 && done != total)) throw IOException("incomplete")
            if (!partial.renameTo(target)) throw IOException("couldn't save")
            return target
        } finally {
            connection.disconnect()
            partial.delete()
        }
    }

    /** Removes every cached book (sign-out). */
    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }

    private fun file(itemId: String, format: BookFormat) = File(dir, "${itemId.replace("-", "").lowercase()}.${format.extension}")

    companion object {
        /** 2 GiB: larger than any ordinary book or comic; stops a wrong file from filling the phone. */
        const val MAX_BYTES = 2L * 1024 * 1024 * 1024

        private val ID = Regex("^[0-9a-fA-F]{32}$|^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

        fun isPlainId(id: String) = ID.matches(id)
    }
}
