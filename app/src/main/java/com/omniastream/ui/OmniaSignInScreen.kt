/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.Button
import androidx.compose.material.ButtonDefaults
import androidx.compose.material.CircularProgressIndicator
import androidx.compose.material.OutlinedButton
import androidx.compose.material.Text
import androidx.compose.material.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.omniastream.auth.OmniaSignIn
import com.omniastream.auth.OmniaSignIn.Reason
import com.omniastream.auth.OmniaSignIn.State
import org.jellyfin.mobile.R

private val heading = TextStyle(fontFamily = OmniaFonts.Serif, fontStyle = FontStyle.Italic, fontWeight = FontWeight.SemiBold, fontSize = 26.sp, color = OmniaColors.Cream)
private val body = TextStyle(fontFamily = OmniaFonts.Serif, fontSize = 17.sp, lineHeight = 24.sp, color = OmniaColors.Cream)
private val label = TextStyle(fontFamily = OmniaFonts.Mono, fontSize = 14.sp, letterSpacing = 1.5.sp, fontWeight = FontWeight.SemiBold)

/**
 * Omnia's sign-in screen (D-048). Shows a code to approve on omniastream.com, then signs the server in.
 * Offers the upstream "connect by address" screen for technical members.
 */
@Composable
fun OmniaSignInScreen(
    signIn: OmniaSignIn,
    linkHost: String,
    onDone: (OmniaSignIn.Result) -> Unit,
    onConnectByAddress: () -> Unit,
    onOpenVault: () -> Unit,
    onSignOut: () -> Unit,
) {
    val state by signIn.state.collectAsState()

    // Still signed in to Omnia (no server yet, or the app restarted): pick that up instead of offering "Sign in" again.
    LaunchedEffect(Unit) { signIn.resume() }

    LaunchedEffect(state) {
        (state as? State.Done)?.let {
            onDone(it.result)
            signIn.reset() // consumed: coming back to this screen later starts fresh
        }
    }

    Box(Modifier.fillMaxSize().background(OmniaColors.background)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Image(
                painter = painterResource(R.drawable.omnia_mark),
                contentDescription = "Omnia",
                contentScale = ContentScale.Crop,
                // Slightly enlarged inside the rounded clip: hides a thin light line on the source image's edges.
                modifier = Modifier.size(120.dp).clip(RoundedCornerShape(16.dp)).graphicsLayer { scaleX = 1.12f; scaleY = 1.12f },
            )
            Spacer(Modifier.height(24.dp))
            Column(Modifier.widthIn(max = 480.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                when (val s = state) {
                    State.Idle -> Idle(onStart = signIn::start, onConnectByAddress = onConnectByAddress)
                    State.Starting -> Busy(stringResource(R.string.omnia_starting))
                    is State.ShowCode -> ShowCode(s, linkHost, onCancel = signIn::reset)
                    State.ConnectingServer, is State.Done -> Busy(stringResource(R.string.omnia_connecting_server))
                    // Signed in to Omnia but no usable server: the Vault still works (D-011: downloads stay allowed while paused).
                    State.NoServer -> Problem(stringResource(R.string.omnia_no_server), signIn::start, onOpenVault, onSignOut)
                    is State.Failed -> Problem(
                        stringResource(reasonText(s.reason)),
                        signIn::start,
                        onOpenVault.takeIf { s.reason == Reason.PAUSED },
                        onSignOut.takeIf { s.reason == Reason.PAUSED },
                    )
                }
            }
        }
    }
}

@Composable
private fun Idle(onStart: () -> Unit, onConnectByAddress: () -> Unit) {
    Text(stringResource(R.string.omnia_tagline), style = body, textAlign = TextAlign.Center)
    Spacer(Modifier.height(32.dp))
    PrimaryButton(stringResource(R.string.omnia_sign_in), onStart)
    Spacer(Modifier.height(16.dp))
    TextButton(onClick = onConnectByAddress) {
        Text(stringResource(R.string.omnia_connect_by_address), style = label.copy(color = OmniaColors.CreamSoft, fontSize = 12.sp))
    }
}

