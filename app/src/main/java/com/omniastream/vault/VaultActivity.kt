/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream.vault

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.omniastream.OmniaServices
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.mobile.R
import java.io.File
import java.io.IOException

/**
 * Omnia Vault on the phone (D-003, D-048, D-050): unlock with the passphrase or recovery code, list, open and save
 * files, and add files (sealed on the phone before they leave it). The screen is kept out of screenshots and the recent-apps
 * preview, and the Vault locks itself 5 minutes after the app leaves the screen.
 */
class VaultActivity : ComponentActivity() {
    private lateinit var model: VaultModel
    private var pendingSave: File? = null
    private var leftAt = 0L

    private val saveLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val file = pendingSave ?: return@registerForActivityResult
        pendingSave = null
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } } != null
                } catch (e: IOException) {
                    false
                }
            }
            Toast.makeText(this@VaultActivity, if (ok) R.string.omnia_vault_saved else R.string.omnia_vault_save_failed, Toast.LENGTH_SHORT).show()
        }
    }

    // The system file picker: the member chooses files, and the app gets read access to just those (no storage permission).
    private val addLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        lifecycleScope.launch {
            val sources = withContext(Dispatchers.IO) { uris.mapNotNull(::uploadSource) }
            if (sources.size < uris.size) Toast.makeText(this@VaultActivity, R.string.omnia_vault_upload_unreadable, Toast.LENGTH_LONG).show()
            model.upload(sources)
        }
    }

    /** Name, type and exact size of a picked file. The size is counted by reading the file if the picker doesn't say. */
    private fun uploadSource(uri: Uri): VaultSession.UploadSource? = try {
        var name: String? = null
        var size = -1L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sz = c.getColumnIndex(OpenableColumns.SIZE)
                if (n >= 0 && !c.isNull(n)) name = c.getString(n)
                if (sz >= 0 && !c.isNull(sz)) size = c.getLong(sz)
            }
        }
        if (size < 0) {
            size = contentResolver.openInputStream(uri)?.use { input ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                }
                total
            } ?: -1L
        }
        if (size < 0) null
        else VaultSession.UploadSource(
            name = name?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: "file",
            type = contentResolver.getType(uri) ?: "application/octet-stream",
            size = size,
            open = { contentResolver.openInputStream(uri) },
        )
    } catch (e: IOException) {
        null
    } catch (e: SecurityException) {
        null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        val tokens = OmniaServices.tokens(this)
        val memberId = tokens.memberId
        if (tokens.token() == null || memberId == null) {
            Toast.makeText(this, R.string.omnia_vault_sign_in_first, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        model = VaultModel.get(VaultSession(OmniaServices.api(this), memberId, cacheDir))
        setContent {
            VaultScreen(
                model = model,
                onOpen = ::openFile,
                onSave = { file, name ->
                    pendingSave = file
                    saveLauncher.launch(name)
                },
                onAdd = { addLauncher.launch(arrayOf("*/*")) },
                onClose = ::finish,
            )
        }
        model.start(lifecycleScope)
        if (savedInstanceState == null) takeShared(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeShared(intent)
    }

    /**
     * Files shared from another app (Share > Omnia Vault). Only content:// links from other apps are taken: a sharing
     * app can't point the Vault at this app's own private files. They wait until the member unlocks and taps Add.
     */
    private fun takeShared(intent: Intent?) {
        if (intent == null || !::model.isInitialized) return
        val uris: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(intent.parcelableExtra(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE -> intent.parcelableListExtra(Intent.EXTRA_STREAM)
            else -> emptyList()
        }.filter { it.scheme == "content" && it.authority?.startsWith(packageName) != true }.take(MAX_SHARED)
        if (uris.isEmpty()) return
        lifecycleScope.launch {
            val sources = withContext(Dispatchers.IO) { uris.mapNotNull(::uploadSource) }
            if (sources.size < uris.size) Toast.makeText(this@VaultActivity, R.string.omnia_vault_upload_unreadable, Toast.LENGTH_LONG).show()
            if (sources.isNotEmpty()) model.offerShared(sources)
        }
    }

    @Suppress("DEPRECATION")
    private fun Intent.parcelableExtra(name: String): Uri? =
        if (android.os.Build.VERSION.SDK_INT >= 33) getParcelableExtra(name, Uri::class.java) else getParcelableExtra(name) as? Uri

    @Suppress("DEPRECATION")
    private fun Intent.parcelableListExtra(name: String): List<Uri> =
        (if (android.os.Build.VERSION.SDK_INT >= 33) getParcelableArrayListExtra(name, Uri::class.java) else getParcelableArrayListExtra<Uri>(name)).orEmpty()

    override fun onStart() {
        super.onStart()
        if (::model.isInitialized && leftAt != 0L && SystemClock.elapsedRealtime() - leftAt > AUTO_LOCK_MS) model.lock()
        leftAt = 0L
    }

    override fun onStop() {
        super.onStop()
        leftAt = SystemClock.elapsedRealtime()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing && ::model.isInitialized) model.lock()
    }

    private fun openFile(file: File, type: String) {
        val uri = FileProvider.getUriForFile(this, "$packageName.vault-files", file)
        val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, type.ifBlank { "application/octet-stream" })
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(Intent.createChooser(intent, null))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.omnia_vault_no_app, Toast.LENGTH_SHORT).show()
        }
    }

    private companion object {
        const val AUTO_LOCK_MS = 5 * 60 * 1000L
        const val MAX_SHARED = 100
    }
}
