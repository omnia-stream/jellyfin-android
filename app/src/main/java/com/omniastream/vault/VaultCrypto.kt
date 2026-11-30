/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 *
 * This program is free software; you can redistribute it and/or modify it under the terms of the GNU General Public
 * License as published by the Free Software Foundation; either version 2 of the License, or (at your option) any
 * later version. See LICENSE.md.
 */
package com.omniastream.vault

import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.text.Normalizer
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Omnia's Vault format, opened on the member's device only (zero-knowledge: the passphrase, keys and contents never
 * leave the phone). A clean reimplementation of the published format described in OMNIA.md; compatibility is
 * checked against test vectors produced by Omnia's reference implementation.
 *
 * Envelope: [version (1 byte)] [IV (12 bytes)] [AES-256-GCM ciphertext + 16-byte tag].
 * Every envelope binds "additional data" saying where it belongs, so pieces can't be swapped or cut short.
 */
object VaultCrypto {
    const val SALT_BYTES = 16
    const val IV_BYTES = 12
    const val TAG_BYTES = 16
    const val KEY_BYTES = 32
    const val CHUNK_BYTES = 8 * 1024 * 1024
    const val MIN_ITERATIONS = 100_000
    const val MIN_PASSPHRASE_CHARS = 12
    private const val HEADER_BYTES = 1 + IV_BYTES
    const val SEAL_OVERHEAD = HEADER_BYTES + TAG_BYTES
    /** Largest file the server accepts (20 GiB, D-050). */
    const val MAX_FILE_BYTES = 20L * 1024 * 1024 * 1024
    private const val FILE_ID_ALPHABET = "0123456789abcdefghjkmnpqrstvwxyz"
    private const val FORMAT_CHUNKS = 2
    private const val FORMAT_WRAP = 3
    private const val RECOVERY_CHARS = 52
    private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    private val random = SecureRandom()

    enum class Slot(val id: String) { PASSPHRASE("passphrase"), RECOVERY("recovery") }

