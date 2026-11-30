/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream.vault

import android.annotation.SuppressLint
import android.content.Context
import android.os.SystemClock
import com.omniastream.api.OmniaApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import java.io.IOException

/**
 * Files being added to the Vault, for the whole app process, so they keep going when the member leaves the Vault
 * screen, switches apps or turns the screen off (design: docs/research/android-background-uploads-design.md in the
 * Omnia monorepo; security review 7).
 *
 * - Started only by the member (Add, or Add for shared files) while the Vault is unlocked. Never by itself, never on boot.
 * - The batch holds its own copy of the Vault key, in memory only, and wipes it when the batch ends for any reason.
 *   Auto-lock locks the screen but lets the batch finish; Lock, Cancel in the notification, signing out, a 401, Android
 *   stopping the job, or the 24-hour cap all end it at once.
 * - [VaultUploadRunner] keeps the process alive meanwhile (a user-initiated data transfer job on Android 14+, a dataSync
 *   foreground service on Android 8-13) and shows a notification without file names.
 */
object VaultUploads {
    sealed class State {
        object Idle : State()
        data class Running(val batch: Long, val upload: VaultModel.Upload) : State()
        data class Done(val batch: Long, val problem: VaultModel.Problem?) : State()
    }

    /** Hard cap: a stuck batch can't keep the key longer than this (security review 7). */
    const val MAX_BATCH_MS = 24 * 60 * 60 * 1000L

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> get() = _state
    val running: Boolean get() = _state.value is State.Running

    /** Set by the Vault screen; a failure is also posted as a notification only while the screen isn't showing. */
    @Volatile var screenVisible = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var batch = 0L

    /** Starts adding [sources]. Returns false if a batch is already running or the Vault is locked. Main thread. */
    fun start(context: Context, session: VaultSession, sources: List<VaultSession.UploadSource>): Boolean {
        if (running || sources.isEmpty()) return false
        val key = session.keyCopy() ?: return false
        val sealer = VaultCrypto.ChunkSealer(key)
        val app = context.applicationContext
        val pending = PrefsPendingIds(app)
        val id = ++batch
        _state.value = State.Running(id, VaultModel.Upload(sources[0].name, 1, sources.size, 0f))
        job = scope.launch {
            var problem: VaultModel.Problem? = null
            try {
                problem = runUploadBatch(sources, key, MAX_BATCH_MS, SystemClock::elapsedRealtime, { src, k, waiting, progress ->
                    session.upload(src, k, sealer, pending, waiting, progress)
                }) { up -> _state.value = State.Running(id, up) }
            } finally {
                sources.forEach { it.release() } // read access to shared files is no longer needed
                _state.value = State.Done(id, problem)
                if (problem != null && !screenVisible) VaultUploadNotifications.failed(app)
            }
            if (problem == VaultModel.Problem.SIGNED_OUT) {
                // This phone's sign-in was revoked (e.g. from the website) mid-upload: it can't remove the unfinished
                // file any more, so forget the ids; Omnia removes the file itself after 48 hours (D-052).
                pending.clear()
                return@launch
            }
            // An unfinished file whose removal failed just now (e.g. offline): try again while we're here.
            cleanUpNow(pending, delete = session::abandon)
        }
        VaultUploadRunner.start(app, id, sources.sumOf { it.size })
        return true
    }

    /** Stops the running batch (only if it is [onlyBatch], when given). The unfinished file is removed. */
    fun cancel(onlyBatch: Long? = null) {
        val s = _state.value
        if (s is State.Running && (onlyBatch == null || s.batch == onlyBatch)) job?.cancel()
    }

    /** Stops the running batch and waits until its unfinished file has been removed (used before signing out). */
    suspend fun cancelAndJoin() {
        job?.cancelAndJoin()
    }

    /** The Vault screen has shown the result. */
    fun acknowledge() {
        if (_state.value is State.Done) _state.value = State.Idle
    }

    /** Removes unfinished uploads left by a batch the app couldn't finish (killed, offline). Not while one runs. */
    fun cleanUp(context: Context, api: OmniaApi) {
        if (running) return
        val pending = PrefsPendingIds(context.applicationContext)
        // Taken now, on the main thread: a batch started after this point never has its own upload removed.
        val ids = pending.all()
        if (ids.isEmpty()) return
        scope.launch(Dispatchers.IO) { cleanUpNow(pending, ids, api::abandonVaultFile) }
    }

    suspend fun cleanUpNow(pending: PendingIds, ids: Set<String> = pending.all(), delete: suspend (String) -> Unit) {
        try {
            cleanUpPending(pending, ids, delete)
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            Timber.w("Vault: cleanup of unfinished uploads failed (%s)", logReason(e))
        }
    }
}

/**
 * Adds [sources] one after another with [uploadOne], reporting each file's progress, and stops at the first failure
 * (returned as a [VaultModel.Problem]; null when everything was added). [key] is wiped when this returns, throws or is
 * cancelled. After [maxMs] it gives up (the running file is removed by [uploadOne]'s own cleanup). The cap is checked
 * against [now] (the real-time clock, which keeps counting in deep sleep; security review 9, L2) before each file and
 * after each chunk; a stalled chunk is ended by the upload's own no-progress guard.
 */
