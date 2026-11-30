/*
 * Omnia additions.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See the licence file at the root of this repository.
 */
package com.omniastream.vault

import com.omniastream.api.OmniaApi
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import java.io.IOException

private fun src(name: String) = VaultSession.UploadSource(name, "text/plain", 1) { null }

private class MemoryIds(vararg ids: String) : PendingIds {
    val set = ids.toMutableSet()
    override fun add(id: String) { set += id }
    override fun remove(id: String) { set -= id }
    override fun all(): Set<String> = set.toSet()
    override fun clear() = set.clear()
}

class VaultUploadsTest : FunSpec({
    test("adds every file in order, reports progress, and wipes the key") {
        val key = ByteArray(32) { 7 }
        val done = mutableListOf<String>()
        val reports = mutableListOf<VaultModel.Upload>()
        val problem = runUploadBatch(listOf(src("a"), src("b")), key, 60_000, { s, k, _, progress ->
            k.all { it == 7.toByte() } shouldBe true // the key is usable while uploading
            progress(1f)
            done += s.name
        }) { reports += it }
        problem shouldBe null
        done shouldBe listOf("a", "b")
        reports.map { it.number to it.progress } shouldBe listOf(1 to 0f, 1 to 1f, 2 to 0f, 2 to 1f)
        reports.all { it.total == 2 } shouldBe true
        key.all { it == 0.toByte() } shouldBe true
    }

    test("stops at the first failure, says why, and wipes the key") {
        val cases = listOf(
            OmniaApi.HttpException(402, "not_funded") to VaultModel.Problem.NO_CREDIT,
            OmniaApi.HttpException(401, null) to VaultModel.Problem.SIGNED_OUT,
            OmniaApi.HttpException(429, "rate_limited") to VaultModel.Problem.BUSY,
            OmniaApi.HttpException(413, "too_large") to VaultModel.Problem.TOO_LARGE,
            VaultSession.UploadTooLarge() to VaultModel.Problem.TOO_LARGE,
            IOException("offline") to VaultModel.Problem.OFFLINE,
            VaultException("got shorter") to VaultModel.Problem.UPLOAD_FAILED,
        )
        for ((error, expected) in cases) {
            val key = ByteArray(32) { 1 }
            val tried = mutableListOf<String>()
            val problem = runUploadBatch(listOf(src("a"), src("b")), key, 60_000, { s, _, _, _ ->
                tried += s.name
                throw error
            }) { }
            problem shouldBe expected
            tried shouldBe listOf("a")
            key.all { it == 0.toByte() } shouldBe true
        }
    }

    test("cancelling (Lock, Cancel, sign-out, Android stopping the job) wipes the key") {
        val key = ByteArray(32) { 1 }
        val started = CompletableDeferred<Unit>()
        coroutineScope {
            val batch = async {
                runUploadBatch(listOf(src("a")), key, 60_000, { _, _, _, _ ->
                    started.complete(Unit)
                    awaitCancellation()
                }) { }
            }
            started.await()
            batch.cancel()
            shouldThrow<CancellationException> { batch.await() }
        }
        key.all { it == 0.toByte() } shouldBe true
    }

    test("the time cap ends a stuck batch with a problem and wipes the key") {
        val key = ByteArray(32) { 1 }
        val problem = runUploadBatch(listOf(src("a")), key, 50, { _, _, _, _ -> awaitCancellation() }) { }
        problem shouldBe VaultModel.Problem.UPLOAD_FAILED
        key.all { it == 0.toByte() } shouldBe true
    }

    test("cleanup removes unfinished uploads and forgets those Omnia has nothing for") {
        val ids = MemoryIds("v-ok", "v-gone", "v-offline")
        val deleted = mutableListOf<String>()
        cleanUpPending(ids) { id ->
            when (id) {
                "v-gone" -> throw OmniaApi.HttpException(404, "not_found")
                "v-offline" -> throw IOException("offline")
                else -> deleted += id
            }
        }
        deleted shouldBe listOf("v-ok")
        ids.all() shouldBe setOf("v-offline")
    }

    test("cleanup stops and keeps the ids when signed out or busy") {
        for (status in listOf(401, 429)) {
            val ids = MemoryIds("v-1", "v-2")
            var calls = 0
            cleanUpPending(ids) { calls++; throw OmniaApi.HttpException(status, null) }
            calls shouldBe 1
            ids.all() shouldBe setOf("v-1", "v-2")
        }
    }
})
