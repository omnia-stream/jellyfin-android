/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream.vault

import com.omniastream.api.OmniaApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * An unlocked Vault, in memory only. Omnia's servers supply sealed data and short-lived download links; everything is
 * opened here. [lock] wipes the key and any opened copies.
 */
class VaultSession(private val api: OmniaApi, private val memberId: String, private val cacheDir: File) {

    data class Entry(val id: String, val info: VaultCrypto.FileInfo?, val chunks: Int, val sealedBytes: Long, val createdAt: Long)

    enum class UnlockError { WRONG, NOT_SET_UP, NETWORK }

    private var key: ByteArray? = null
    private var setup: OmniaApi.VaultSetup? = null
    val unlocked: Boolean get() = key != null

    /** Has the member made a Vault (on the website)? */
    suspend fun load(): Boolean {
        setup = api.vault().first
        return setup != null
    }

    val hasRecovery: Boolean get() = setup?.wrappedRecovery != null

    /** Passphrase (format 3: unwrap the Vault key; format 2: the derived key is the file key, checked first). */
    suspend fun unlockWithPassphrase(passphrase: String): UnlockError? = withContext(Dispatchers.Default) {
        val s = setup ?: return@withContext UnlockError.NOT_SET_UP
        if (passphrase.length < VaultCrypto.MIN_PASSPHRASE_CHARS) return@withContext UnlockError.WRONG
        val derived = VaultCrypto.passphraseKey(passphrase, VaultCrypto.fromBase64(s.salt), s.iterations)
        try {
            key = if (s.wrappedPassphrase != null) {
                VaultCrypto.unwrapVaultKey(derived, s.wrappedPassphrase, memberId, VaultCrypto.Slot.PASSPHRASE).also { derived.fill(0) }
            } else {
                if (!VaultCrypto.verifyKeyCheck(derived, s.keyCheck, memberId)) return@withContext UnlockError.WRONG
                derived
            }
            null
        } catch (e: VaultException) {
            UnlockError.WRONG
        }
    }

    suspend fun unlockWithRecoveryCode(code: String): UnlockError? = withContext(Dispatchers.Default) {
        val s = setup ?: return@withContext UnlockError.NOT_SET_UP
        val wrapped = s.wrappedRecovery ?: return@withContext UnlockError.WRONG
        try {
            val unlock = VaultCrypto.recoveryKey(code, VaultCrypto.fromBase64(s.salt))
            key = VaultCrypto.unwrapVaultKey(unlock, wrapped, memberId, VaultCrypto.Slot.RECOVERY)
            unlock.fill(0)
            null
        } catch (e: VaultException) {
            UnlockError.WRONG
        }
    }

    /** Ready files, newest first, with names opened locally (null if a file's info can't be opened). */
    suspend fun list(): List<Entry> {
        val k = key ?: return emptyList()
        return api.vault().second.filter { it.ready }.map { f ->
            val info = try {
                VaultCrypto.decryptInfo(k, f.info, f.id)
            } catch (e: VaultException) {
                null
            }
            Entry(f.id, info, f.chunks, f.sealedBytes, f.createdAt)
        }
    }

    /**
     * Downloads and opens a file into the app's private cache (one chunk in memory at a time). The copy is deleted by
     * [lock]. Each chunk is authenticated, and the last one must be sealed as last, so a cut-short file fails.
     */
    suspend fun open(entry: Entry, onProgress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        val k = key ?: throw VaultException("locked")
        val dir = File(cacheDir, OPENED_DIR).apply { mkdirs() }
        val safeName = (entry.info?.name ?: entry.id).replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").take(120).ifBlank { entry.id }
        val out = File(dir, "${entry.id}-$safeName")
        val part = File(dir, "${entry.id}.part")
        try {
            part.outputStream().use { stream ->
                var index = 0
                while (index < entry.chunks) {
                    val batch = minOf(URL_BATCH, entry.chunks - index)
                    val urls = api.downloadUrls(entry.id, index, batch)
                    for (url in urls) {
                        val sealed = api.fetchBytes(url, VaultCrypto.CHUNK_BYTES + SEAL_OVERHEAD)
                        val plain = VaultCrypto.decryptChunk(k, sealed, VaultCrypto.chunkKey(memberId, entry.id, index), last = index == entry.chunks - 1)
                        stream.write(plain)
                        index++
                        onProgress(index.toFloat() / entry.chunks)
                    }
                }
            }
            if (!part.renameTo(out)) throw VaultException("couldn't save the opened file")
            out
        } finally {
            part.delete()
        }
    }

