/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream.vault

import com.omniastream.ui.OmniaFonts
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.Button
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.Divider
import androidx.compose.material.LinearProgressIndicator
import androidx.compose.material.OutlinedTextField
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.material.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.omniastream.ui.OmniaColors
import org.jellyfin.mobile.R
import java.io.File

private val heading = TextStyle(fontFamily = OmniaFonts.Serif, fontStyle = FontStyle.Italic, fontWeight = FontWeight.SemiBold, fontSize = 26.sp, color = OmniaColors.Cream)
private val body = TextStyle(fontFamily = OmniaFonts.Serif, fontSize = 17.sp, lineHeight = 24.sp, color = OmniaColors.Cream)
private val small = TextStyle(fontFamily = OmniaFonts.Mono, fontSize = 12.sp, letterSpacing = 0.5.sp, color = OmniaColors.CreamSoft)
private val label = TextStyle(fontFamily = OmniaFonts.Mono, fontSize = 14.sp, letterSpacing = 1.5.sp, fontWeight = FontWeight.SemiBold)

@Composable
fun VaultScreen(
    model: VaultModel,
    onOpen: (File, String) -> Unit,
    onSave: (File, String) -> Unit,
    onAdd: () -> Unit,
    onAddShared: () -> Unit,
    onClose: () -> Unit,
) {
    val state by model.state.collectAsState()
    Box(Modifier.fillMaxSize().background(OmniaColors.background)) {
        Column(Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 20.dp, vertical = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.omnia_vault_title), style = heading, modifier = Modifier.weight(1f))
                if (state is VaultModel.State.Files) {
                    TextButton(onClick = model::lock) { Text(stringResource(R.string.omnia_vault_lock).uppercase(), style = label.copy(color = OmniaColors.Gold)) }
                }
                TextButton(onClick = onClose) { Text(stringResource(R.string.omnia_vault_close).uppercase(), style = label.copy(color = OmniaColors.CreamSoft)) }
            }
            Spacer(Modifier.height(12.dp))
            when (val s = state) {
                VaultModel.State.Loading -> Centered { CircularProgressIndicator(color = OmniaColors.Gold) }
                VaultModel.State.NoVault -> Centered { Text(stringResource(R.string.omnia_vault_none), style = body, textAlign = TextAlign.Center) }
                is VaultModel.State.Locked -> Locked(s, model::unlock)
                is VaultModel.State.Files -> FileList(s, model, onOpen, onSave, onAdd, onAddShared)
                is VaultModel.State.Failed -> Centered {
                    Text(stringResource(problemText(s.problem)), style = body, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(16.dp))
                    GoldButton(stringResource(R.string.omnia_try_again), model::load)
                }
            }
        }
    }
}

