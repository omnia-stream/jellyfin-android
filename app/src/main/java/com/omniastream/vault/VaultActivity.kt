/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream.vault

import android.content.ActivityNotFoundException
import android.content.Intent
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
 * Omnia Vault on the phone (D-003, D-046): unlock with the passphrase or recovery code, list, open and save files.
 * Read-only for now (uploading from the app comes later). The screen is kept out of screenshots and the recent-apps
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
                onClose = ::finish,
            )
        }
        model.start(lifecycleScope)
    }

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
    }
}