    /**
     * A file the member picked to add: its name, type and exact size, and a way to read it from the start. [release]
     * is called once the file is no longer needed (added, failed, skipped), e.g. to give back read access to a shared file.
     */
    class UploadSource(
        val name: String,
        val type: String,
        val size: Long,
        val release: () -> Unit = {},
        val open: () -> InputStream?,
    )

    /** A copy of the Vault key for a batch of uploads, which wipes it when done (null while locked). */
    internal fun keyCopy(): ByteArray? = key?.copyOf()

    /** Gives up an unfinished upload (used to clean up uploads the app couldn't finish). */
    suspend fun abandon(fileId: String) = api.abandonVaultFile(fileId)

    /**
     * Seals and uploads one file (D-050) with [key] and [sealer] (the batch's own; locking the screen doesn't change
     * them). Zero-knowledge: the name, type and contents are sealed here; Omnia only receives ciphertext and sizes, and
     * the chunks go straight to storage through short-lived links. One chunk (8 MiB) is in memory at a time, and the
     * read buffer is zeroed at the end. If anything fails or the upload is cancelled (also while it is being started),
     * the unfinished file is removed again, so nothing half-uploaded stays in the Vault. The file id is remembered in
     * [pending] until the file is finished or removed, so an upload cut off by the app being killed is removed later.
     */
    suspend fun upload(
        src: UploadSource,
        key: ByteArray,
        sealer: VaultCrypto.ChunkSealer,
        pending: PendingIds,
        onWaiting: (Boolean) -> Unit = {},
        onProgress: (Float) -> Unit,
    ): Unit = withContext(Dispatchers.IO) {
        if (src.size < 0) throw VaultException("unknown size")
        if (src.size > VaultCrypto.MAX_FILE_BYTES) throw UploadTooLarge()
        val fileId = VaultCrypto.newFileId()
        val chunks = VaultCrypto.chunkCount(src.size)
        val info = VaultCrypto.encryptInfo(key, VaultCrypto.FileInfo(src.name.take(MAX_NAME_CHARS), src.type, src.size), fileId)
        pending.add(fileId)
        var refused = false // Omnia refused to start it: nothing was created, nothing to remove
        var finished = false
        val buf = ByteArray(VaultCrypto.CHUNK_BYTES)
        try {
            try {
                whenNotBusy(onWaiting) { api.startVaultFile(fileId, info, chunks, VaultCrypto.sealedBytes(src.size)) }
            } catch (e: OmniaApi.HttpException) {
                refused = true
                throw e
            }
            val input = src.open() ?: throw IOException("can't read the file")
            input.use {
                var index = 0
                while (index < chunks) {
                    val urls = whenNotBusy(onWaiting) { api.uploadUrls(fileId, index, minOf(UPLOAD_BATCH, chunks - index)) }
                    for (url in urls) {
                        val want = VaultCrypto.sealedChunkBytes(src.size, index) - VaultCrypto.SEAL_OVERHEAD
                        if (readFully(input, buf, want) != want) throw VaultException("the file got shorter while uploading")
                        val last = index == chunks - 1
                        val sealed = sealer.seal(buf, want, VaultCrypto.chunkKey(memberId, fileId, index), last)
                        putChunk(fileId, index, url, sealed, onWaiting)
                        index++
                        onProgress(index.toFloat() / chunks)
                    }
                }
                if (input.read() != -1) throw VaultException("the file got longer while uploading")
            }
            // Not cancellable: a Cancel landing here waits for Omnia's answer instead of leaving it unknown whether
            // the file was added (security review 9, L1b). The batch is then reported as cancelled, and the list,
            // refreshed afterwards, shows the file if it was added.
            withContext(NonCancellable) { api.completeVaultFile(fileId) }
            finished = true
            pending.remove(fileId)
        } finally {
            buf.fill(0)
            if (!finished) {
                // A failed or cancelled file ends the whole batch, so the key isn't needed any more: wipe it now,
                // before the removal request below, which can itself wait up to 20 s on a bad link (security review 9, M1).
                key.fill(0)
                Timber.d("Vault upload: key copy wiped (file not finished)")
            }
            if (refused) {
                pending.remove(fileId)
            } else if (!finished) {
                withContext(NonCancellable) {
                    try {
                        api.abandonVaultFile(fileId)
                        pending.remove(fileId)
                    } catch (e: OmniaApi.HttpException) {
                        // Nothing to remove (e.g. 404): forget it. Signed out or busy: keep it for the next cleanup.
                        if (e.status in 400..499 && e.status != 401 && e.status != 429) pending.remove(fileId)
                        Timber.w("Vault upload: couldn't remove the unfinished file (%s)", logReason(e))
                    } catch (e: IOException) {
                        Timber.w("Vault upload: couldn't remove the unfinished file yet (%s)", logReason(e))
                    }
                }
            }
        }
    }

