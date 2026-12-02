/*
 * Omnia additions (shared by the phone and TV apps; tools/android-shared-sync.mjs in the Omnia repo copies it).
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See the licence file at the root of this repository.
 */
package com.omniastream.reader

import kotlin.math.roundToLong

/** The book formats Omnia's own reader opens. Anything else falls back to the server's web reader. */
enum class BookFormat(val extension: String) {
    EPUB("epub"),
    PDF("pdf"),
    CBZ("cbz"),
    ;

    /** Fixed pages (PDF, comics) rather than text that reflows. */
    val paged: Boolean get() = this != EPUB

    companion object {
        fun from(extension: String?): BookFormat? = entries.firstOrNull { it.extension == extension?.lowercase() }
    }
}

/**
 * The reading place in the number Jellyfin keeps per member and item (PlaybackPositionTicks), written exactly as
 * Jellyfin's own web readers write it, so the web, phone and TV resume each other (D-071,
 * docs/research/book-reader-plan.md §4):
 * - EPUB: fraction of the whole book × 10,000,000 (jellyfin-web bookPlayer).
 * - PDF and comics: page index from 0 × 10,000 (jellyfin-web pdfPlayer, comicsPlayer).
 */
object BookPosition {
    const val EPUB_SCALE = 10_000_000L
    const val PAGE_SCALE = 10_000L

    /** Ticks for a fraction (0 to 1) of an EPUB. Out-of-range or missing values count as the start. */
    fun epubTicks(totalProgression: Double?): Long {
        val p = totalProgression?.takeIf { it.isFinite() } ?: return 0
        return (p.coerceIn(0.0, 1.0) * EPUB_SCALE).roundToLong()
    }

    /** Fraction of an EPUB to open at, from the server's ticks. Null means "from the start". */
    fun epubFraction(ticks: Long?): Double? {
        if (ticks == null || ticks <= 0) return null
        // Below 1.0: a saved place at the very end reopens the last page rather than past it.
        return (ticks.toDouble() / EPUB_SCALE).coerceAtMost(0.9999)
    }

    fun pageTicks(pageIndex: Int): Long = pageIndex.coerceAtLeast(0) * PAGE_SCALE

    /** Page index (from 0) to open at, kept inside the document. */
    fun pageIndex(ticks: Long?, pageCount: Int): Int {
        if (ticks == null || ticks <= 0 || pageCount <= 0) return 0
        return (ticks / PAGE_SCALE).coerceAtMost((pageCount - 1).toLong()).toInt()
    }

    /** Close enough to the end to count the book as read. */
    fun isFinished(totalProgression: Double?): Boolean = (totalProgression ?: 0.0) >= 0.995
}
