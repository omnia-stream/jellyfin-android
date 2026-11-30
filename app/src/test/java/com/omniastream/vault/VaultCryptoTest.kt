/*
 * Omnia additions.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See the licence file at the root of this repository.
 */
package com.omniastream.vault

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64

/** Checks the Kotlin Vault code against vectors made by Omnia's reference implementation (tools/vault-vectors.mjs). */
class VaultCryptoTest : FunSpec({
    val v = Json.parseToJsonElement(
        requireNotNull(javaClass.getResource("/omnia/vault-vectors.json")).readText(),
    ).jsonObject
    fun JsonObject.s(k: String) = getValue(k).jsonPrimitive.content
    val memberId = v.s("memberId")
    val salt = VaultCrypto.fromBase64(v.s("salt"))
    val iterations = v.getValue("iterations").jsonPrimitive.int
    val fileId = v.s("fileId")
    val keys = v.getValue("chunkKeys").jsonArray.map { it.jsonPrimitive.content }
    val plain = v.getValue("plaintextChunks").jsonArray.map { VaultCrypto.fromBase64(it.jsonPrimitive.content) }
    val f3 = v.getValue("format3").jsonObject
    val f2 = v.getValue("format2").jsonObject
    val passKey by lazy { VaultCrypto.passphraseKey(v.s("passphrase"), salt, iterations) }

    test("format 3: the passphrase unwraps the Vault key") {
        val raw = VaultCrypto.unwrapVaultKey(passKey, f3.s("wrappedPassphrase"), memberId, VaultCrypto.Slot.PASSPHRASE)
        Base64.getEncoder().encodeToString(raw) shouldBe f3.s("vaultKey")
    }

    test("format 3: the recovery code unwraps it too, even typed sloppily") {
        for (code in listOf(f3.s("recoveryCode"), f3.s("recoveryCodeTyped"))) {
            val raw = VaultCrypto.unwrapVaultKey(VaultCrypto.recoveryKey(code, salt), f3.s("wrappedRecovery"), memberId, VaultCrypto.Slot.RECOVERY)
            Base64.getEncoder().encodeToString(raw) shouldBe f3.s("vaultKey")
        }
    }

    test("format 3: file info and chunks open with the Vault key") {
        val key = VaultCrypto.fromBase64(f3.s("vaultKey"))
        VaultCrypto.decryptInfo(key, f3.s("info"), fileId) shouldBe VaultCrypto.FileInfo("Notes – 2026.txt", "text/plain", (plain[0].size + plain[1].size).toLong())
        val chunks = f3.getValue("chunks").jsonArray.map { VaultCrypto.fromBase64(it.jsonPrimitive.content) }
        VaultCrypto.decryptChunk(key, chunks[0], keys[0], last = false) shouldBe plain[0]
        VaultCrypto.decryptChunk(key, chunks[1], keys[1], last = true) shouldBe plain[1]
        VaultCrypto.chunkKey(memberId, fileId, 1) shouldBe keys[1]
    }

    test("format 3: wrong passphrase, wrong slot, wrong member and swapped or truncated chunks all fail") {
        val wrong = VaultCrypto.passphraseKey("not the right passphrase", salt, iterations)
        shouldThrow<VaultException> { VaultCrypto.unwrapVaultKey(wrong, f3.s("wrappedPassphrase"), memberId, VaultCrypto.Slot.PASSPHRASE) }
        shouldThrow<VaultException> { VaultCrypto.unwrapVaultKey(passKey, f3.s("wrappedPassphrase"), memberId, VaultCrypto.Slot.RECOVERY) }
        shouldThrow<VaultException> { VaultCrypto.unwrapVaultKey(passKey, f3.s("wrappedPassphrase"), "m-someoneelse1", VaultCrypto.Slot.PASSPHRASE) }
        val key = VaultCrypto.fromBase64(f3.s("vaultKey"))
        val chunks = f3.getValue("chunks").jsonArray.map { VaultCrypto.fromBase64(it.jsonPrimitive.content) }
        shouldThrow<VaultException> { VaultCrypto.decryptChunk(key, chunks[0], keys[1], last = false) } // moved
        shouldThrow<VaultException> { VaultCrypto.decryptChunk(key, chunks[0], keys[0], last = true) } // cut short
        val tampered = chunks[1].copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        shouldThrow<VaultException> { VaultCrypto.decryptChunk(key, tampered, keys[1], last = true) }
        shouldThrow<VaultException> { VaultCrypto.decryptInfo(key, f3.s("info"), "v-otherfile000000") }
    }

    test("format 2: key check and files open with the passphrase-derived key") {
        VaultCrypto.verifyKeyCheck(passKey, f2.s("keyCheck"), memberId) shouldBe true
        VaultCrypto.verifyKeyCheck(VaultCrypto.passphraseKey("not the right passphrase", salt, iterations), f2.s("keyCheck"), memberId) shouldBe false
        VaultCrypto.decryptInfo(passKey, f2.s("info"), fileId).name shouldBe "Notes – 2026.txt"
        val chunks = f2.getValue("chunks").jsonArray.map { VaultCrypto.fromBase64(it.jsonPrimitive.content) }
        VaultCrypto.decryptChunk(passKey, chunks[1], keys[1], last = true) shouldBe plain[1]
    }

    test("chunks sealed here open here, and each seal uses a fresh IV") {
        val key = ByteArray(32) { it.toByte() }
        val a = VaultCrypto.encryptChunk(key, plain[0], keys[0], last = true)
        val b = VaultCrypto.encryptChunk(key, plain[0], keys[0], last = true)
        a shouldNotBe b
        VaultCrypto.decryptChunk(key, a, keys[0], last = true) shouldBe plain[0]
    }

    test("recovery codes: junk is refused; HKDF matches RFC 5869 test case 1") {
        VaultCrypto.parseRecoveryCode("too short") shouldBe null
        VaultCrypto.parseRecoveryCode("U".repeat(52)) shouldBe null
        shouldThrow<VaultException> { VaultCrypto.recoveryKey("nope", salt) }
        val okm = VaultCrypto.hkdfSha256(
            ByteArray(22) { 0x0b },
            ByteArray(13) { it.toByte() },
            ByteArray(10) { (0xf0 + it).toByte() },
            42,
        )
        okm.joinToString("") { "%02x".format(it) } shouldBe
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"
    }

    test("passphrase rules match the website") {
        shouldThrow<IllegalArgumentException> { VaultCrypto.passphraseKey("short", salt, iterations) }
        shouldThrow<IllegalArgumentException> { VaultCrypto.passphraseKey("long enough passphrase", salt, 1000) }
    }

    test("uploads: file info is sealed as the website seals it, and opens again") {
        val key = VaultCrypto.fromBase64(f3.s("vaultKey"))
        val info = VaultCrypto.FileInfo("a\"b é\n.txt", "text/plain", 5)
        // Same text as the website's JSON.stringify({ name, type, size }).
        VaultJson.infoJson(info) shouldBe """{"name":"a\"b é\n.txt","type":"text/plain","size":5}"""
        val sealed = VaultCrypto.encryptInfo(key, info, "v-abc")
        VaultCrypto.decryptInfo(key, sealed, "v-abc") shouldBe info
        shouldThrow<VaultException> { VaultCrypto.decryptInfo(key, sealed, "v-other") }
    }

    test("uploads: chunk counts and sealed sizes match the website") {
        val mib8 = VaultCrypto.CHUNK_BYTES.toLong()
        VaultCrypto.chunkCount(0) shouldBe 1
        VaultCrypto.sealedChunkBytes(0, 0) shouldBe 29
        VaultCrypto.chunkCount(mib8) shouldBe 1
        VaultCrypto.sealedBytes(mib8) shouldBe mib8 + 29
        VaultCrypto.chunkCount(mib8 + 1) shouldBe 2
        VaultCrypto.sealedChunkBytes(mib8 + 1, 0) shouldBe (mib8 + 29).toInt()
        VaultCrypto.sealedChunkBytes(mib8 + 1, 1) shouldBe 30
        VaultCrypto.sealedBytes(3 * mib8 + 100) shouldBe 3 * (mib8 + 29) + 129
        VaultCrypto.chunkCount(VaultCrypto.MAX_FILE_BYTES) shouldBe 2560
        shouldThrow<IllegalArgumentException> { VaultCrypto.sealedChunkBytes(10, 1) }
    }

    test("uploads: a sealed chunk opens with the reference rules (bound to its place and to last)") {
        val key = VaultCrypto.fromBase64(f3.s("vaultKey"))
        val sealed = VaultCrypto.encryptChunk(key, plain[0], keys[0], last = true)
        sealed.size shouldBe plain[0].size + VaultCrypto.SEAL_OVERHEAD
        VaultCrypto.decryptChunk(key, sealed, keys[0], last = true) shouldBe plain[0]
        shouldThrow<VaultException> { VaultCrypto.decryptChunk(key, sealed, keys[0], last = false) }
    }

    test("uploads: new file ids look like the website's") {
        val ids = (1..200).map { VaultCrypto.newFileId() }
        ids.all { Regex("^v-[0-9a-hjkmnp-tv-z]{16}$").matches(it) } shouldBe true
        ids.toSet().size shouldBe ids.size
    }
})
