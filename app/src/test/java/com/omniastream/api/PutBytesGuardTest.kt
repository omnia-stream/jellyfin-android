/*
 * Omnia additions.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See the licence file at the root of this repository.
 */
package com.omniastream.api

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Security review 9, M1: a chunk upload stuck on a dead link must end at once when cancelled (Lock, Cancel, sign-out),
 * and by itself after a stretch with no progress, so the key and the plaintext chunk don't wait in memory.
 * A local "storage" that accepts the connection but never reads makes the 8 MiB write block, like a stalled phone link.
 */
class PutBytesGuardTest : FunSpec({
    fun stalledServer(): Pair<ServerSocket, MutableList<Socket>> {
        val server = ServerSocket(0).apply { receiveBufferSize = 4096 }
        val accepted = mutableListOf<Socket>()
        thread(isDaemon = true) {
            try {
                while (true) accepted += server.accept().apply { receiveBufferSize = 4096 } // never reads
            } catch (e: IOException) {
                // closed at the end of the test
            }
        }
        return server to accepted
    }

    val api = OmniaApi("http://127.0.0.1:1") { null }
    val chunk = ByteArray(8 * 1024 * 1024)

    test("cancelling a stalled send ends it within a few seconds") {
        val (server, accepted) = stalledServer()
        try {
            val upload = async(Dispatchers.Default) {
                api.putBytes("http://127.0.0.1:${server.localPort}/chunk", chunk, stallMs = 600_000)
            }
            delay(1_500) // the write is now blocked: the server reads nothing
            upload.isActive shouldBe true
            val t0 = System.nanoTime()
            upload.cancel()
            withTimeout(5_000) {
                shouldThrow<CancellationException> { upload.await() }
            }
            ((System.nanoTime() - t0) / 1_000_000) shouldBeLessThan 5_000L
        } finally {
            accepted.forEach { it.close() }
            server.close()
        }
    }

    test("a send with no progress gives up by itself after the stall limit") {
        val (server, accepted) = stalledServer()
        try {
            val t0 = System.nanoTime()
            val e = shouldThrow<IOException> {
                withTimeout(15_000) { api.putBytes("http://127.0.0.1:${server.localPort}/chunk", chunk, stallMs = 2_000) }
            }
            e.message.orEmpty() shouldContain "no progress"
            ((System.nanoTime() - t0) / 1_000_000) shouldBeLessThan 10_000L
        } finally {
            accepted.forEach { it.close() }
            server.close()
        }
    }
})
