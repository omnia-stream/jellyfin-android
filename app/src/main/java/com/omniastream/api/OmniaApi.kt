/*
 * Omnia additions (shared by jellyfin-android and jellyfin-androidtv; keep the copies identical).
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See the LICENSE file at the root of this repository.
 */
package com.omniastream.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Omnia's app API (the website's /api/app routes and the few member routes a device token may use).
 * The app never handles money: no billing routes exist for device tokens (Google Play Payments policy).
 */
class OmniaApi(private val baseUrl: String, private val token: () -> String?) {

    class HttpException(val status: Int, val code: String?) : IOException("HTTP $status ${code.orEmpty()}")

    data class Pairing(val userCode: String, val pollSecret: String, val expiresInS: Int, val intervalS: Int)

    sealed class PollResult {
        object Pending : PollResult()
        object Expired : PollResult()
        data class Approved(val deviceToken: String, val memberId: String) : PollResult()
    }

    data class Me(val memberId: String, val email: String, val serverAddress: String?, val hasVault: Boolean)

    data class VaultSetup(
        val salt: String,
        val iterations: Int,
        val keyCheck: String,
        val wrappedPassphrase: String?,
        val wrappedRecovery: String?,
    )

    data class VaultFile(val id: String, val info: String, val sealedBytes: Long, val chunks: Int, val ready: Boolean, val createdAt: Long)

    /** Where the member approves a code (opened in the browser, or typed on a phone for a TV). */
    fun linkUrl(userCode: String? = null): String =
        "${baseUrl.trimEnd('/')}/link" + (userCode?.let { "?code=" + it.replace("-", "") } ?: "")

    suspend fun startPairing(deviceName: String): Pairing {
        val o = request("POST", "/api/app/pair/start", buildJsonObject { put("deviceName", deviceName) }, auth = false).jsonObject
        return Pairing(o.str("userCode"), o.str("pollSecret"), o.int("expiresIn"), o.int("interval"))
    }

    suspend fun poll(pollSecret: String): PollResult {
        val o = request("POST", "/api/app/pair/poll", buildJsonObject { put("pollSecret", pollSecret) }, auth = false).jsonObject
        return when (o.str("status")) {
            "pending" -> PollResult.Pending
            "approved" -> PollResult.Approved(o.str("deviceToken"), o.str("memberId"))
            else -> PollResult.Expired
        }
    }

    suspend fun me(): Me {
        val o = request("GET", "/api/app/me").jsonObject
        val server = o["server"] as? JsonObject
        return Me(o.str("memberId"), o.str("email"), server?.get("address")?.jsonPrimitive?.contentOrNull, o["vault"]?.jsonPrimitive?.booleanOrNull == true)
    }

    /** Approves a Quick Connect code on the member's own Jellyfin server (the same job the website runs, D-018). */
    suspend fun approveQuickConnect(code: String): String =
        request("POST", "/api/server/quick-connect", buildJsonObject { put("code", code) }).jsonObject.str("jobId")

    suspend fun signOut() {
        request("POST", "/api/app/signout", buildJsonObject { })
    }

    suspend fun vault(): Pair<VaultSetup?, List<VaultFile>> {
        val o = request("GET", "/api/vault").jsonObject
        val s = o["setup"] as? JsonObject
        val setup = s?.let {
            VaultSetup(it.str("salt"), it.int("iterations"), it.str("keyCheck"), it.strOrNull("wrappedPassphrase"), it.strOrNull("wrappedRecovery"))
        }
        val files = o["files"]?.jsonArray.orEmpty().map { e ->
            val f = e.jsonObject
            VaultFile(f.str("id"), f.str("info"), f.long("sealedBytes"), f.int("chunks"), f.str("status") == "ready", f.long("createdAt"))
        }
        return setup to files
    }

    /** Short-lived download links for chunks [from, from + count) of a ready Vault file (at most 32 per call). */
    suspend fun downloadUrls(fileId: String, from: Int, count: Int): List<String> = chunkUrls(fileId, from, count, "GET")

    /**
     * Starts a Vault upload (D-050). Everything sent is sealed on the phone: the file info is ciphertext, and the
     * server only learns the number of chunks and their total sealed size.
     */
    suspend fun startVaultFile(fileId: String, sealedInfo: String, chunks: Int, sealedBytes: Long) {
        val body = buildJsonObject {
            put("fileId", fileId)
            put("info", sealedInfo)
            put("chunks", chunks)
            put("sealedBytes", sealedBytes)
        }
        request("POST", "/api/vault/files", body)
    }

    /** Short-lived upload links for chunks [from, from + count) (at most 32 per call). Each link fixes its chunk's exact size. */
    suspend fun uploadUrls(fileId: String, from: Int, count: Int): List<String> = chunkUrls(fileId, from, count, "PUT")

    /** Marks an upload finished once every chunk is stored. 409 "incomplete" if a chunk is missing. */
    suspend fun completeVaultFile(fileId: String) {
        request("POST", "/api/vault/files/$fileId/complete", buildJsonObject { })
    }

    /** Gives up an unfinished upload (the app can't delete finished files; that is website-only). */
    suspend fun abandonVaultFile(fileId: String) {
        request("DELETE", "/api/vault/files/$fileId")
    }

