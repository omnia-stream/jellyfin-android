/*
 * Omnia additions (shared by the phone and TV apps; tools/android-shared-sync.mjs in the Omnia repo copies it).
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See the licence file at the root of this repository.
 */
package com.omniastream.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile

/**
 * A book made of fixed pages (PDF, comics), drawn one page at a time at the size of the screen, so a 500-page scan
 * never sits in memory at once (D-071, docs/research/book-reader-plan.md §2). Not thread-safe: render pages one at a time.
 */
interface PageSource : Closeable {
    val pageCount: Int

    /** The page as a picture at most [maxWidth] × [maxHeight] pixels, keeping its shape. */
    @Throws(IOException::class)
    fun render(index: Int, maxWidth: Int, maxHeight: Int): Bitmap

    companion object {
        @Throws(IOException::class)
        fun open(file: File, format: BookFormat): PageSource = when (format) {
            BookFormat.PDF -> PdfPages(file)
            BookFormat.CBZ -> ComicPages(file)
            else -> throw IOException("not a page format")
        }

        /** Scale that fits [w] × [h] inside the box, never above [cap] (no blurry blow-ups of small scans). */
        fun fitScale(w: Int, h: Int, maxWidth: Int, maxHeight: Int, cap: Float = 3f): Float =
            minOf(maxWidth.toFloat() / w, maxHeight.toFloat() / h, cap).coerceAtLeast(0.01f)
    }
}

/** PDF pages through Android's own renderer (part of the system since Android 5): no outside PDF library. */
class PdfPages(file: File) : PageSource {
    private val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = try {
        PdfRenderer(fd)
    } catch (e: Exception) {
        fd.close()
        // Damaged or password-protected PDFs end up here.
        throw IOException("can't read this PDF", e)
    }
    override val pageCount: Int get() = renderer.pageCount

    override fun render(index: Int, maxWidth: Int, maxHeight: Int): Bitmap {
        renderer.openPage(index).use { page ->
            val scale = PageSource.fitScale(page.width, page.height, maxWidth, maxHeight)
            val bitmap = Bitmap.createBitmap(
                (page.width * scale).toInt().coerceAtLeast(1),
                (page.height * scale).toInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            )
            bitmap.eraseColor(Color.WHITE) // PDFs assume white paper
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            return bitmap
        }
    }

    override fun close() {
        renderer.close()
        fd.close()
    }
}

/**
 * CBZ comics: a zip of page pictures, read in file-name order ("page 2" before "page 10"). Nothing is unpacked to disk.
 * Pictures are decoded at screen size, so an oversized or hostile image can't exhaust memory.
 */
class ComicPages(file: File) : PageSource {
    private val zip = try {
        ZipFile(file)
    } catch (e: Exception) {
        throw IOException("can't read this comic", e)
    }
    private val pages = zip.entries().asSequence()
        .filter { !it.isDirectory && isPicture(it.name) && !it.name.substringAfterLast('/').startsWith(".") && !it.name.startsWith("__MACOSX/") }
        .take(MAX_PAGES)
        .sortedWith { a, b -> naturalCompare(a.name, b.name) }
        .toList()

    init {
        if (pages.isEmpty()) {
            zip.close()
            throw IOException("no pages")
        }
    }

    override val pageCount: Int get() = pages.size

    override fun render(index: Int, maxWidth: Int, maxHeight: Int): Bitmap {
        val entry = pages[index]
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        zip.getInputStream(entry).use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("not a picture")
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxWidth || bounds.outHeight / (sample * 2) >= maxHeight) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return zip.getInputStream(entry).use { BitmapFactory.decodeStream(it, null, options) } ?: throw IOException("not a picture")
    }

    override fun close() = zip.close()

    companion object {
        const val MAX_PAGES = 5_000
        private val PICTURES = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")

        fun isPicture(name: String) = name.substringAfterLast('.', "").lowercase() in PICTURES

        /** "page2" < "page10": runs of digits compare as numbers. */
        fun naturalCompare(a: String, b: String): Int {
            var i = 0
            var j = 0
            while (i < a.length && j < b.length) {
                if (a[i].isDigit() && b[j].isDigit()) {
                    val si = i
                    val sj = j
                    while (i < a.length && a[i].isDigit()) i++
                    while (j < b.length && b[j].isDigit()) j++
                    val na = a.substring(si, i).trimStart('0')
                    val nb = b.substring(sj, j).trimStart('0')
                    if (na.length != nb.length) return na.length - nb.length
                    val c = na.compareTo(nb)
                    if (c != 0) return c
                } else {
                    val c = a[i].lowercaseChar().compareTo(b[j].lowercaseChar())
                    if (c != 0) return c
                    i++
                    j++
                }
            }
            return (a.length - i) - (b.length - j)
        }
    }
}