    /** PBKDF2-HMAC-SHA-256 over the NFC-normalised passphrase → a 256-bit AES key (the passphrase unlock key). */
    fun passphraseKey(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        require(passphrase.length >= MIN_PASSPHRASE_CHARS) { "passphrase must be at least $MIN_PASSPHRASE_CHARS characters" }
        require(salt.size == SALT_BYTES) { "salt must be $SALT_BYTES bytes" }
        require(iterations >= MIN_ITERATIONS) { "iterations must be at least $MIN_ITERATIONS" }
        // Java's PBKDF2 takes chars and encodes them as UTF-8, matching the reference (UTF-8 of the NFC string).
        val chars = Normalizer.normalize(passphrase, Normalizer.Form.NFC).toCharArray()
        val spec = PBEKeySpec(chars, salt, iterations, KEY_BYTES * 8)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
            chars.fill('\u0000')
        }
    }

    /** Recovery code (Crockford base32, 256 bits) → HKDF-SHA-256(salt = member salt, info "omnia-vault-recovery-v3"). */
    fun recoveryKey(code: String, salt: ByteArray): ByteArray {
        val bytes = parseRecoveryCode(code) ?: throw VaultException("that doesn't look like a recovery code")
        require(salt.size == SALT_BYTES) { "salt must be $SALT_BYTES bytes" }
        return hkdfSha256(bytes, salt, "omnia-vault-recovery-v3".toByteArray(), KEY_BYTES)
    }

    /** Reads a recovery code as typed: any case, spaces or dashes; O, I and L read as 0, 1 and 1. Null if it can't be one. */
    fun parseRecoveryCode(text: String): ByteArray? {
        val clean = text.uppercase().replace(Regex("[\\s-]"), "").replace('O', '0').replace('I', '1').replace('L', '1')
        if (clean.length != RECOVERY_CHARS) return null
        val out = ByteArray(KEY_BYTES)
        var bits = 0
        var value = 0
        var n = 0
        for (ch in clean) {
            val v = CROCKFORD.indexOf(ch)
            if (v < 0) return null
            value = (value shl 5) or v
            bits += 5
            if (bits >= 8) {
                if (n < KEY_BYTES) out[n++] = ((value ushr (bits - 8)) and 0xFF).toByte()
                bits -= 8
            }
            value = value and ((1 shl bits) - 1)
        }
        return if (n == KEY_BYTES) out else null
    }

    /** Format 3: opens the wrapped Vault key with an unlock key. Throws VaultException on a wrong passphrase/code or tampering. */
    fun unwrapVaultKey(unlockKey: ByteArray, wrappedB64: String, memberId: String, slot: Slot): ByteArray {
        val raw = open(unlockKey, fromBase64(wrappedB64), "omnia-vault-wrap-v3:$memberId:${slot.id}".toByteArray(), FORMAT_WRAP)
        if (raw.size != KEY_BYTES) throw VaultException("wrapped key has the wrong length")
        return raw
    }

    /** Format 2: true if the passphrase-derived key is right (tells a typo apart from a damaged file). */
    fun verifyKeyCheck(key: ByteArray, checkB64: String, memberId: String): Boolean = try {
        String(open(key, fromBase64(checkB64), "omnia-vault-check-v1:$memberId".toByteArray(), FORMAT_CHUNKS)) == "omnia-vault-ok"
    } catch (e: VaultException) {
        false
    }

    data class FileInfo(val name: String, val type: String, val size: Long)

    /** The sealed name, type and size of a Vault file. */
    fun decryptInfo(key: ByteArray, sealedB64: String, fileId: String): FileInfo {
        val json = String(open(key, fromBase64(sealedB64), "omnia-vault-info-v1:$fileId".toByteArray(), FORMAT_CHUNKS))
        return VaultJson.parseInfo(json) ?: throw VaultException("file info is malformed")
    }

    /** Seals a file's name, type and size, bound to its id (the same JSON the website seals). */
    fun encryptInfo(key: ByteArray, info: FileInfo, fileId: String): String {
        val json = VaultJson.infoJson(info)
        return Base64.getEncoder().encodeToString(seal(key, json.toByteArray(), "omnia-vault-info-v1:$fileId".toByteArray(), FORMAT_CHUNKS))
    }

    /** Number of chunks for a file of `size` bytes (an empty file still has one, empty, chunk). */
    fun chunkCount(size: Long): Int {
        require(size >= 0) { "size must not be negative" }
        return maxOf(1L, (size + CHUNK_BYTES - 1) / CHUNK_BYTES).toInt()
    }

    /** Size of chunk `index` once sealed: plaintext + 1-byte version + 12-byte IV + 16-byte tag. */
    fun sealedChunkBytes(size: Long, index: Int): Int {
        val count = chunkCount(size)
        require(index in 0 until count) { "chunk index out of range" }
        val plain = if (index < count - 1) CHUNK_BYTES.toLong() else size - CHUNK_BYTES.toLong() * (count - 1)
        return (plain + SEAL_OVERHEAD).toInt()
    }

    /** Total sealed size of a file of `size` bytes (what the server checks the upload against). */
    fun sealedBytes(size: Long): Long = (0 until chunkCount(size)).sumOf { sealedChunkBytes(size, it).toLong() }

    /** A new Vault file id: "v-" + 16 random characters (the website's alphabet). */
    fun newFileId(): String {
        val bytes = ByteArray(16).also(random::nextBytes)
        return "v-" + bytes.joinToString("") { FILE_ID_ALPHABET[(it.toInt() and 0xFF) % 32].toString() }
    }

    /** Opens one chunk. `objectKey` is the chunk's storage key; `last` must be true only for the final chunk. */
    fun decryptChunk(key: ByteArray, envelope: ByteArray, objectKey: String, last: Boolean): ByteArray =
        open(key, envelope, chunkAad(objectKey, last), FORMAT_CHUNKS)

    /** Seals one chunk for upload. `last` must be true only for the final chunk. */
    fun encryptChunk(key: ByteArray, plaintext: ByteArray, objectKey: String, last: Boolean): ByteArray {
        require(plaintext.size <= CHUNK_BYTES) { "chunk larger than $CHUNK_BYTES bytes" }
        return seal(key, plaintext, chunkAad(objectKey, last), FORMAT_CHUNKS)
    }

    /**
     * Seals chunks for one batch of uploads with one key object and one cipher (security review 9, L3): fewer copies
     * of the key wait for garbage collection than a new one per chunk (about 2,560 for a 20 GiB file). A fresh random
     * IV every chunk, as in [encryptChunk], whose output this matches. Seals straight from the read buffer, so no
     * extra plaintext copy is made.
     */
    class ChunkSealer(key: ByteArray) {
        init {
            require(key.size == KEY_BYTES) { "key must be $KEY_BYTES bytes" }
        }

        private val spec = SecretKeySpec(key, "AES")
        private val cipher = Cipher.getInstance("AES/GCM/NoPadding")

        @Synchronized
        fun seal(plaintext: ByteArray, length: Int, objectKey: String, last: Boolean): ByteArray {
            require(length in 0..minOf(CHUNK_BYTES, plaintext.size)) { "bad chunk length" }
            val out = ByteArray(HEADER_BYTES + length + TAG_BYTES)
            out[0] = FORMAT_CHUNKS.toByte()
            val iv = ByteArray(IV_BYTES).also(random::nextBytes)
            iv.copyInto(out, 1)
            cipher.init(Cipher.ENCRYPT_MODE, spec, GCMParameterSpec(TAG_BYTES * 8, iv))
            cipher.updateAAD(chunkAad(objectKey, last))
            val n = cipher.doFinal(plaintext, 0, length, out, HEADER_BYTES)
            check(n == length + TAG_BYTES)
            return out
        }
    }

    /** Storage key of chunk `index` of a Vault file. */
    fun chunkKey(memberId: String, fileId: String, index: Int) = "members/$memberId/vault/$fileId/$index"

    fun fromBase64(text: String): ByteArray = try {
        Base64.getDecoder().decode(text)
    } catch (e: IllegalArgumentException) {
        throw VaultException("not valid base64")
    }

    private fun chunkAad(objectKey: String, last: Boolean) = "omnia-vault-v2:$objectKey:${if (last) "last" else "more"}".toByteArray()

    private fun seal(key: ByteArray, plaintext: ByteArray, aad: ByteArray, version: Int): ByteArray {
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, iv))
        cipher.updateAAD(aad)
        val ct = cipher.doFinal(plaintext)
        return byteArrayOf(version.toByte()) + iv + ct
    }

    private fun open(key: ByteArray, envelope: ByteArray, aad: ByteArray, version: Int): ByteArray {
        if (key.size != KEY_BYTES) throw VaultException("key must be $KEY_BYTES bytes")
        if (envelope.size < HEADER_BYTES + TAG_BYTES) throw VaultException("envelope too short")
        if (envelope[0].toInt() != version) throw VaultException("unsupported envelope version ${envelope[0]}")
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, envelope, 1, IV_BYTES))
            cipher.updateAAD(aad)
            cipher.doFinal(envelope, HEADER_BYTES, envelope.size - HEADER_BYTES)
        } catch (e: GeneralSecurityException) {
            throw VaultException("decryption failed (wrong passphrase, wrong file, or tampered data)")
        }
    }

    /** HKDF (RFC 5869) with HMAC-SHA-256. */
    internal fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(length)
        var t = ByteArray(0)
        var pos = 0
        var counter = 1
        while (pos < length) {
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val n = minOf(t.size, length - pos)
            System.arraycopy(t, 0, out, pos, n)
            pos += n
            counter++
        }
        return out
    }
}

class VaultException(message: String) : Exception(message)
