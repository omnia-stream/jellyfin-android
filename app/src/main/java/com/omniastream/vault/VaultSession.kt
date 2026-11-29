/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream.vault

import com.omniastream.api.OmniaApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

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

    fun lock() {
        key?.fill(0)
        key = null
        File(cacheDir, OPENED_DIR).deleteRecursively()
    }

    companion object {
        const val OPENED_DIR = "vault-opened"
        private const val URL_BATCH = 32
        private const val SEAL_OVERHEAD = 29
    }
}
