/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream.auth

import android.net.Uri
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import timber.log.Timber

/**
 * Hands the Jellyfin sign-in from Omnia's sign-in screen to the server's web interface shown in the app, so the member
 * lands signed in. The web interface keeps its sign-in in localStorage ("jellyfin_credentials"); we write it there
 * before the page's own scripts run, on that server's origin only. Upstream's WebView client then reads it back and
 * stores it natively as usual.
 */
object WebLogin {
    @Volatile private var pending: OmniaSignIn.Result? = null

    fun set(result: OmniaSignIn.Result) {
        pending = result
    }

    /** Call before the WebView loads [hostname]. Does nothing unless a fresh Omnia sign-in is waiting for that server. */
    fun applyTo(webView: WebView, hostname: String) {
        val r = pending ?: return
        if (r.serverAddress.trimEnd('/') != hostname.trimEnd('/')) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            Timber.w("WebView can't run start scripts: the member signs in on the web page instead")
            pending = null
            return
        }
        val origin = Uri.parse(hostname).let { u -> "${u.scheme}://${u.host}" + if (u.port != -1) ":${u.port}" else "" }
        val credentials = buildJsonObject {
            put(
                "Servers",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("Id", r.serverId)
                            put("ManualAddress", hostname.trimEnd('/'))
                            put("manualAddressOnly", true)
                            put("LastConnectionMode", 2)
                            put("DateLastAccessed", System.currentTimeMillis())
                            put("UserId", r.userId.toString().replace("-", ""))
                            put("AccessToken", r.accessToken)
                        },
                    )
                },
            )
        }
        // The JSON is produced by the serializer (escaped), and embedded as a JS string literal via a second encoding.
        val literal = kotlinx.serialization.json.JsonPrimitive(credentials.toString()).toString()
        val script = "try { localStorage.setItem('jellyfin_credentials', $literal); } catch (e) {}"
        val handler = WebViewCompat.addDocumentStartJavaScript(webView, script, setOf(origin))
        pending = null
        // Run once: remove the script after the first page load has had it.
        webView.postDelayed({ handler.remove() }, SCRIPT_LIFETIME_MS)
    }

    private const val SCRIPT_LIFETIME_MS = 30_000L
}