@Composable
private fun Locked(s: VaultModel.State.Locked, onUnlock: (String, Boolean) -> Unit) {
    var recovery by rememberSaveable { mutableStateOf(false) }
    // remember, not rememberSaveable: saved screen state is handed to the system and kept across process death, so
    // the passphrase or recovery code would outlive this screen (security review 9, P1). It is dropped when the Vault
    // unlocks (this screen leaves) and when the member switches between passphrase and recovery code.
    var secret by remember { mutableStateOf("") }
    Column(Modifier.widthIn(max = 520.dp).fillMaxWidth()) {
        Text(stringResource(if (recovery) R.string.omnia_vault_recovery_help else R.string.omnia_vault_passphrase_help), style = body)
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(
            value = secret,
            onValueChange = { secret = it },
            label = { Text(stringResource(if (recovery) R.string.omnia_vault_recovery_label else R.string.omnia_vault_passphrase_label)) },
            singleLine = true,
            enabled = !s.busy,
            visualTransformation = if (recovery) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = if (recovery) KeyboardType.Ascii else KeyboardType.Password, imeAction = ImeAction.Done, autoCorrectEnabled = false),
            keyboardActions = KeyboardActions(onDone = { if (secret.isNotEmpty()) onUnlock(secret, recovery) }),
            colors = TextFieldDefaults.outlinedTextFieldColors(
                textColor = OmniaColors.Cream,
                focusedBorderColor = OmniaColors.Gold,
                unfocusedBorderColor = OmniaColors.CreamSoft,
                focusedLabelColor = OmniaColors.Gold,
                unfocusedLabelColor = OmniaColors.CreamSoft,
                cursorColor = OmniaColors.Gold,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
        if (s.error != null) {
            Spacer(Modifier.height(8.dp))
            Text(stringResource(problemText(s.error)), style = body.copy(color = OmniaColors.Error), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive })
        }
        Spacer(Modifier.height(16.dp))
        if (s.busy) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(color = OmniaColors.Gold)
                Spacer(Modifier.padding(8.dp))
                Text(stringResource(R.string.omnia_vault_unlocking), style = body, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
        } else {
            GoldButton(stringResource(R.string.omnia_vault_unlock)) { if (secret.isNotEmpty()) onUnlock(secret, recovery) }
        }
        if (s.hasRecovery && !s.busy) {
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = { recovery = !recovery; secret = "" }) {
                Text(
                    stringResource(if (recovery) R.string.omnia_vault_use_passphrase else R.string.omnia_vault_use_recovery),
                    style = small.copy(color = OmniaColors.CreamSoft),
                )
            }
        }
        val uploads by VaultUploads.state.collectAsState()
        val running = uploads as? VaultUploads.State.Running
        if (running != null) {
            Spacer(Modifier.height(16.dp))
            Text(
                stringResource(R.string.omnia_vault_upload_background, running.upload.number, running.upload.total),
                style = small,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            TextButton(onClick = { VaultUploads.cancel() }) {
                Text(stringResource(R.string.omnia_vault_upload_stop).uppercase(), style = label.copy(color = OmniaColors.Gold))
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(stringResource(R.string.omnia_vault_private_note), style = small)
    }
}

@Composable
private fun FileList(
    s: VaultModel.State.Files,
    model: VaultModel,
    onOpen: (File, String) -> Unit,
    onSave: (File, String) -> Unit,
    onAdd: () -> Unit,
    onAddShared: () -> Unit,
) {
    val context = LocalContext.current
    val up = s.uploading
    val shared by model.shared.collectAsState()
    if (up == null && shared.isNotEmpty()) {
        Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
            Text(pluralStringResource(R.plurals.omnia_vault_shared_offer, shared.size, shared.size), style = body)
            for (src in shared.take(3)) Text(src.name, style = small, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (shared.size > 3) Text("…", style = small)
            Spacer(Modifier.height(8.dp))
            GoldButton(stringResource(R.string.omnia_vault_shared_add), onAddShared)
            TextButton(onClick = model::skipShared, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.omnia_vault_shared_skip).uppercase(), style = label.copy(color = OmniaColors.CreamSoft))
            }
        }
        Spacer(Modifier.height(12.dp))
        return
    }
    if (up != null) {
        Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
            Text(
                stringResource(R.string.omnia_vault_adding, up.number, up.total, up.name),
                style = body,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(progress = up.progress, color = OmniaColors.Gold, backgroundColor = OmniaColors.Line, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(4.dp))
            Text(stringResource(if (up.waiting) R.string.omnia_vault_upload_waiting else R.string.omnia_vault_adding_note), style = small)
        }
    } else if (s.opening == null) {
        GoldButton(stringResource(R.string.omnia_vault_add), onAdd)
    }
    Spacer(Modifier.height(12.dp))
    if (s.error != null) {
        Text(stringResource(problemText(s.error)), style = body.copy(color = OmniaColors.Error), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive })
        Spacer(Modifier.height(8.dp))
    }
    if (s.entries.isEmpty()) {
        Centered { Text(stringResource(R.string.omnia_vault_empty), style = body, textAlign = TextAlign.Center) }
        return
    }
    LazyColumn {
        items(s.entries, key = { it.id }) { e ->
            val name = e.info?.name ?: stringResource(R.string.omnia_vault_unreadable)
            Column(
                Modifier
                    .fillMaxWidth()
                    .clickable(enabled = e.info != null && s.opening == null && up == null) { model.open(e) { f -> onOpen(f, e.info?.type.orEmpty()) } }
                    .padding(vertical = 12.dp),
            ) {
                Text(name, style = body, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        Formatter.formatShortFileSize(context, e.info?.size ?: e.sealedBytes) + " · " +
                            DateUtils.formatDateTime(context, e.createdAt, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR),
                        style = small,
                    )
                    if (e.info != null && s.opening == null && up == null) {
                        TextButton(onClick = { model.open(e) { f -> onSave(f, e.info.name) } }) {
                            Text(stringResource(R.string.omnia_vault_save).uppercase(), style = label.copy(color = OmniaColors.Gold, fontSize = 12.sp))
                        }
                    }
                }
                if (s.opening == e.id) {
                    LinearProgressIndicator(progress = s.progress, color = OmniaColors.Gold, backgroundColor = OmniaColors.Line, modifier = Modifier.fillMaxWidth())
                }
            }
            Divider(color = OmniaColors.Line)
        }
    }
}

@Composable
private fun Centered(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) { content() }
}

@Composable
private fun GoldButton(text: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(backgroundColor = OmniaColors.Gold, contentColor = OmniaColors.MaroonDeep),
        modifier = Modifier.fillMaxWidth().height(52.dp),
    ) { Text(text.uppercase(), style = label) }
}

private fun problemText(p: VaultModel.Problem) = when (p) {
    VaultModel.Problem.WRONG_SECRET -> R.string.omnia_vault_wrong
    VaultModel.Problem.OFFLINE -> R.string.omnia_error_offline
    VaultModel.Problem.SIGNED_OUT -> R.string.omnia_vault_sign_in_first
    VaultModel.Problem.DAMAGED -> R.string.omnia_vault_damaged
    VaultModel.Problem.NO_CREDIT -> R.string.omnia_vault_upload_no_room
    VaultModel.Problem.TOO_LARGE -> R.string.omnia_vault_upload_too_large
    VaultModel.Problem.BUSY -> R.string.omnia_vault_upload_busy
    VaultModel.Problem.UPLOAD_FAILED -> R.string.omnia_vault_upload_failed
}
