/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream.ui

import android.content.Context
import android.text.method.LinkMovementMethod
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.text.HtmlCompat
import org.jellyfin.mobile.BuildConfig
import org.jellyfin.mobile.R

/**
 * "About Omnia" (D-048): version, the Jellyfin credit, and where to get this app's source code, as GPL-2.0 requires
 * (licence section 3: the source must be available to everyone who gets the app).
 */
object OmniaAbout {
    /**
     * The public fork (D-014). The repository is still to be created by Trevor (android-app-plan.md §7, step 1): it
     * must exist before any build is given to anyone outside Omnia.
     */
    const val SOURCE_URL = "https://github.com/omnia-stream/jellyfin-android"
    private const val LICENCE_URL = "https://www.gnu.org/licenses/old-licenses/gpl-2.0.html"

    fun show(context: Context) {
        val html = context.getString(R.string.omnia_about_body, BuildConfig.VERSION_NAME, SOURCE_URL, LICENCE_URL)
        val text = TextView(context).apply {
            setText(HtmlCompat.fromHtml(html, HtmlCompat.FROM_HTML_MODE_LEGACY))
            movementMethod = LinkMovementMethod.getInstance()
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, 0)
            textSize = 15f
            setLineSpacing(0f, 1.2f)
        }
        AlertDialog.Builder(context)
            .setTitle(R.string.omnia_about_title)
            .setView(text)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }
}