internal suspend fun runUploadBatch(
    sources: List<VaultSession.UploadSource>,
    key: ByteArray,
    maxMs: Long,
    now: () -> Long,
    uploadOne: suspend (VaultSession.UploadSource, ByteArray, (Boolean) -> Unit, (Float) -> Unit) -> Unit,
    report: (VaultModel.Upload) -> Unit,
): VaultModel.Problem? {
    val deadline = now() + maxMs
    fun checkDeadline() {
        if (now() > deadline) throw BatchTooLong()
    }
    try {
        return withTimeout(maxMs) {
            for ((i, src) in sources.withIndex()) {
                var upload = VaultModel.Upload(src.name, i + 1, sources.size, 0f)
                report(upload)
                val problem = try {
                    checkDeadline()
                    uploadOne(
                        src,
                        key,
                        { w -> upload = upload.copy(waiting = w); report(upload) },
                        { p -> checkDeadline(); upload = upload.copy(progress = p); report(upload) },
                    )
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    uploadProblem(e)
                }
                if (problem != null) return@withTimeout problem
            }
            null
        }
    } catch (e: TimeoutCancellationException) {
        Timber.w("Vault upload: gave up after %d hours", maxMs / 3_600_000)
        return VaultModel.Problem.UPLOAD_FAILED
    } finally {
        key.fill(0)
        Timber.d("Vault upload: key copy wiped (batch ended)")
    }
}

/** The batch ran longer than its cap (24 hours of real time). */
internal class BatchTooLong : Exception("gave up after the time cap")

/** What to tell the member when adding a file failed. */
internal fun uploadProblem(e: Exception): VaultModel.Problem = when (e) {
    is BatchTooLong -> VaultModel.Problem.UPLOAD_FAILED.also { Timber.w("Vault upload: gave up after the 24-hour cap") }
    is VaultSession.UploadTooLarge -> VaultModel.Problem.TOO_LARGE
    is OmniaApi.HttpException -> {
        Timber.w("Vault upload refused (%s)", logReason(e))
        when {
            e.status == 401 -> VaultModel.Problem.SIGNED_OUT
            e.status == 402 -> VaultModel.Problem.NO_CREDIT
            e.status == 429 -> VaultModel.Problem.BUSY
            e.code == "too_large" -> VaultModel.Problem.TOO_LARGE
            else -> VaultModel.Problem.UPLOAD_FAILED
        }
    }
    is VaultException -> VaultModel.Problem.UPLOAD_FAILED.also { Timber.w("Vault upload failed (%s)", logReason(e)) }
    is IOException -> VaultModel.Problem.OFFLINE.also { Timber.w("Vault upload failed (%s)", logReason(e)) }
    else -> VaultModel.Problem.UPLOAD_FAILED.also { Timber.w("Vault upload failed (%s)", logReason(e)) }
}

/**
 * Ids of uploads started but not yet finished or removed. A file id is random: it reveals no name, size or content.
 * Kept so the app can remove an upload it couldn't finish (the server also removes them after 48 hours, D-052), and
 * kept out of backups and device transfers (res/xml/backup_content.xml and data_extraction_rules.xml include only
 * named files).
 */
interface PendingIds {
    fun add(id: String)
    fun remove(id: String)
    fun all(): Set<String>
    fun clear()
}

// commit(), not apply(): the id must be on disk before the upload starts, or a kill right after could lose it.
@SuppressLint("ApplySharedPref")
class PrefsPendingIds(context: Context) : PendingIds {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized override fun add(id: String) {
        prefs.edit().putStringSet(KEY, all() + id).commit()
    }

    @Synchronized override fun remove(id: String) {
        prefs.edit().putStringSet(KEY, all() - id).commit()
    }

    @Synchronized override fun all(): Set<String> = prefs.getStringSet(KEY, emptySet())!!.toSet()

    @Synchronized override fun clear() {
        prefs.edit().clear().commit()
    }

    companion object {
        /** Not in the backup or device-transfer include lists, so never backed up. */
        const val PREFS = "omnia_vault_pending"
        private const val KEY = "ids"
    }
}

/**
 * Removes each remembered unfinished upload with [delete] (DELETE /api/vault/files/{id}, which only removes files
 * still uploading). An id is forgotten once removed, or when Omnia says there is nothing to remove (any 4xx except
 * 401 and 429, e.g. 404). On 401 (signed out) or 429 (busy) it stops and keeps the rest; on a network error it keeps
 * that id for next time.
 */
internal suspend fun cleanUpPending(pending: PendingIds, ids: Set<String> = pending.all(), delete: suspend (String) -> Unit) {
    for (id in ids) {
        try {
            delete(id)
            pending.remove(id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: OmniaApi.HttpException) {
            if (e.status == 401 || e.status == 429) return
            if (e.status in 400..499) pending.remove(id)
        } catch (e: IOException) {
            Timber.w("Vault: couldn't remove an unfinished upload yet (%s)", logReason(e))
        }
    }
}
