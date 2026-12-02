/*
 * Omnia additions.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See the licence file at the root of this repository.
 */
package com.omniastream.reader

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/** The reading place must be written exactly as Jellyfin's web readers write it (docs/research/book-reader-plan.md §4). */
class BookPositionTest : FunSpec({
    test("EPUB: fraction of the book x 10,000,000, like the web reader") {
        BookPosition.epubTicks(0.37) shouldBe 3_700_000L
        BookPosition.epubTicks(null) shouldBe 0L
        BookPosition.epubTicks(Double.NaN) shouldBe 0L
        BookPosition.epubTicks(1.4) shouldBe 10_000_000L
        BookPosition.epubTicks(-0.2) shouldBe 0L
    }

    test("EPUB: the server's number reopens at the same fraction, never past the end") {
        BookPosition.epubFraction(3_700_000L) shouldBe 0.37
        BookPosition.epubFraction(0L) shouldBe null
        BookPosition.epubFraction(null) shouldBe null
        BookPosition.epubFraction(10_000_000L) shouldBe 0.9999
        // A video-sized number (wrong item type) still lands inside the book.
        BookPosition.epubFraction(72_000_000_000L) shouldBe 0.9999
    }

    test("PDF and comics: page index x 10,000, kept inside the document") {
        BookPosition.pageTicks(11) shouldBe 110_000L
        BookPosition.pageIndex(110_000L, 40) shouldBe 11
        BookPosition.pageIndex(9_990_000L, 40) shouldBe 39
        BookPosition.pageIndex(null, 40) shouldBe 0
        BookPosition.pageIndex(50_000L, 0) shouldBe 0
    }

    test("formats: only what the native reader handles; everything else stays with the web reader") {
        BookFormat.from("EPUB") shouldBe BookFormat.EPUB
        BookFormat.from("pdf") shouldBe BookFormat.PDF
        BookFormat.from("cbz") shouldBe BookFormat.CBZ
        BookFormat.PDF.paged shouldBe true
        BookFormat.EPUB.paged shouldBe false
        BookFormat.from("cbr") shouldBe null
        BookFormat.from(null) shouldBe null
    }

    test("item ids: only plain Jellyfin ids reach the download address") {
        BookFiles.isPlainId("0123456789abcdef0123456789ABCDEF") shouldBe true
        BookFiles.isPlainId("01234567-89ab-cdef-0123-456789abcdef") shouldBe true
        BookFiles.isPlainId("../Users/x") shouldBe false
        BookFiles.isPlainId("0123456789abcdef0123456789abcdef/../../x") shouldBe false
        BookFiles.isPlainId("") shouldBe false
    }

    test("comics: pages in natural order, pictures only") {
        listOf("p10.jpg", "p2.jpg", "P1.png", "p02b.jpg").sortedWith { a, b -> ComicPages.naturalCompare(a, b) } shouldBe
            listOf("P1.png", "p2.jpg", "p02b.jpg", "p10.jpg")
        ComicPages.isPicture("Page 1.JPG") shouldBe true
        ComicPages.isPicture("ComicInfo.xml") shouldBe false
        ComicPages.isPicture("noextension") shouldBe false
    }

    test("pages fit the screen and small scans are not blown up more than 3x") {
        PageSource.fitScale(1000, 2000, 1080, 2400) shouldBe 1.08f
        PageSource.fitScale(100, 100, 1080, 2400) shouldBe 3f
    }

    test("finished at 99.5%") {
        BookPosition.isFinished(0.996) shouldBe true
        BookPosition.isFinished(0.9) shouldBe false
        BookPosition.isFinished(null) shouldBe false
    }
})
