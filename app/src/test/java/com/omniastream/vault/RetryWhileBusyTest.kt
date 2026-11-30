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

class RetryWhileBusyTest : FunSpec({
    test("waits 30, 60, 120 s on 429 and carries on when it gets through") {
        val sleeps = mutableListOf<Long>()
        val waiting = mutableListOf<Boolean>()
        var calls = 0
        val r = retryWhileBusy(4, 30_000, { sleeps += it }, { waiting += it }) {
            if (++calls < 4) throw OmniaApi.HttpException(429, "rate_limited")
            "ok"
        }
        r shouldBe "ok"
        sleeps shouldBe listOf(30_000L, 60_000L, 120_000L)
        waiting shouldBe listOf(true, true, true, false)
    }

    test("gives up after the last try with the 429") {
        var calls = 0
        val e = shouldThrow<OmniaApi.HttpException> {
            retryWhileBusy(4, 1, {}, {}) { calls++; throw OmniaApi.HttpException(429, "rate_limited") }
        }
        e.status shouldBe 429
        calls shouldBe 4
    }

    test("other errors are not retried, and a first-time success says nothing") {
        var calls = 0
        shouldThrow<OmniaApi.HttpException> { retryWhileBusy(4, 1, {}, {}) { calls++; throw OmniaApi.HttpException(402, "not_funded") } }
        calls shouldBe 1
        val waiting = mutableListOf<Boolean>()
        retryWhileBusy(4, 1, {}, { waiting += it }) { 5 } shouldBe 5
        waiting shouldBe emptyList()
    }
})
