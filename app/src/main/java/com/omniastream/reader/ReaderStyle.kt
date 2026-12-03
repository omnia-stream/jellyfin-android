/*
 * Omnia additions (shared by the phone and TV apps; tools/android-shared-sync.mjs in the Omnia repo copies it).
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See the licence file at the root of this repository.
 */
package com.omniastream.reader

import android.content.Context
import org.readium.r2.navigator.epub.EpubPreferences
import org.readium.r2.navigator.preferences.Color
import org.readium.r2.navigator.preferences.FontFamily
import org.readium.r2.navigator.preferences.Theme

/** Reading themes (D-071). Maroon uses the website's colours: cream #F6F0E2 on #720F12 (contrast 10.3:1). */
enum class ReaderTheme { LIGHT, SEPIA, DARK, MAROON }

/** Typefaces offered. ORIGINAL keeps the publisher's own fonts and layout. */
enum class ReaderFont { ORIGINAL, SERIF, SANS, ACCESSIBLE }

/** The member's reading settings, kept on this device (they are about this screen, not the book). */
data class ReaderStyle(
    val theme: ReaderTheme = ReaderTheme.LIGHT,
    val font: ReaderFont = ReaderFont.ORIGINAL,
    /** 1.0 = the book's normal size. */
    val textSize: Double = 1.0,
    /** Scroll instead of turning pages. */
    val scroll: Boolean = false,
) {
    fun bigger() = copy(textSize = (textSize + STEP).coerceAtMost(MAX))
    fun smaller() = copy(textSize = (textSize - STEP).coerceAtLeast(MIN))

    fun toEpub(context: Context): EpubPreferences {
        val (theme, background, text) = when (theme) {
            ReaderTheme.LIGHT -> Triple(Theme.LIGHT, null, null)
            ReaderTheme.SEPIA -> Triple(Theme.SEPIA, null, null)
            ReaderTheme.DARK -> Triple(Theme.DARK, null, null)
            ReaderTheme.MAROON -> Triple(Theme.DARK, Color(MAROON_BG), Color(MAROON_TEXT))
        }
        val family = when (font) {
            ReaderFont.ORIGINAL -> null
            ReaderFont.SERIF -> FontFamily.SERIF
            ReaderFont.SANS -> FontFamily.SANS_SERIF
            ReaderFont.ACCESSIBLE -> FontFamily.ACCESSIBLE_DFA
        }
        return EpubPreferences(
            theme = theme,
            backgroundColor = background,
            textColor = text,
            fontFamily = family,
            fontSize = textSize,
            // Changing the font or size needs the book's own styles relaxed; "Original" keeps them.
            publisherStyles = font == ReaderFont.ORIGINAL && textSize == 1.0,
            scroll = scroll,
            // Omnia: wider side margins on a TV (1.25 = about 5% of a 1080p screen; measured: 1.0 = 80 px, 4.0 = 320 px).
            pageMargins = if (isTv(context)) 1.25 else 1.0,
        )
    }

    fun save(context: Context) {
        prefs(context).edit()
            .putString("theme", theme.name)
            .putString("font", font.name)
            .putFloat("size", textSize.toFloat())
            .putBoolean("scroll", scroll)
            .apply()
    }

    companion object {
        const val STEP = 0.1
        const val MIN = 0.6
        const val MAX = 3.0
        const val MAROON_BG = 0xFF720F12.toInt()
        const val MAROON_TEXT = 0xFFF6F0E2.toInt()

        private fun prefs(context: Context) = context.getSharedPreferences("omnia_reader", Context.MODE_PRIVATE)

        /** [defaults] lets the TV start with larger type. */
        /** TV: large type from the start (read from a sofa); everything else starts at the book's own size. */
        fun isTv(context: Context): Boolean =
            (context.getSystemService(Context.UI_MODE_SERVICE) as? android.app.UiModeManager)?.currentModeType ==
                android.content.res.Configuration.UI_MODE_TYPE_TELEVISION

        fun defaultsFor(context: Context): ReaderStyle = if (isTv(context)) ReaderStyle(textSize = 1.5) else ReaderStyle()

        fun load(context: Context, defaults: ReaderStyle = ReaderStyle()): ReaderStyle {
            val p = prefs(context)
            return ReaderStyle(
                theme = p.getString("theme", null)?.let { n -> ReaderTheme.entries.firstOrNull { it.name == n } } ?: defaults.theme,
                font = p.getString("font", null)?.let { n -> ReaderFont.entries.firstOrNull { it.name == n } } ?: defaults.font,
                textSize = if (p.contains("size")) p.getFloat("size", 1f).toDouble().coerceIn(MIN, MAX) else defaults.textSize,
                scroll = p.getBoolean("scroll", defaults.scroll),
            )
        }
    }
}
