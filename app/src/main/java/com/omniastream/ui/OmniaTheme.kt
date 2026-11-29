/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream.ui

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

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