    private suspend fun chunkUrls(fileId: String, from: Int, count: Int, method: String): List<String> {
        val body = buildJsonObject {
            put("from", from)
            put("count", count)
            put("method", method)
        }
        return request("POST", "/api/vault/files/$fileId/urls", body).jsonObject["urls"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
    }

    /**
     * Uploads one sealed chunk straight to storage through a short-lived link (no Omnia token is sent to storage).
     *
     * A blocking socket write ignores coroutine cancellation and has no timeout of its own, so a guard closes the
     * connection as soon as the upload is cancelled (Lock, Cancel, sign-out), or when sending makes no progress for
     * [stallMs] (security review 9, M1). The caller then wipes the key without waiting on a dead link.
     */
    suspend fun putBytes(url: String, bytes: ByteArray, length: Int = bytes.size, stallMs: Long = STALL_MS) = withContext(Dispatchers.IO) {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "PUT"
        c.connectTimeout = TIMEOUT_MS
        c.readTimeout = UPLOAD_TIMEOUT_MS
        c.instanceFollowRedirects = false
        c.doOutput = true
        // The exact size is part of the link's signature, so it must go as a Content-Length, not chunked.
        c.setFixedLengthStreamingMode(length)
        val lastProgress = AtomicLong(System.nanoTime())
        val sending = AtomicBoolean(true)
        val stalled = AtomicBoolean(false)
        val guard = launch {
            try {
                while (true) {
                    delay(GUARD_TICK_MS)
                    if (sending.get() && System.nanoTime() - lastProgress.get() > stallMs * 1_000_000) {
                        stalled.set(true)
                        c.disconnect()
                        return@launch
                    }
                }
            } catch (e: CancellationException) {
                c.disconnect() // cancelled (or finished): closing unblocks a stuck write
                throw e
            }
        }
        try {
            c.outputStream.use { out ->
                var off = 0
                while (off < length) {
                    val n = minOf(WRITE_SLICE, length - off)
                    out.write(bytes, off, n)
                    off += n
                    lastProgress.set(System.nanoTime())
                }
            }
            sending.set(false) // waiting for storage's reply is covered by the read timeout
            val status = c.responseCode
            if (status !in 200..299) throw HttpException(status, null)
        } catch (e: IOException) {
            ensureActive() // cancelled: say so (the closed connection is only how the write was stopped)
            if (stalled.get()) throw IOException("upload made no progress for ${stallMs / 1000} s")
            throw e
        } finally {
            guard.cancel()
            c.disconnect()
        }
    }

    /** Fetches bytes from a short-lived storage link (no Omnia token is sent to storage). */
    suspend fun fetchBytes(url: String, maxBytes: Int): ByteArray = withContext(Dispatchers.IO) {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = TIMEOUT_MS
        c.readTimeout = TIMEOUT_MS
        try {
            if (c.responseCode != HttpURLConnection.HTTP_OK) throw HttpException(c.responseCode, null)
            c.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > maxBytes) throw IOException("chunk larger than expected")
                }
                out.toByteArray()
            }
        } finally {
            c.disconnect()
        }
    }

    private suspend fun request(method: String, path: String, body: JsonObject? = null, auth: Boolean = true): JsonElement =
        withContext(Dispatchers.IO) {
            val c = URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
            c.requestMethod = method
            c.connectTimeout = TIMEOUT_MS
            c.readTimeout = TIMEOUT_MS
            c.instanceFollowRedirects = false
            c.setRequestProperty("Accept", "application/json")
            if (auth) token()?.let { c.setRequestProperty("Authorization", "Bearer $it") }
            try {
                if (body != null) {
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    c.outputStream.use { it.write(body.toString().toByteArray()) }
                }
                val status = c.responseCode
                val text = (if (status < 400) c.inputStream else c.errorStream)?.use { it.readBytes().decodeToString() }.orEmpty()
                val json = runCatching { Json.parseToJsonElement(text) }.getOrNull()
                if (status !in 200..299) {
                    val code = ((json as? JsonObject)?.get("error") as? JsonPrimitive)?.contentOrNull
                        ?: ((json as? JsonObject)?.get("message") as? JsonPrimitive)?.contentOrNull
                    throw HttpException(status, code)
                }
                json ?: throw IOException("not JSON")
            } finally {
                c.disconnect()
            }
        }

    private fun JsonObject.str(k: String) = get(k)?.jsonPrimitive?.contentOrNull ?: throw IOException("missing $k")
    private fun JsonObject.strOrNull(k: String) = (get(k) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.int(k: String) = get(k)?.jsonPrimitive?.intOrNull ?: throw IOException("missing $k")
    private fun JsonObject.long(k: String) = get(k)?.jsonPrimitive?.longOrNull ?: throw IOException("missing $k")

    private companion object {
        const val TIMEOUT_MS = 20_000
        const val UPLOAD_TIMEOUT_MS = 120_000
        /** A chunk upload with no progress for this long is given up (and retried by the caller with a new link). */
        const val STALL_MS = 60_000L
        const val GUARD_TICK_MS = 1_000L
        const val WRITE_SLICE = 64 * 1024
    }
}
