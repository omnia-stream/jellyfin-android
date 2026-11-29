/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream.ui

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import org.jellyfin.mobile.R

/** Omnia's colours, matching omniastream.com (monorepo CLAUDE.md "Visual theme"). */
@Suppress("MagicNumber")
object OmniaColors {
    val MaroonDeep = Color(0xFF4E0608)
    val Maroon = Color(0xFF720F12)
    val MaroonMid = Color(0xFF8A1416)
    val MaroonGlow = Color(0xFF9C1D1E)
    val Cream = Color(0xFFF6F0E2)
    val CreamSoft = Color(0xFFEDE4CF)
    val Gold = Color(0xFFC79A3D)
    val GoldSoft = Color(0xFFF1E6C8)
    val Ink = Color(0xFF241B15)
    val InkSoft = Color(0xFF5B5142)
    val Line = Color(0x40F6F0E2)
    val Error = Color(0xFFFFB4AB)

    /** The site's background glow: centre glow → maroon → deep maroon. */
    val background: Brush = Brush.radialGradient(0f to MaroonGlow, 0.45f to Maroon, 1f to MaroonDeep)
}

/**
 * The website's fonts, bundled (no font downloads from Google): Source Serif 4 for text, IBM Plex Mono for labels and
 * codes. Latin subset, converted from the website's own files (SIL Open Font Licence, assets/omnia-fonts/).
 */
object OmniaFonts {
    val Serif = FontFamily(
        Font(R.font.source_serif_4_regular, FontWeight.Normal),
        Font(R.font.source_serif_4_italic, FontWeight.Normal, FontStyle.Italic),
        Font(R.font.source_serif_4_semibold, FontWeight.SemiBold),
        Font(R.font.source_serif_4_semibold_italic, FontWeight.SemiBold, FontStyle.Italic),
    )
    val Mono = FontFamily(
        Font(R.font.ibm_plex_mono_regular, FontWeight.Normal),
        Font(R.font.ibm_plex_mono_medium, FontWeight.Medium),
        // Labels ask for semibold; medium is the heaviest weight bundled, so use it rather than a synthetic bold.
        Font(R.font.ibm_plex_mono_medium, FontWeight.SemiBold),
    )
}
