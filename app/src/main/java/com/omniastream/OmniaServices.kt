/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream

import android.content.Context
import android.os.Build
import com.omniastream.api.OmniaApi
import com.omniastream.auth.OmniaSignIn
import com.omniastream.auth.TokenStore
import org.jellyfin.mobile.BuildConfig
import org.jellyfin.sdk.Jellyfin

/** One place that creates Omnia's pieces, once per app process. */
object OmniaServices {
    /** omniastream.com in release builds; the Stage A website in debug builds (see app/build.gradle.kts). */
    val baseUrl: String get() = BuildConfig.OMNIA_URL

    /** Host shown to people signing in a TV ("omniastream.com/link"). */
    val linkHost: String get() = baseUrl.substringAfter("://").trimEnd('/') + "/link"

    @Volatile private var tokens: TokenStore? = null
    @Volatile private var signIn: OmniaSignIn? = null

    fun tokens(context: Context): TokenStore =
        tokens ?: synchronized(this) { tokens ?: TokenStore(context.applicationContext).also { tokens = it } }

    fun api(context: Context): OmniaApi {
        val store = tokens(context)
        return OmniaApi(baseUrl) { store.token() }
    }

    fun signIn(context: Context, jellyfin: Jellyfin): OmniaSignIn =
        signIn ?: synchronized(this) {
            signIn ?: OmniaSignIn(jellyfin, tokens(context), api(context), deviceName()).also { signIn = it }
        }

    private fun deviceName(): String {
        val model = Build.MODEL.orEmpty()
        val maker = Build.MANUFACTURER.orEmpty().replaceFirstChar { it.uppercase() }
        return (if (model.startsWith(maker, ignoreCase = true)) model else "$maker $model").trim().ifEmpty { "Android device" }
    }
}
