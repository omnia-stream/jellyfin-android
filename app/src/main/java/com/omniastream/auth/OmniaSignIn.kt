/*
 * Omnia additions (shared by jellyfin-android and jellyfin-androidtv; keep the copies identical).
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See the LICENSE file at the root of this repository.
 */
package com.omniastream.auth

import com.omniastream.api.OmniaApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.jellyfin.sdk.Jellyfin
import org.jellyfin.sdk.api.client.extensions.quickConnectApi
import org.jellyfin.sdk.api.client.extensions.userApi
import org.jellyfin.sdk.model.api.QuickConnectDto
import timber.log.Timber
import java.io.IOException
import java.util.UUID

/**
 * Signs a member in with no address or password to type (docs/research/android-app-plan.md §3, D-048):
 * 1. a device code the member approves on omniastream.com/link → an Omnia device token,
 * 2. the member's server address from Omnia,
 * 3. a Jellyfin Quick Connect code that Omnia approves on the member's own server → a Jellyfin access token.
 */
class OmniaSignIn(
    private val jellyfin: Jellyfin,
    private val tokens: TokenStore,
    private val omnia: OmniaApi,
    private val deviceName: String,
    /**
     * The last step, once Omnia has approved the Quick Connect code: turn its secret into a signed-in user. The phone
     * app does it here (default); the TV app passes its own, so its upstream login code stores the user as usual.
     * Runs on a background thread; throw to report the server as unreachable.
     */
    private val finish: (suspend (serverAddress: String, quickConnectSecret: String) -> Result)? = null,
    /** Where the sign-in runs (the main thread in the app; tests pass their own). */
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    sealed class State {
        object Idle : State()
        object Starting : State()
        data class ShowCode(val userCode: String, val linkUrl: String) : State()
        object ConnectingServer : State()
        object NoServer : State()
        data class Failed(val reason: Reason) : State()
        data class Done(val result: Result) : State()
    }

    enum class Reason { CODE_EXPIRED, OFFLINE, PAUSED, SERVER_UNREACHABLE, TIMED_OUT, UNKNOWN }

    data class Result(val serverAddress: String, val serverId: String, val userId: UUID, val accessToken: String)

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> get() = _state

    // Lives with the app process, not the screen, so turning the phone doesn't restart the sign-in.
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var job: Job? = null

    /** Starts (or restarts after a failure) the sign-in; does nothing while one is running. */
    fun start() {
        if (job?.isActive == true) return
        job = scope.launch { run() }
    }

    /**
     * On opening the sign-in screen: if this device is still signed in to Omnia (say the member has no server yet, or
     * the app was restarted), carry on with that sign-in instead of showing "Sign in" again. Never shows a new code by
     * itself: with no saved token, or one the website has revoked, the screen stays at the start.
     */
    fun resume() {
        if (job?.isActive == true || _state.value != State.Idle) return
        job = scope.launch {
            if (kotlinx.coroutines.withContext(Dispatchers.IO) { tokens.token() } != null) run(mayPair = false)
        }
    }

    /** Stops a sign-in in progress and returns to the start. */
    fun reset() {
        job?.cancel()
        job = null
        _state.value = State.Idle
    }

    private suspend fun run(mayPair: Boolean = true) {
        _state.value = State.Starting
        try {
            if (kotlinx.coroutines.withContext(Dispatchers.IO) { tokens.token() } == null && (!mayPair || !pair())) {
                if (!mayPair) _state.value = State.Idle
                return
            }
            val me = try {
                omnia.me()
            } catch (e: OmniaApi.HttpException) {
                if (e.status != 401) throw e
                kotlinx.coroutines.withContext(Dispatchers.IO) { tokens.clear() } // revoked on the website or lapsed: sign in again
                if (!mayPair) {
                    _state.value = State.Idle // resuming: wait for the member to press Sign in
                    return
                }
                if (!pair()) return
                omnia.me()
            }
            val address = me.serverAddress ?: run {
                _state.value = State.NoServer
                return
            }
            _state.value = State.ConnectingServer
            // The Jellyfin SDK reads response bodies on the calling thread: keep it off the main thread.
            _state.value = State.Done(kotlinx.coroutines.withContext(Dispatchers.IO) { quickConnect(address) })
        } catch (e: OmniaApi.HttpException) {
            Timber.w("Omnia sign-in failed: HTTP %d %s", e.status, e.code)
            _state.value = State.Failed(if (e.code == "paused") Reason.PAUSED else Reason.UNKNOWN)
        } catch (e: QuickConnectException) {
            _state.value = State.Failed(e.reason)
        } catch (e: IOException) {
            Timber.w(e, "Omnia sign-in: network")
            _state.value = State.Failed(Reason.OFFLINE)
        }
    }

    /** Device code → device token. False if the code expired. */
    private suspend fun pair(): Boolean {
        val p = omnia.startPairing(deviceName)
        _state.value = State.ShowCode(p.userCode, omnia.linkUrl(p.userCode))
        val deadline = System.currentTimeMillis() + p.expiresInS * 1000L
        while (System.currentTimeMillis() < deadline + GRACE_MS) {
            delay(p.intervalS * 1000L)
            when (val r = omnia.poll(p.pollSecret)) {
                is OmniaApi.PollResult.Approved -> {
                    kotlinx.coroutines.withContext(Dispatchers.IO) { tokens.save(r.deviceToken, r.memberId) }
                    return true
                }
                OmniaApi.PollResult.Expired -> break
                OmniaApi.PollResult.Pending -> Unit
            }
        }
        _state.value = State.Failed(Reason.CODE_EXPIRED)
        return false
    }

    private class QuickConnectException(val reason: Reason) : Exception()

    /** Quick Connect on the member's own server, approved by Omnia (same job as the website's button, D-018). */
    private suspend fun quickConnect(address: String): Result {
        val api = jellyfin.createApi(baseUrl = address)
        val started = try {
            api.quickConnectApi.initiateQuickConnect().content
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Timber.w(e, "Quick Connect initiate failed")
            throw QuickConnectException(Reason.SERVER_UNREACHABLE)
        }
        omnia.approveQuickConnect(started.code)
        val deadline = System.currentTimeMillis() + QC_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            delay(QC_POLL_MS)
            val s = try {
                api.quickConnectApi.getQuickConnectState(started.secret).content
            } catch (e: Exception) {
                Timber.w(e, "Quick Connect state failed")
                continue
            }
            if (s.authenticated) {
                finish?.let { custom ->
                    return try {
                        custom(address, started.secret)
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException || e is QuickConnectException) throw e
                        Timber.w(e, "Quick Connect sign-in failed")
                        throw QuickConnectException(Reason.SERVER_UNREACHABLE)
                    }
                }
                val auth = try {
                    api.userApi.authenticateWithQuickConnect(QuickConnectDto(started.secret)).content
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    Timber.w(e, "Quick Connect sign-in failed")
                    throw QuickConnectException(Reason.SERVER_UNREACHABLE)
                }
                val token = auth.accessToken ?: throw QuickConnectException(Reason.UNKNOWN)
                val user = auth.user ?: throw QuickConnectException(Reason.UNKNOWN)
                return Result(address, auth.serverId ?: user.serverId.orEmpty(), user.id, token)
            }
        }
        throw QuickConnectException(Reason.TIMED_OUT)
    }

    private companion object {
        const val GRACE_MS = 5_000L
        const val QC_POLL_MS = 2_000L
        const val QC_TIMEOUT_MS = 120_000L
    }
}