    /** One chunk, with up to 3 tries; a retry gets a fresh link (links last 15 minutes). */
    private suspend fun putChunk(fileId: String, index: Int, firstUrl: String, sealed: ByteArray, onWaiting: (Boolean) -> Unit) {
        var url = firstUrl
        var attempt = 0
        while (true) {
            try {
                api.putBytes(url, sealed)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                if (++attempt >= PUT_TRIES) throw e
                Timber.w("Vault upload: chunk %d failed (%s), retrying", index, logReason(e))
                delay(attempt * RETRY_DELAY_MS)
                url = whenNotBusy(onWaiting) { api.uploadUrls(fileId, index, 1) }.firstOrNull() ?: throw e
            }
        }
    }

    /**
     * Omnia limits how fast an account can start files and ask for links (429, D-050). Waits and tries again (after
     * 30 s, 60 s and 120 s) before giving up; the screen then says to wait a few minutes. Files go one at a time, so the
     * app never has more than one unfinished upload.
     */
    private suspend fun <T> whenNotBusy(onWaiting: (Boolean) -> Unit, block: suspend () -> T): T =
        retryWhileBusy(BUSY_TRIES, BUSY_FIRST_WAIT_MS, { delay(it) }, onWaiting, block)

    private fun readFully(input: InputStream, buf: ByteArray, want: Int): Int {
        var got = 0
        while (got < want) {
            val n = input.read(buf, got, want - got)
            if (n < 0) break
            got += n
        }
        return got
    }

    class UploadTooLarge : IOException("larger than 20 GiB")

    fun lock() {
        key?.fill(0)
        key = null
        File(cacheDir, OPENED_DIR).deleteRecursively()
    }

    companion object {
        const val OPENED_DIR = "vault-opened"
        private const val URL_BATCH = 32
        private const val SEAL_OVERHEAD = VaultCrypto.SEAL_OVERHEAD
        /** Few links per batch, so a slow phone connection doesn't outlast them (15 minutes). */
        private const val UPLOAD_BATCH = 4
        private const val PUT_TRIES = 3
        private const val RETRY_DELAY_MS = 2_000L
        private const val MAX_NAME_CHARS = 255
        private const val BUSY_TRIES = 4
        private const val BUSY_FIRST_WAIT_MS = 30_000L
    }
}

/**
 * Runs [block]; while Omnia answers 429 (too many at once), waits [firstWaitMs], then twice as long each time, up to
 * [tries] attempts in all. [onWaiting] is told when a wait starts (true) and when a later attempt gets through (false).
 */
internal suspend fun <T> retryWhileBusy(
    tries: Int,
    firstWaitMs: Long,
    sleep: suspend (Long) -> Unit,
    onWaiting: (Boolean) -> Unit,
    block: suspend () -> T,
): T {
    var wait = firstWaitMs
    var waited = false
    repeat(tries - 1) {
        try {
            return block().also { if (waited) onWaiting(false) }
        } catch (e: OmniaApi.HttpException) {
            if (e.status != 429) throw e
            Timber.w("Vault upload: Omnia says too many at once, waiting %d s", wait / 1000)
        }
        waited = true
        onWaiting(true)
        sleep(wait)
        wait *= 2
    }
    return block().also { if (waited) onWaiting(false) }
}

/**
 * What to log about an upload error: the HTTP status, or only the error's type. Never its message, which for file and
 * network errors can carry a file's address (folder and name) or a storage link (security review 9, L4).
 */
internal fun logReason(e: Throwable): String = when (e) {
    is OmniaApi.HttpException -> "HTTP ${e.status}${e.code?.let { " $it" }.orEmpty()}"
    else -> e.javaClass.simpleName
}
