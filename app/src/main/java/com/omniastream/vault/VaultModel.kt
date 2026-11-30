/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream.vault

import android.content.Context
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
        data class Files(
            val entries: List<VaultSession.Entry>,
            val opening: String? = null,
            val progress: Float = 0f,
            val error: Problem? = null,
            val uploading: Upload? = null,
        ) : State()
        data class Failed(val problem: Problem) : State()
    }

    enum class Problem { WRONG_SECRET, OFFLINE, SIGNED_OUT, DAMAGED, NO_CREDIT, TOO_LARGE, BUSY, UPLOAD_FAILED }

    /** File `number` of `total` being added, and how far along it is (0..1). */
    data class Upload(val name: String, val number: Int, val total: Int, val progress: Float, val waiting: Boolean = false)

    /** Files another app shared into the Vault, waiting for the member to unlock and say "Add" (never added silently). */
    private val _shared = MutableStateFlow<List<VaultSession.UploadSource>>(emptyList())
    val shared: StateFlow<List<VaultSession.UploadSource>> get() = _shared

    fun offerShared(sources: List<VaultSession.UploadSource>) {
        dropShared()
        _shared.value = sources
    }

    /** Forgets files waiting to be added, giving back their read access. */
    private fun dropShared() {
        _shared.value.forEach { it.release() }
        _shared.value = emptyList()
    }

    fun addShared(context: Context) {
        val sources = _shared.value
        if (sources.isEmpty() || VaultUploads.running) return
        _shared.value = emptyList()
        upload(context, sources)
    }

    fun skipShared() = dropShared()

    private val _state = MutableStateFlow<State>(State.Loading)
    val state: StateFlow<State> get() = _state
    private lateinit var scope: CoroutineScope

    fun start(scope: CoroutineScope) {
        this.scope = scope
        if (session.unlocked) refresh() else load()
        // Files being added (VaultUploads) keep going in the background; mirror them while the list is showing.
        scope.launch {
            VaultUploads.state.collect { up ->
                when (up) {
                    is VaultUploads.State.Running -> update { it.copy(uploading = up.upload, error = null) }
                    is VaultUploads.State.Done -> if (_state.value is State.Files) refresh()
                    VaultUploads.State.Idle -> Unit
                }
            }
        }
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
        // While files are being added, the list is shown again when they are done.
        if (VaultUploads.running && _state.value is State.Files) return@launch
        val entries = session.list()
        when (val up = VaultUploads.state.value) {
            is VaultUploads.State.Running -> _state.value = State.Files(entries, uploading = up.upload)
            is VaultUploads.State.Done -> {
                _state.value = State.Files(entries, error = up.problem)
                VaultUploads.acknowledge()
            }
            VaultUploads.State.Idle -> _state.value = State.Files(entries)
        }
    }

    fun open(entry: VaultSession.Entry, then: (File) -> Unit) {
        val current = _state.value as? State.Files ?: return
        if (current.opening != null || current.uploading != null) return
        launch {
            _state.value = current.copy(opening = entry.id, progress = 0f, error = null)
            try {
                val file = session.open(entry) { p -> (_state.value as? State.Files)?.let { _state.value = it.copy(progress = p) } }
                _state.value = current.copy(opening = null)
                then(file)
            } catch (e: VaultException) {
                Timber.w("Vault file failed to open (%s)", logReason(e))
                _state.value = current.copy(opening = null, error = Problem.DAMAGED)
            }
        }
    }

    /**
     * Seals and adds the picked files one after another (D-050) in the background ([VaultUploads]); stops at the first
     * failure and says why. Lock (not auto-lock) cancels it, and the unfinished file is removed.
     */
    fun upload(context: Context, sources: List<VaultSession.UploadSource>) {
        val start = _state.value as? State.Files
        val started = start != null && start.uploading == null && start.opening == null &&
            VaultUploads.start(context, session, sources)
        if (!started) sources.forEach { it.release() } // a running batch releases its own files when it ends
    }

    private fun update(change: (State.Files) -> State.Files) {
        (_state.value as? State.Files)?.let { _state.value = change(it) }
    }

    /** The member pressed Lock: nothing of the Vault stays open, so files being added stop too (security review 7). */
    fun lock() {
        VaultUploads.cancel()
        autoLock()
    }

    /** Auto-lock (5 minutes away) or closing the Vault: locks the screen; files being added finish with their own key copy. */
    fun autoLock() {
        dropShared()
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
            VaultUploads.cancel()
            instance?.session?.lock()
            instance = null
        }
    }
}
