/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream.vault

import com.omniastream.api.OmniaApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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

    private var uploadJob: Job? = null

    /** Files another app shared into the Vault, waiting for the member to unlock and say "Add" (never added silently). */
    private val _shared = MutableStateFlow<List<VaultSession.UploadSource>>(emptyList())
    val shared: StateFlow<List<VaultSession.UploadSource>> get() = _shared

    fun offerShared(sources: List<VaultSession.UploadSource>) {
        _shared.value = sources
    }

    fun addShared() {
        val sources = _shared.value
        if (sources.isEmpty() || (_state.value as? State.Files)?.uploading != null) return
        _shared.value = emptyList()
        upload(sources)
    }

    fun skipShared() {
        _shared.value = emptyList()
    }

    /** Uploads outlive the screen (turning the phone recreates it); they end when the Vault locks. */
    private val uploadScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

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
        // While files are being added, the upload shows the list itself when it is done.
        if (uploadJob?.isActive == true && _state.value is State.Files) return@launch
        _state.value = State.Files(session.list())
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
                Timber.w("Vault file failed to open: %s", e.message)
                _state.value = current.copy(opening = null, error = Problem.DAMAGED)
            }
        }
    }

    /**
     * Seals and adds the picked files one after another (D-050), then shows the updated list. Stops at the first
     * failure and says why. Locking the Vault cancels it (the unfinished file is removed).
     */
    fun upload(sources: List<VaultSession.UploadSource>) {
        val start = _state.value as? State.Files ?: return
        if (start.uploading != null || start.opening != null || sources.isEmpty()) return
        uploadJob = uploadScope.launch {
            var problem: Problem? = null
            for ((i, src) in sources.withIndex()) {
                val upload = Upload(src.name, i + 1, sources.size, 0f)
                update { it.copy(uploading = upload, error = null) }
                problem = try {
                    session.upload(
                        src,
                        onWaiting = { w -> update { s -> s.copy(uploading = s.uploading?.copy(waiting = w)) } },
                    ) { p -> update { s -> s.copy(uploading = s.uploading?.copy(progress = p) ?: upload.copy(progress = p)) } }
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: VaultSession.UploadTooLarge) {
                    Problem.TOO_LARGE
                } catch (e: OmniaApi.HttpException) {
                    Timber.w("Vault upload refused: %s", e.message)
                    when {
                        e.status == 401 -> Problem.SIGNED_OUT
                        e.status == 402 -> Problem.NO_CREDIT
                        e.status == 429 -> Problem.BUSY
                        e.code == "too_large" -> Problem.TOO_LARGE
                        else -> Problem.UPLOAD_FAILED
                    }
                } catch (e: VaultException) {
                    Timber.w("Vault upload failed: %s", e.message)
                    Problem.UPLOAD_FAILED
                } catch (e: IOException) {
                    Timber.w("Vault upload failed: %s", e.message)
                    Problem.OFFLINE
                }
                if (problem != null) break
            }
            val entries = try {
                session.list()
            } catch (e: IOException) {
                (_state.value as? State.Files)?.entries.orEmpty()
            }
            _state.value = State.Files(entries, error = problem)
        }
    }

    private fun update(change: (State.Files) -> State.Files) {
        (_state.value as? State.Files)?.let { _state.value = change(it) }
    }

    fun lock() {
        _shared.value = emptyList()
        uploadJob?.cancel()
        uploadJob = null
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
