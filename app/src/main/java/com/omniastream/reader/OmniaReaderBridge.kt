/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream.reader

import android.content.Context
import android.content.Intent
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONException
import org.json.JSONObject

/**
 * The web app's side door into Omnia's reader (D-071): `OmniaBookPlugin.js` asks [canOpen] for each book and calls
 * [open] instead of starting the web reader. When the reader closes, [flush] hands the final place back to the web app
 * so its own "stopped" report carries the same number.
 */
class OmniaReaderBridge(private val context: Context) {
    @JavascriptInterface
    fun canOpen(extension: String?): Boolean = BookFormat.from(extension) != null

    @JavascriptInterface
    fun open(json: String) {
        val request = try {
            JSONObject(json)
        } catch (e: JSONException) {
            return
        }
        val itemId = request.optString("itemId")
        val format = BookFormat.from(request.optString("extension")) ?: return
        if (!BookFiles.isPlainId(itemId)) return
        context.startActivity(
            Intent(context, if (format.paged) PageReaderActivity::class.java else ReaderActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK.takeIf { context !is android.app.Activity } ?: 0)
                .putExtra(ReaderActivity.EXTRA_ITEM_ID, itemId)
                .putExtra(ReaderActivity.EXTRA_NAME, request.optString("name").take(500))
                .putExtra(ReaderActivity.EXTRA_FORMAT, format.name)
                .putExtra(ReaderActivity.EXTRA_START_TICKS, request.optLong("startPositionTicks").coerceAtLeast(0)),
        )
    }

    companion object {
        @Volatile private var pendingClose: Long? = null

        init {
            ReaderClosed.listener = { ticks -> closed(ticks) }
        }

        /** Called by the reader as it closes. */
        fun closed(ticks: Long) {
            pendingClose = ticks
        }

        /** Called when the web app is back on screen. */
        fun flush(webView: WebView) {
            val ticks = pendingClose ?: return
            pendingClose = null
            webView.evaluateJavascript("window.OmniaBookPlayer && window.OmniaBookPlayer.notifyClosed($ticks);", null)
        }
    }
}
