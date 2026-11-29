/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream.vault

import com.omniastream.api.OmniaApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import java.io.IOException

/** The Vault screen's state. Kept for the process so turning the phone doesn't lock the Vault. */
class VaultModel private constructor(private val session: VaultSession) {
    sealed class State {
        object Loading : State()
        object NoVault : State()
        data class Locked(val hasRecovery: Boolean, val busy: Boolean = false, val error: Problem? = null) : State()
        data class Files(val entries: List<VaultSession.Entry>, val opening: String? = null, val progress: Float = 0f, val error: Problem? = null) : State()
        data class Failed(val problem: Problem) : State()
    }

    enum class Problem { WRONG_SECRET, OFFLINE, SIGNED_OUT, DAMAGED }

    private val _state = MutableStateFlow<State>(State.Loading)
    val state: StateFlow<State> get() = _state
    private lateinit var scope: CoroutineScope

    fun start(scope: CoroutineScope) {
        this.scope = scope
        if (session.unlocked) refresh() else load()
    }

    fun load() = launch {
        _state.value = State.Loading
        _state.value = if (session.load()) State.Locked(session.hasRecovery) else State.NoVault
    }

    fun unlock(secret: String, recovery: Boolean) = launch {
        _state.value = State.Locked(session.hasRecovery, busy = true)
        val err = if (recovery) session.unlockWithRecoveryCode(secret) else session.unlockWithPassphrase(secret)
        if (err == null) refresh() else _state.value = State.Locked(session.hasRecovery, error = Problem.WRONG_SECRET)
    }

    fun refresh() = launch {
        _state.value = State.Files(session.list())
    }

    fun open(entry: VaultSession.Entry, then: (File) -> Unit) {
        val current = _state.value as? State.Files ?: return
        if (current.opening != null) return
        launch {
            _state.value = current.copy(opening = entry.id, progress = 0f, error = null)
            try {
                val file = session.open(entry) { p -> (_state.value as? State.Files)?.let { _state.value = it.copy(progress = p) } }
                _state.value = current.copy(opening = null)
                then(file)
            } catch (e: VaultException) {
                Timber.w("Vault file failed to open: %s", e.message)
                _state.value = current.copy(opening = null, error = Problem.DAMAGED)
            }
        }
    }

    fun lock() {
        session.lock()
        if (::scope.isInitialized) load()
    }

    private fun launch(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: OmniaApi.HttpException) {
                _state.value = State.Failed(if (e.status == 401) Problem.SIGNED_OUT else Problem.OFFLINE)
            } catch (e: IOException) {
                _state.value = State.Failed(Problem.OFFLINE)
            }
        }
    }

    companion object {
        @Volatile private var instance: VaultModel? = null

        fun get(session: VaultSession): VaultModel = instance ?: synchronized(this) {
            instance ?: VaultModel(session).also { instance = it }
        }

        /** On signing out of Omnia: lock and forget the Vault. */
        fun clear() = synchronized(this) {
            instance?.session?.lock()
            instance = null
        }
    }
}
