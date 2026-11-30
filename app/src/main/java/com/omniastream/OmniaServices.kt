/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.omniastream.vault.VaultActivity
import com.omniastream.vault.PrefsPendingIds
import com.omniastream.vault.VaultModel
import com.omniastream.vault.VaultUploads
import org.jellyfin.mobile.R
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

    /** After signing in: a "Vault" item when the member long-presses the app icon. */
    fun publishVaultShortcut(context: Context) {
        val shortcut = ShortcutInfoCompat.Builder(context, "omnia_vault")
            .setShortLabel(context.getString(R.string.omnia_vault_title))
            .setIcon(IconCompat.createWithResource(context, R.mipmap.ic_launcher))
            .setIntent(Intent(context, VaultActivity::class.java).setAction(Intent.ACTION_VIEW))
            .build()
        ShortcutManagerCompat.pushDynamicShortcut(context, shortcut)
    }

    /** Signs this app out of Omnia: revokes the device token at Omnia (best effort), then forgets it here. */
    suspend fun signOut(context: Context) {
        // Stop any Vault upload first and remove unfinished files while this phone can still ask Omnia to.
        VaultUploads.cancelAndJoin()
        val pending = PrefsPendingIds(context.applicationContext)
        VaultUploads.cleanUpNow(pending, delete = api(context)::abandonVaultFile)
        try {
            api(context).signOut()
        } catch (e: java.io.IOException) {
            // Offline: the token still lapses after 90 days unused, and the member can revoke it on the website.
        }
        tokens(context).clear()
        VaultModel.clear()
        pending.clear() // Anything left is removed by Omnia after 48 hours (D-052).
        ShortcutManagerCompat.removeAllDynamicShortcuts(context)
    }

    private fun deviceName(): String {
        val model = Build.MODEL.orEmpty()
        val maker = Build.MANUFACTURER.orEmpty().replaceFirstChar { it.uppercase() }
        return (if (model.startsWith(maker, ignoreCase = true)) model else "$maker $model").trim().ifEmpty { "Android device" }
    }
}