@Composable
private fun ShowCode(s: State.ShowCode, linkHost: String, onCancel: () -> Unit) {
    val context = LocalContext.current
    Text(stringResource(R.string.omnia_code_heading), style = heading)
    Spacer(Modifier.height(16.dp))
    Text(
        s.userCode,
        style = TextStyle(fontFamily = OmniaFonts.Mono, fontSize = 40.sp, letterSpacing = 6.sp, fontWeight = FontWeight.SemiBold, color = OmniaColors.Ink),
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(OmniaColors.Cream)
            .padding(horizontal = 24.dp, vertical = 12.dp)
            .semantics { contentDescription = s.userCode.toList().joinToString(" ") },
    )
    Spacer(Modifier.height(20.dp))
    Text(stringResource(R.string.omnia_code_help, linkHost), style = body, textAlign = TextAlign.Center)
    Spacer(Modifier.height(24.dp))
    PrimaryButton(stringResource(R.string.omnia_open_website)) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(s.linkUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            // No browser (e.g. some TVs): the member uses another device, as the help text says.
        }
    }
    Spacer(Modifier.height(20.dp))
    Text(
        stringResource(R.string.omnia_waiting),
        style = body.copy(color = OmniaColors.CreamSoft, fontSize = 15.sp),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
    Spacer(Modifier.height(12.dp))
    TextButton(onClick = onCancel) { Text(stringResource(R.string.omnia_cancel).uppercase(), style = label.copy(color = OmniaColors.CreamSoft)) }
}

@Composable
private fun Busy(text: String) {
    CircularProgressIndicator(color = OmniaColors.Gold)
    Spacer(Modifier.height(20.dp))
    Text(text, style = body, textAlign = TextAlign.Center, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
private fun Problem(text: String, onRetry: () -> Unit, onOpenVault: (() -> Unit)? = null, onSignOut: (() -> Unit)? = null) {
    Text(text, style = body, textAlign = TextAlign.Center, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Assertive })
    Spacer(Modifier.height(24.dp))
    OutlinedButton(
        onClick = onRetry,
        colors = ButtonDefaults.outlinedButtonColors(backgroundColor = OmniaColors.Maroon, contentColor = OmniaColors.Cream),
        border = androidx.compose.foundation.BorderStroke(1.dp, OmniaColors.Gold),
    ) {
        Text(stringResource(R.string.omnia_try_again).uppercase(), style = label)
    }
    if (onOpenVault != null) {
        Spacer(Modifier.height(16.dp))
        PrimaryButton(stringResource(R.string.omnia_open_vault), onOpenVault)
    }
    // Signed in to Omnia without a usable server: the only place to sign out (Settings needs the server's interface).
    if (onSignOut != null) {
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onSignOut) {
            Text(stringResource(R.string.omnia_settings_sign_out).uppercase(), style = label.copy(color = OmniaColors.CreamSoft, fontSize = 12.sp))
        }
    }
}

@Composable
private fun PrimaryButton(text: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(backgroundColor = OmniaColors.Gold, contentColor = OmniaColors.MaroonDeep),
        modifier = Modifier.fillMaxWidth().height(52.dp),
    ) {
        Text(text.uppercase(), style = label)
    }
}

private fun reasonText(reason: Reason) = when (reason) {
    Reason.CODE_EXPIRED -> R.string.omnia_error_code_expired
    Reason.OFFLINE -> R.string.omnia_error_offline
    Reason.PAUSED -> R.string.omnia_error_paused
    Reason.SERVER_UNREACHABLE -> R.string.omnia_error_server
    Reason.TIMED_OUT -> R.string.omnia_error_timed_out
    Reason.UNKNOWN -> R.string.omnia_error_unknown
}
